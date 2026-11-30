package com.mythofcrawl.crawler.proxy;

import burp.api.montoya.http.message.requests.HttpRequest;
import com.mythofcrawl.crawler.core.auth.RoleProfile;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Applies a crawl account ("Tài khoản đang crawl") to an HTTP request at Proxy level:
 * <ul>
 *   <li>every header of the profile is set (overwritten if present, added otherwise), e.g.
 *       {@code x-crawl-roles: A}, {@code x-crawl-account: account-a}, or an {@code Authorization} token;</li>
 *   <li>every cookie of the profile is merged into the {@code Cookie} header (same name replaced).</li>
 * </ul>
 * Injection happens in Burp, after the browser, so custom headers never trigger CORS preflights.
 */
public final class IdentityInjector {

    private IdentityInjector() {
    }

    public static HttpRequest apply(HttpRequest req, RoleProfile profile) {
        if (req == null || profile == null) {
            return req;
        }
        HttpRequest out = req;
        for (Map.Entry<String, String> h : profile.headers.entrySet()) {
            String name = h.getKey();
            if (name == null || name.isBlank() || name.startsWith(":") || isProtected(name)) {
                continue;
            }
            out = out.hasHeader(name) ? out.withUpdatedHeader(name, h.getValue()) : out.withAddedHeader(name, h.getValue());
        }
        if (!profile.cookies.isEmpty()) {
            Map<String, String> jar = parseCookies(out.headerValue("Cookie"));
            jar.putAll(profile.cookies);
            String merged = formatCookies(jar);
            out = out.hasHeader("Cookie") ? out.withUpdatedHeader("Cookie", merged) : out.withAddedHeader("Cookie", merged);
        }
        return out;
    }

    /** Removes the identity headers/cookies of {@code profile} (used before applying another account). */
    public static HttpRequest strip(HttpRequest req, RoleProfile profile) {
        if (req == null || profile == null) {
            return req;
        }
        HttpRequest out = req;
        for (String name : profile.headers.keySet()) {
            if (name != null && !name.isBlank() && out.hasHeader(name) && !isProtected(name)) {
                out = out.withRemovedHeader(name);
            }
        }
        if (!profile.cookies.isEmpty() && out.hasHeader("Cookie")) {
            Map<String, String> jar = parseCookies(out.headerValue("Cookie"));
            for (String c : profile.cookies.keySet()) {
                jar.remove(c);
            }
            out = jar.isEmpty() ? out.withRemovedHeader("Cookie") : out.withUpdatedHeader("Cookie", formatCookies(jar));
        }
        return out;
    }

    /** Drops conditional cache headers so a replay returns 200 with the full body instead of 304. */
    public static HttpRequest stripConditionalHeaders(HttpRequest req) {
        if (req == null) {
            return null;
        }
        HttpRequest out = req;
        for (String h : new String[]{"If-None-Match", "If-Modified-Since"}) {
            if (out.hasHeader(h)) {
                out = out.withRemovedHeader(h);
            }
        }
        return out;
    }

    static Map<String, String> parseCookies(String header) {
        Map<String, String> jar = new LinkedHashMap<>();
        if (header == null || header.isBlank()) {
            return jar;
        }
        for (String part : header.split(";")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq > 0) {
                jar.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
            } else if (!p.isEmpty()) {
                jar.put(p, "");
            }
        }
        return jar;
    }

    static String formatCookies(Map<String, String> jar) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey());
            if (!e.getValue().isEmpty()) {
                sb.append('=').append(e.getValue());
            }
        }
        return sb.toString();
    }

    private static boolean isProtected(String name) {
        String n = name.trim().toLowerCase(Locale.ROOT);
        return n.equals("host") || n.equals("content-length") || n.equals("transfer-encoding") || n.equals("connection");
    }

    /** "x-crawl-roles: A, x-crawl-account: account-a, Cookie: sid=..." for display. */
    public static String describe(RoleProfile p) {
        if (p == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        p.headers.forEach((k, v) -> sb.append(sb.length() > 0 ? ", " : "").append(k).append(": ").append(v));
        if (!p.cookies.isEmpty()) {
            sb.append(sb.length() > 0 ? ", " : "").append("Cookie: ").append(formatCookies(new LinkedHashMap<>(p.cookies)));
        }
        return sb.toString();
    }
}
