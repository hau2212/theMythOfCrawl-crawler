package com.mythofcrawl.crawler.core.naming;

import java.util.ArrayList;
import java.util.Collection;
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
 * Pure-Java (Law 7) session-wide registry of unique APIs ("Danh sách API").
 *
 * <p>Every distinct {@code METHOD host template [#graphqlOp] [|rpc=fn] [|param=value]} receives a stable,
 * human-searchable code ({@code A0001}, {@code A0002}...) and a unique {@code operationId}. The same code is
 * shown in the tree, the push ledger, the Logger++ comment, and the exported Excel.
 *
 * <ul>
 *   <li><b>Tách API theo tham số hàm</b>: {@code /index.php?action=save} and {@code ?action=delete},
 *       JSON-RPC {@code "method"}, or any tester-declared parameter ({@code type}) produce separate APIs.</li>
 *   <li><b>Tự gộp ID ngẫu nhiên</b>: when the same position of otherwise identical paths shows at least
 *       3 different data-looking values ({@code /share/kdjfhsqz}, {@code /share/x9ab2k}...), that position is
 *       learned as a {@code {param}} and the already-registered entries are merged into one. The merged entry
 *       keeps the smallest existing code so codes already pushed to Logger++ stay valid.</li>
 *   <li><b>Gộp tay</b>: {@link #mergeSegment} forces one position of one template to become a parameter.</li>
 *   <li>Static <b>hints</b> (endpoints seen in JS) drive the "chưa bấm tới" coverage gap.</li>
 * </ul>
 */
public final class ApiCatalog {

    private static final int MAX_ACTION_PATHS = 12;
    private static final int MAX_ENTRIES = 20000;
    private static final int MAX_HINTS = 6000;
    private static final int LEARN_MIN_DISTINCT = 3;
    private static final int LEARN_MIN_DATA_LIKE = 2;
    private static final int MAX_SIBLING_VALUES = 64;

    public enum Source { RUNTIME, HELD, JS_STATIC }

    /** One unique API. Mutable counters are guarded by the entry monitor. */
    public static final class Entry {
        public final String code;
        public final int seq;
        public final String key;
        public final String method;
        public final String host;
        public final String template;
        public final String graphqlOp;
        public final String rpc;
        public final String splitDiscriminator;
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
        private final LinkedHashSet<String> mergedFrom = new LinkedHashSet<>();
        private String sampleUrl = "";
        private String samplePageUrl = "";
        private String reqContentType = "";
        private String hintSource = "";
        private long lastSeenMs;

        Entry(String code, int seq, String key, String method, String host, String template, String graphqlOp,
              String rpc, String splitDiscriminator, String operationId, ApiNamer.Naming naming, String nameSuffix,
              long now) {
            this.code = code;
            this.seq = seq;
            this.key = key;
            this.method = method;
            this.host = host;
            this.template = template;
            this.graphqlOp = graphqlOp;
            this.rpc = rpc;
            this.splitDiscriminator = splitDiscriminator;
            this.operationId = operationId;
            this.nameVi = naming.nameVi + nameSuffix;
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

        /** Concrete templates that were merged into this entry by the ID learner / manual merge. */
        public synchronized List<String> getMergedFrom() {
            return new ArrayList<>(mergedFrom);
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
                                  Collection<String> params, String reqCt, long now) {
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

        void absorb(Entry other) {
            if (other == null || other == this) {
                return;
            }
            Entry first = this.seq <= other.seq ? this : other;
            Entry second = first == this ? other : this;
            synchronized (first) {
                synchronized (second) {
                    count += other.count;
                    heldCount += other.heldCount;
                    realCount += other.realCount;
                    statuses.addAll(other.statuses);
                    for (String a : other.actionPaths) {
                        if (actionPaths.size() < MAX_ACTION_PATHS) {
                            actionPaths.add(a);
                        }
                    }
                    paramKeys.addAll(other.paramKeys);
                    mergedFrom.addAll(other.mergedFrom);
                    mergedFrom.add(other.template);
                    if (sampleUrl.isEmpty()) {
                        sampleUrl = other.sampleUrl;
                    }
                    if (samplePageUrl.isEmpty()) {
                        samplePageUrl = other.samplePageUrl;
                    }
                    if (reqContentType.isEmpty()) {
                        reqContentType = other.reqContentType;
                    }
                    lastSeenMs = Math.max(lastSeenMs, other.lastSeenMs);
                }
            }
        }
    }

    /** Endpoint literal found statically in JS (may lack a method / host). */
    public static final class Hint {
        public final String method; // "" when unknown
        public final String template;
        public final String structuralKey;
        public final String source;
        private volatile String observedCode = "";
        private volatile boolean probed = false;

        public boolean isProbed() {
            return probed;
        }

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
    private final Map<String, String> operationIdOwner = new HashMap<>();
    private final Map<String, Hint> hints = new LinkedHashMap<>();
    // learned "this position is a parameter" rules: siblingKey (METHOD host /a/*/b) -> true
    private final Set<String> learnedPositions = new LinkedHashSet<>();
    private final Map<String, LinkedHashSet<String>> siblingValues = new HashMap<>();
    // code of an entry that changed (merged/renamed) -> its current entry, drained by the call store
    private final Map<String, Entry> pendingRemaps = new LinkedHashMap<>();
    private volatile Set<String> splitParams = Collections.emptySet();
    private volatile boolean autoMergeIds = true;
    private int seq = 0;
    private long version = 0;

    public synchronized long version() {
        return version;
    }

    /** Parameter names (query or top-level JSON body) whose value identifies a different API ("Tham số tách API"). */
    public void setSplitParams(Collection<String> names) {
        Set<String> s = new LinkedHashSet<>();
        if (names != null) {
            for (String n : names) {
                if (n != null && !n.isBlank()) {
                    s.add(n.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        this.splitParams = Collections.unmodifiableSet(s);
    }

    public Set<String> getSplitParams() {
        return splitParams;
    }

    public void setAutoMergeIds(boolean on) {
        this.autoMergeIds = on;
    }

    public boolean isAutoMergeIds() {
        return autoMergeIds;
    }

    /** Backward-compatible observe (no RPC hint / split discriminator). */
    public Entry observe(String method, String host, String pathWithQuery, String graphqlOp, String reqContentType,
                         String respMimeHint, boolean held, int status, String actionPath, String fullUrl,
                         String pageUrl, Collection<String> params) {
        return observe(method, host, pathWithQuery, graphqlOp, "", "", reqContentType, respMimeHint, held, status,
            actionPath, fullUrl, pageUrl, params);
    }

    /**
     * Registers (or re-observes) one runtime or held call and returns its unique catalog entry.
     *
     * @param rpcHint            function name from the body (JSON-RPC "method"), "" when none
     * @param splitDiscriminator "type=daily" style discriminator from declared split params, "" when none
     */
    public Entry observe(String method, String host, String pathWithQuery, String graphqlOp, String rpcHint,
                         String splitDiscriminator, String reqContentType, String respMimeHint, boolean held,
                         int status, String actionPath, String fullUrl, String pageUrl, Collection<String> params) {
        String m = method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        String safeHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
        String gql = graphqlOp == null ? "" : graphqlOp.trim();
        String rpc = rpcHint != null && !rpcHint.isBlank() ? rpcHint.trim() : ApiNamer.rpcAction(pathWithQuery);
        String split = splitDiscriminator == null ? "" : splitDiscriminator.trim();
        String query = queryPart(pathWithQuery);
        long now = System.currentTimeMillis();
        Entry e;
        synchronized (this) {
            String baseTemplate = ApiNamer.semanticTemplate(pathWithQuery);
            List<String> segs = splitSegs(applyLearned(m, safeHost, baseTemplate));
            if (autoMergeIds && recordSiblingValuesAndLearn(m, safeHost, segs)) {
                mergeExistingForLearned();
                segs = splitSegs(applyLearned(m, safeHost, baseTemplate));
            }
            String template = joinSegs(segs, baseTemplate.endsWith("/") && !"/".equals(baseTemplate));
            String key = buildKey(m, safeHost, template, gql, rpc, split);
            e = byKey.get(key);
            if (e == null) {
                if (byKey.size() >= MAX_ENTRIES) {
                    return null;
                }
                seq++;
                e = newEntry(formatCode(seq), seq, key, m, safeHost, template + query, gql, rpc, split,
                    reqContentType, respMimeHint, now);
                byKey.put(key, e);
                byCode.put(e.code, e);
                markHintsObserved(e.method, e.template, e.code);
            }
            version++;
        }
        e.observe(held, status, actionPath, fullUrl, pageUrl, params, reqContentType, now);
        return e;
    }

    private Entry newEntry(String code, int entrySeq, String key, String method, String host, String pathForNaming,
                           String gql, String rpc, String split, String reqCt, String respMime, long now) {
        ApiNamer.Naming naming = ApiNamer.name(method, pathForNaming, gql, reqCt, respMime, rpc);
        String suffixOp = "";
        String suffixVi = "";
        if (!split.isEmpty()) {
            int eq = split.indexOf('=');
            String val = eq >= 0 ? split.substring(eq + 1) : split;
            String camel = ApiNamer.toCamel(val);
            suffixOp = camel.isEmpty() ? "" : "_" + camel;
            suffixVi = " [" + split + "]";
        }
        String opId = uniqueOperationId(naming.operationId + suffixOp, code);
        return new Entry(code, entrySeq, key, method, host, naming.template, gql, rpc, split, opId, naming, suffixVi, now);
    }

    // ------------------------------------------------------------------ learning / merging

    private static String siblingKey(String method, String host, List<String> segs, int pos) {
        StringBuilder sb = new StringBuilder(method).append(' ').append(host).append(' ');
        for (int i = 0; i < segs.size(); i++) {
            sb.append('/');
            String s = segs.get(i);
            if (i == pos) {
                sb.append('*');
            } else if (s.startsWith("{")) {
                sb.append("{}");
            } else {
                sb.append(s.toLowerCase(Locale.ROOT));
            }
        }
        return sb.toString();
    }

    /** Positions eligible for learning: literal, not first, not a reserved word, anchored by a literal before it. */
    private static boolean learnablePosition(List<String> segs, int i) {
        if (i <= 0 || i >= segs.size()) {
            return false;
        }
        String s = segs.get(i);
        if (s.startsWith("{") || ApiNamer.isReservedWord(s)) {
            return false;
        }
        String prev = segs.get(i - 1);
        return !prev.startsWith("{");
    }

    private String applyLearned(String method, String host, String template) {
        if (learnedPositions.isEmpty()) {
            return template;
        }
        List<String> segs = splitSegs(template);
        boolean changed = false;
        for (int i = 1; i < segs.size(); i++) {
            if (segs.get(i).startsWith("{")) {
                continue;
            }
            if (learnedPositions.contains(siblingKey(method, host, segs, i))
                || learnedPositions.contains(siblingKey("*", host, segs, i))) {
                segs.set(i, "{" + uniqueParamName(segs, ApiNamer.paramNameFor(segs.get(i - 1))) + "}");
                changed = true;
            }
        }
        return changed ? joinSegs(segs, template.endsWith("/") && !"/".equals(template)) : template;
    }

    private static String uniqueParamName(List<String> segs, String base) {
        String name = base;
        int n = 2;
        while (segs.contains("{" + name + "}")) {
            name = base + n++;
        }
        return name;
    }

    /** Records the literal values of this request at each learnable position; true when a new rule was learned. */
    private boolean recordSiblingValuesAndLearn(String method, String host, List<String> segs) {
        boolean learned = false;
        for (int i = 1; i < segs.size(); i++) {
            if (!learnablePosition(segs, i)) {
                continue;
            }
            String sk = siblingKey(method, host, segs, i);
            if (learnedPositions.contains(sk)) {
                continue;
            }
            LinkedHashSet<String> vals = siblingValues.computeIfAbsent(sk, k -> new LinkedHashSet<>());
            if (vals.size() < MAX_SIBLING_VALUES) {
                vals.add(segs.get(i));
            }
            if (vals.size() >= LEARN_MIN_DISTINCT) {
                int dataLike = 0;
                for (String v : vals) {
                    if (ApiNamer.looksLikeData(v)) {
                        dataLike++;
                    }
                }
                if (dataLike >= LEARN_MIN_DATA_LIKE) {
                    learnedPositions.add(sk);
                    learned = true;
                }
            }
        }
        return learned;
    }

    /**
     * Gộp tay: turns segment {@code segmentIndex} (0-based, of the template's path segments) into a parameter
     * for this method+host (method "*" = all methods) and merges matching entries. Returns merged entry count.
     */
    public synchronized int mergeSegment(String method, String host, String template, int segmentIndex) {
        String m = method == null || method.isBlank() ? "*" : method.trim().toUpperCase(Locale.ROOT);
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        List<String> segs = splitSegs(ApiNamer.semanticTemplate(template));
        if (segmentIndex < 0 || segmentIndex >= segs.size() || segs.get(segmentIndex).startsWith("{")) {
            return 0;
        }
        learnedPositions.add(siblingKey(m, h, segs, segmentIndex));
        version++;
        return mergeExistingForLearned();
    }

    /** Re-keys every entry under the learned rules and merges entries that now collide. */
    private int mergeExistingForLearned() {
        Map<String, List<Entry>> regroup = new LinkedHashMap<>();
        Map<Entry, String> newTemplateOf = new HashMap<>();
        for (Entry e : byKey.values()) {
            String path = stripQuery(e.template);
            String learnedTpl = applyLearned(e.method, e.host, path);
            String newKey = buildKey(e.method, e.host, learnedTpl, e.graphqlOp, e.rpc, e.splitDiscriminator);
            regroup.computeIfAbsent(newKey, k -> new ArrayList<>()).add(e);
            newTemplateOf.put(e, learnedTpl);
        }
        int merged = 0;
        Map<String, Entry> rebuilt = new LinkedHashMap<>();
        for (Map.Entry<String, List<Entry>> g : regroup.entrySet()) {
            List<Entry> members = g.getValue();
            Entry first = members.get(0);
            boolean templateChanged = !stripQuery(first.template).equals(newTemplateOf.get(first));
            if (members.size() == 1 && !templateChanged) {
                rebuilt.put(g.getKey(), first);
                continue;
            }
            Entry survivor = first;
            for (Entry e : members) {
                if (e.seq < survivor.seq) {
                    survivor = e;
                }
            }
            for (Entry e : members) {
                operationIdOwner.values().remove(e.code);
            }
            Entry fresh = newEntry(survivor.code, survivor.seq, g.getKey(), survivor.method, survivor.host,
                newTemplateOf.get(survivor) + queryPart(survivor.template), survivor.graphqlOp, survivor.rpc,
                survivor.splitDiscriminator, survivor.getReqContentType(), "", survivor.firstSeenMs);
            for (Entry e : members) {
                fresh.absorb(e);
                if (e != survivor) {
                    byCode.remove(e.code);
                    merged++;
                }
                pendingRemaps.put(e.code, fresh);
            }
            byCode.put(fresh.code, fresh);
            rebuilt.put(g.getKey(), fresh);
            markHintsObserved(fresh.method, fresh.template, fresh.code);
        }
        byKey.clear();
        byKey.putAll(rebuilt);
        version++;
        return merged;
    }

    /** Codes whose entry changed (merge/rename) since the last call, mapped to their current entry. */
    public synchronized Map<String, Entry> drainRemaps() {
        if (pendingRemaps.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Entry> out = new LinkedHashMap<>(pendingRemaps);
        pendingRemaps.clear();
        return out;
    }

    public synchronized int learnedRuleCount() {
        return learnedPositions.size();
    }

    // ------------------------------------------------------------------ hints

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
            for (Hint other : hints.values()) {
                if (other.structuralKey.equals(sk)) {
                    return false;
                }
            }
        } else {
            hints.remove(" " + sk);
        }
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

    /**
     * Never-observed, never-probed hints whose verb is GET or unknown, marked as probed (each is tried once).
     */
    public synchronized List<Hint> takeProbeCandidates(int max) {
        List<Hint> out = new ArrayList<>();
        for (Hint h : hints.values()) {
            if (out.size() >= max) {
                break;
            }
            if (!h.isObserved() && !h.probed && (h.method.isEmpty() || "GET".equals(h.method))) {
                h.probed = true;
                out.add(h);
            }
        }
        return out;
    }

    public synchronized Entry findByCode(String code) {
        return code == null ? null : byCode.get(code.trim().toUpperCase(Locale.ROOT));
    }

    public synchronized List<Entry> snapshotEntries() {
        List<Entry> out = new ArrayList<>(byKey.values());
        out.sort((a, b) -> Integer.compare(a.seq, b.seq));
        return out;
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
        operationIdOwner.clear();
        hints.clear();
        learnedPositions.clear();
        siblingValues.clear();
        pendingRemaps.clear();
        version++;
    }

    private String uniqueOperationId(String base, String code) {
        String b = base == null || base.isEmpty() ? "api" : base;
        String candidate = b;
        int n = 2;
        while (operationIdOwner.containsKey(candidate) && !code.equals(operationIdOwner.get(candidate))) {
            candidate = b + "_" + n++;
        }
        operationIdOwner.put(candidate, code);
        return candidate;
    }

    static String formatCode(int n) {
        return n < 10000 ? String.format(Locale.ROOT, "A%04d", n) : "A" + n;
    }

    private static String buildKey(String method, String host, String template, String gql, String rpc, String split) {
        return method + " " + host + " " + structuralKey(template)
            + (gql.isEmpty() ? "" : "#" + gql)
            + (rpc.isEmpty() ? "" : "|rpc=" + rpc.toLowerCase(Locale.ROOT))
            + (split.isEmpty() ? "" : "|" + split.toLowerCase(Locale.ROOT));
    }

    private static List<String> splitSegs(String template) {
        List<String> out = new ArrayList<>();
        for (String s : stripQuery(template).split("/")) {
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    private static String joinSegs(List<String> segs, boolean trailingSlash) {
        String t = segs.isEmpty() ? "/" : "/" + String.join("/", segs);
        return trailingSlash && !"/".equals(t) ? t + "/" : t;
    }

    private static String stripQuery(String p) {
        if (p == null) {
            return "/";
        }
        int q = p.indexOf('?');
        return q >= 0 ? p.substring(0, q) : p;
    }

    private static String queryPart(String p) {
        if (p == null) {
            return "";
        }
        int q = p.indexOf('?');
        return q >= 0 ? p.substring(q) : "";
    }

    /** Template with every placeholder collapsed to "{}" and lower-cased literals, no trailing slash. */
    public static String structuralKey(String template) {
        if (template == null || template.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : stripQuery(template).split("/")) {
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
        return runtimeKey.endsWith(hintKey);
    }

    /** Unmodifiable view for tests/diagnostics. */
    public synchronized Map<String, Entry> asMap() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(byKey));
    }
}
