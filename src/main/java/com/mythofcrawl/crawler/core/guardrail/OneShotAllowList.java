package com.mythofcrawl.crawler.core.guardrail;

import com.mythofcrawl.crawler.core.naming.ApiCatalog;
import com.mythofcrawl.crawler.core.naming.ApiNamer;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Cho gửi thật 1 lần", pure Java (Law 7): lets exactly the next matching request of one endpoint
 * through the Action Guardrail (to the real server), then the normal hold/intercept rule applies again.
 * Used to unlock a multi-step flow (POST create -> 5-6 follow-up APIs) on a test account without
 * releasing the whole branch.
 */
public final class OneShotAllowList {

    public static final long DEFAULT_TTL_MS = 15 * 60_000L;

    public static final class Ticket {
        public final String method;
        public final String template;
        public final long expiresAtMs;
        int remaining;

        Ticket(String method, String template, int count, long ttlMs) {
            this.method = method;
            this.template = template;
            this.remaining = Math.max(1, count);
            this.expiresAtMs = System.currentTimeMillis() + Math.max(1000L, ttlMs);
        }

        public int getRemaining() {
            return remaining;
        }
    }

    private final Map<String, Ticket> tickets = new LinkedHashMap<>();

    private static String key(String method, String path) {
        String m = method == null || method.isBlank() ? "*" : method.trim().toUpperCase(Locale.ROOT);
        return m + " " + ApiCatalog.structuralKey(ApiNamer.semanticTemplate(path));
    }

    public synchronized void allowOnce(String method, String pathOrTemplate) {
        allow(method, pathOrTemplate, 1, DEFAULT_TTL_MS);
    }

    public synchronized void allow(String method, String pathOrTemplate, int count, long ttlMs) {
        String tpl = ApiNamer.semanticTemplate(pathOrTemplate);
        tickets.put(key(method, tpl), new Ticket(method == null ? "*" : method.toUpperCase(Locale.ROOT), tpl, count, ttlMs));
    }

    /** Consumes one ticket for this concrete request; true = let it through to the real server. */
    public synchronized boolean consume(String method, String requestPath) {
        purgeExpired();
        Ticket t = tickets.get(key(method, requestPath));
        if (t == null) {
            t = tickets.get(key("*", requestPath));
        }
        if (t == null) {
            return false;
        }
        t.remaining--;
        if (t.remaining <= 0) {
            tickets.values().remove(t);
        }
        return true;
    }

    public synchronized List<Ticket> snapshot() {
        purgeExpired();
        return new ArrayList<>(tickets.values());
    }

    public synchronized void clear() {
        tickets.clear();
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        for (Iterator<Ticket> it = tickets.values().iterator(); it.hasNext();) {
            if (it.next().expiresAtMs < now) {
                it.remove();
            }
        }
    }
}
