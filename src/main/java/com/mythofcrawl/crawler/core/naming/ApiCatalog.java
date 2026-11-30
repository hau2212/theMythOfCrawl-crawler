package com.mythofcrawl.crawler.core.naming;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure-Java (Law 7) session-wide registry of unique APIs ("API Inventory").
 *
 * <p>Every distinct {@code METHOD host template [#graphqlOp]} receives a stable, human-searchable
 * code ({@code A0001}, {@code A0002}...) and a unique {@code operationId}. The same code is shown in the
 * tree, the push ledger, the Logger++ comment, and the exported Excel so the tester can trace any row
 * back to the UI action that produced it.
 *
 * <p>The catalog also stores <b>static hints</b> (endpoints seen in JS bundles / router configs) so the
 * coverage gap ("API có trong JS nhưng chưa từng được gọi") can be computed without an Excel checklist.
 * Codes are monotonic and survive {@link #resetObservations()} so already-pushed rows never collide.
 */
public final class ApiCatalog {

    private static final int MAX_ACTION_PATHS = 12;
    private static final int MAX_ENTRIES = 20000;
    private static final int MAX_HINTS = 6000;

    public enum Source { RUNTIME, HELD, JS_STATIC }

    /** One unique API. Mutable counters are guarded by the catalog monitor. */
    public static final class Entry {
        public final String code;
        public final int seq;
        public final String key;
        public final String method;
        public final String host;
        public final String template;
        public final String graphqlOp;
        public final String operationId;
        public final String nameVi;
        public final ApiNamer.Category category;
        public final String resource;
        public final long firstSeenMs;

        private int count;
        private int heldCount;
        private int realCount;
        private final Set<Integer> statuses = new TreeSet<>();
        private final LinkedHashSet<String> actionPaths = new LinkedHashSet<>();
        private final LinkedHashSet<String> paramKeys = new LinkedHashSet<>();
        private String sampleUrl = "";
        private String samplePageUrl = "";
        private String reqContentType = "";
        private String hintSource = "";
        private long lastSeenMs;

        Entry(String code, int seq, String key, String method, String host, String template, String graphqlOp,
              String operationId, ApiNamer.Naming naming, long now) {
            this.code = code;
            this.seq = seq;
            this.key = key;
            this.method = method;
            this.host = host;
            this.template = template;
            this.graphqlOp = graphqlOp;
            this.operationId = operationId;
            this.nameVi = naming.nameVi;
            this.category = naming.category;
            this.resource = naming.resource;
            this.firstSeenMs = now;
            this.lastSeenMs = now;
        }

        public synchronized int getCount() {
            return count;
        }

        public synchronized int getHeldCount() {
            return heldCount;
        }

        public synchronized int getRealCount() {
            return realCount;
        }

        public synchronized List<Integer> getStatuses() {
            return new ArrayList<>(statuses);
        }

        public synchronized List<String> getActionPaths() {
            return new ArrayList<>(actionPaths);
        }

        public synchronized List<String> getParamKeys() {
            return new ArrayList<>(paramKeys);
        }

        public synchronized String getSampleUrl() {
            return sampleUrl;
        }

        public synchronized String getSamplePageUrl() {
            return samplePageUrl;
        }

        public synchronized String getReqContentType() {
            return reqContentType;
        }

        public synchronized String getHintSource() {
            return hintSource;
        }

        public synchronized long getLastSeenMs() {
            return lastSeenMs;
        }

        /** "A0007 createOrder - Tạo mới orders" */
        public String displayLabel() {
            return code + " " + operationId + " - " + nameVi;
        }

        synchronized void observe(boolean held, int status, String actionPath, String fullUrl, String pageUrl,
                                  java.util.Collection<String> params, String reqCt, long now) {
            count++;
            if (held) {
                heldCount++;
            } else {
                realCount++;
                if (status > 0) {
                    statuses.add(status);
                }
            }
            if (actionPath != null && !actionPath.isEmpty() && actionPaths.size() < MAX_ACTION_PATHS) {
                actionPaths.add(actionPath);
            }
            if (params != null) {
                for (String p : params) {
                    if (paramKeys.size() >= 200) {
                        break;
                    }
                    paramKeys.add(p);
                }
            }
            if (sampleUrl.isEmpty() && fullUrl != null) {
                sampleUrl = fullUrl;
            }
            if (samplePageUrl.isEmpty() && pageUrl != null) {
                samplePageUrl = pageUrl;
            }
            if (reqContentType.isEmpty() && reqCt != null) {
                reqContentType = reqCt;
            }
            lastSeenMs = now;
        }
    }

    /** Endpoint literal found statically in JS (may lack a method / host). */
    public static final class Hint {
        public final String method; // "" when unknown
        public final String template;
        public final String structuralKey;
        public final String source;
        private volatile String observedCode = "";

        Hint(String method, String template, String structuralKey, String source) {
            this.method = method;
            this.template = template;
            this.structuralKey = structuralKey;
            this.source = source;
        }

        public String getObservedCode() {
            return observedCode;
        }

        public boolean isObserved() {
            return !observedCode.isEmpty();
        }
    }

    private final Map<String, Entry> byKey = new LinkedHashMap<>();
    private final Map<String, Entry> byCode = new HashMap<>();
    private final Map<String, Integer> operationIdUse = new HashMap<>();
    private final Map<String, Hint> hints = new LinkedHashMap<>();
    private int seq = 0;
    private long version = 0;

    public synchronized long version() {
        return version;
    }

    /**
     * Registers (or re-observes) one runtime or held call and returns its unique catalog entry.
     */
    public Entry observe(String method, String host, String pathWithQuery, String graphqlOp, String reqContentType,
                         String respMimeHint, boolean held, int status, String actionPath, String fullUrl,
                         String pageUrl, java.util.Collection<String> params) {
        ApiNamer.Naming naming = ApiNamer.name(method, pathWithQuery, graphqlOp, reqContentType, respMimeHint);
        String safeHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
        String gql = graphqlOp == null ? "" : graphqlOp.trim();
        String key = naming.method + " " + safeHost + " " + structuralKey(naming.template)
            + (gql.isEmpty() ? "" : "#" + gql);
        long now = System.currentTimeMillis();
        Entry e;
        synchronized (this) {
            e = byKey.get(key);
            if (e == null) {
                if (byKey.size() >= MAX_ENTRIES) {
                    return null;
                }
                seq++;
                String code = formatCode(seq);
                String opId = uniqueOperationId(naming.operationId);
                e = new Entry(code, seq, key, naming.method, safeHost, naming.template, gql, opId, naming, now);
                byKey.put(key, e);
                byCode.put(code, e);
                markHintsObserved(naming.method, naming.template, code);
            }
            version++;
        }
        e.observe(held, status, actionPath, fullUrl, pageUrl, params, reqContentType, now);
        return e;
    }

    /**
     * Registers a statically discovered endpoint. Returns true when it is new.
     *
     * @param method "" when the JS call site did not reveal the HTTP verb
     */
    public synchronized boolean addHint(String method, String pathTemplate, String source) {
        if (pathTemplate == null || pathTemplate.isEmpty() || hints.size() >= MAX_HINTS) {
            return false;
        }
        String m = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
        String tpl = ApiNamer.semanticTemplate(pathTemplate);
        String sk = structuralKey(tpl);
        String hk = m + " " + sk;
        if (hints.containsKey(hk)) {
            return false;
        }
        if (m.isEmpty()) {
            // a verb-less hint adds nothing when the same endpoint is already known with its verb
            for (Hint other : hints.values()) {
                if (other.structuralKey.equals(sk)) {
                    return false;
                }
            }
        } else {
            hints.remove(" " + sk);
        }
        // A method-less hint is redundant when a method-specific one already exists (and vice versa keep both)
        Hint h = new Hint(m, tpl, sk, source == null ? "" : source);
        for (Entry e : byKey.values()) {
            if (structuralMatches(sk, structuralKey(e.template)) && (m.isEmpty() || m.equals(e.method))) {
                h.observedCode = e.code;
                break;
            }
        }
        hints.put(hk, h);
        version++;
        return true;
    }

    private void markHintsObserved(String method, String template, String code) {
        String sk = structuralKey(template);
        for (Hint h : hints.values()) {
            if (!h.isObserved() && structuralMatches(h.structuralKey, sk)
                && (h.method.isEmpty() || h.method.equals(method))) {
                h.observedCode = code;
            }
        }
    }

    public synchronized Entry findByCode(String code) {
        return code == null ? null : byCode.get(code.trim().toUpperCase(Locale.ROOT));
    }

    public synchronized List<Entry> snapshotEntries() {
        return new ArrayList<>(byKey.values());
    }

    public synchronized List<Hint> snapshotHints() {
        return new ArrayList<>(hints.values());
    }

    /** Static hints never observed at runtime: the coverage gap to drive manual/auto exploration. */
    public synchronized List<Hint> unobservedHints() {
        List<Hint> out = new ArrayList<>();
        for (Hint h : hints.values()) {
            if (!h.isObserved()) {
                out.add(h);
            }
        }
        return out;
    }

    public synchronized int size() {
        return byKey.size();
    }

    public synchronized int hintCount() {
        return hints.size();
    }

    /** Clears entries & hints but keeps the code sequence monotonic (no code reuse after reset). */
    public synchronized void resetObservations() {
        byKey.clear();
        byCode.clear();
        operationIdUse.clear();
        hints.clear();
        version++;
    }

    private String uniqueOperationId(String base) {
        String b = base == null || base.isEmpty() ? "api" : base;
        int n = operationIdUse.merge(b, 1, Integer::sum);
        return n == 1 ? b : b + "_" + n;
    }

    static String formatCode(int n) {
        return n < 10000 ? String.format(Locale.ROOT, "A%04d", n) : "A" + n;
    }

    /** Template with every placeholder collapsed to "{}" and lower-cased literals, no trailing slash. */
    public static String structuralKey(String template) {
        if (template == null || template.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : template.split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            sb.append('/');
            if (seg.startsWith("{") || seg.startsWith(":") || seg.equals("*")) {
                sb.append("{}");
            } else {
                sb.append(seg.toLowerCase(Locale.ROOT));
            }
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    /**
     * Hint keys may be relative to an unknown base (axios baseURL / gateway prefix), so a hint matches
     * when it equals the runtime key or is a segment-aligned suffix of it.
     */
    static boolean structuralMatches(String hintKey, String runtimeKey) {
        if (hintKey.equals(runtimeKey)) {
            return true;
        }
        if (hintKey.equals("/") || hintKey.split("/").length < 3) {
            return false; // single-segment hints are too ambiguous for suffix matching
        }
        return runtimeKey.endsWith(hintKey) && runtimeKey.charAt(runtimeKey.length() - hintKey.length()) == '/';
    }

    /** Unmodifiable view for tests/diagnostics. */
    public synchronized Map<String, Entry> asMap() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(byKey));
    }
}
