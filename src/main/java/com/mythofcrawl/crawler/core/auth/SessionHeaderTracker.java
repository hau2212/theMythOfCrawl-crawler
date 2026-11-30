package com.mythofcrawl.crawler.core.auth;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java (Law 7) tracker of the most recent session/auth header values observed per host in live
 * Proxy traffic (Cookie, Authorization, CSRF/XSRF tokens...).
 *
 * <p>Crawls often last hours; by the time the tester reviews and explicitly pushes captured APIs to
 * Logger++, the captured tokens have expired and every replay returns 401/403. On push, headers that
 * already exist in the captured request are refreshed with the latest live value (never added), so the
 * pushed packet keeps its exact shape while carrying a valid session.
 */
public final class SessionHeaderTracker {

    /** Header names (lower-case) considered session-bearing. */
    public static final List<String> TRACKED = Collections.unmodifiableList(List.of(
        "cookie", "authorization", "x-csrf-token", "x-xsrf-token", "x-csrftoken", "csrf-token",
        "x-auth-token", "x-access-token", "x-session-id", "x-session-token", "x-api-key", "token"));

    private static final class Seen {
        final String value;
        final long atMs;

        Seen(String value, long atMs) {
            this.value = value;
            this.atMs = atMs;
        }
    }

    private final Map<String, Seen> latest = new ConcurrentHashMap<>();

    public static boolean isTracked(String headerName) {
        return headerName != null && TRACKED.contains(headerName.trim().toLowerCase(Locale.ROOT));
    }

    /** Records one observed header value (ignored when not session-bearing or blank). */
    public void observe(String host, String headerName, String value) {
        observe(host, "", headerName, value);
    }

    /**
     * Records a value for one crawl identity ("A / account-a"), so a later push or cross-account test
     * never mixes account A's session into account B's request.
     */
    public void observe(String host, String identity, String headerName, String value) {
        if (host == null || host.isEmpty() || !isTracked(headerName) || value == null || value.trim().isEmpty()) {
            return;
        }
        latest.put(key(host, identity, headerName), new Seen(value.trim(), System.currentTimeMillis()));
    }

    /** Latest live value for this host/header, or null. */
    public String latest(String host, String headerName) {
        return latest(host, "", headerName);
    }

    public String latest(String host, String identity, String headerName) {
        Seen s = host == null || headerName == null ? null : latest.get(key(host, identity, headerName));
        return s != null ? s.value : null;
    }

    public long latestAtMs(String host, String headerName) {
        Seen s = host == null || headerName == null ? null : latest.get(key(host, "", headerName));
        return s != null ? s.atMs : 0L;
    }

    /**
     * Computes header replacements for a captured request.
     *
     * @param host           target host
     * @param currentHeaders captured header name -> value (only names present in the request matter)
     * @return ordered map headerName(as captured) -> fresh value, only for values that differ
     */
    public Map<String, String> computeRefresh(String host, Map<String, String> currentHeaders) {
        return computeRefresh(host, "", currentHeaders);
    }

    /** Same as {@link #computeRefresh(String, Map)} but only uses values seen for the given crawl identity. */
    public Map<String, String> computeRefresh(String host, String identity, Map<String, String> currentHeaders) {
        Map<String, String> out = new LinkedHashMap<>();
        if (currentHeaders == null || host == null) {
            return out;
        }
        for (Map.Entry<String, String> e : currentHeaders.entrySet()) {
            if (!isTracked(e.getKey())) {
                continue;
            }
            String fresh = latest(host, identity, e.getKey());
            if (fresh != null && !fresh.equals(e.getValue() != null ? e.getValue().trim() : "")) {
                out.put(e.getKey(), fresh);
            }
        }
        return out;
    }

    public List<String> knownHosts() {
        List<String> hosts = new ArrayList<>();
        for (String k : latest.keySet()) {
            String h = k.substring(0, k.indexOf('\n'));
            if (!hosts.contains(h)) {
                hosts.add(h);
            }
        }
        return hosts;
    }

    public void clear() {
        latest.clear();
    }

    private static String key(String host, String identity, String headerName) {
        return host.trim().toLowerCase(Locale.ROOT) + "\n" + (identity != null ? identity.trim() : "")
            + "\n" + headerName.trim().toLowerCase(Locale.ROOT);
    }
}
