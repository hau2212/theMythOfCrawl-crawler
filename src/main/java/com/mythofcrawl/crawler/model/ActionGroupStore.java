package com.mythofcrawl.crawler.model;

import burp.api.montoya.core.HighlightColor;
import com.mythofcrawl.crawler.core.naming.ApiCatalog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe store of action groups, the API calls they triggered, and audit NOTEs.
 *
 * Improvements over v1:
 * - {@link ReentrantReadWriteLock} allows concurrent EDT reads without blocking each other.
 * - O(1) per-group dedup lookup using cached {@link ApiCall#paramSig} and index map.
 * - Monotonic {@code sessionEpoch} and {@code callUid} across {@link #clear()} resets so
 *   ExtenderPushManager never collides with pre-reset ledger rows.
 * - Strict {@code MAX_NOTES} accounting: {@code severityCounts} only increments when a note
 *   is actually retained, with {@code overflowNoteCount} and {@code droppedCallCount} tracked.
 */
public final class ActionGroupStore {

    private static final int MAX_GROUPS = 8000;
    private static final int MAX_CALLS_PER_GROUP = 500;
    private static final int MAX_NOTES = 30000;
    /** Calls captured within this window after a state-changing call of the same group are its cascade. */
    static final long CASCADE_WINDOW_MS = 20_000L;

    private static final class EndpointStats {
        final Set<String> firstParams;
        final String firstGroupPath;
        final Set<Integer> groupIds = new LinkedHashSet<>();
        final Map<String, String> paramSigToGroupPath = new LinkedHashMap<>();
        final Set<Integer> statuses = new LinkedHashSet<>();

        EndpointStats(Set<String> firstParams, String firstGroupPath) {
            this.firstParams = new LinkedHashSet<>(firstParams);
            this.firstGroupPath = firstGroupPath;
        }
    }

    private final ReentrantReadWriteLock rwl = new ReentrantReadWriteLock();
    private final AtomicInteger seq = new AtomicInteger(0);
    private final AtomicLong version = new AtomicLong(0);
    private final AtomicLong sessionEpoch = new AtomicLong(1);
    private final AtomicLong callUidSeq = new AtomicLong(0);

    private final LinkedHashMap<String, ActionGroup> byPath = new LinkedHashMap<>();
    private final Map<Integer, ActionGroup> byId = new HashMap<>();
    private final Map<Long, ApiCall> byCallUid = new HashMap<>();
    private final Map<String, EndpointStats> endpoints = new HashMap<>();
    private final List<AuditNote> notes = new ArrayList<>();
    private int totalCalls = 0;
    private final int[] severityCounts = new int[AuditNote.Severity.values().length];
    private int overflowNoteCount = 0;
    private int droppedCallCount = 0;
    /** Session API inventory: stable codes (A0001...), operationIds, Vietnamese names, JS static hints. */
    private final ApiCatalog catalog = new ApiCatalog();

    public ApiCatalog getCatalog() {
        return catalog;
    }

    public long version() {
        return version.get();
    }

    public long getSessionEpoch() {
        return sessionEpoch.get();
    }

    public void touchVersion() {
        version.incrementAndGet();
    }

    public ActionGroup openGroup(String actionPath, String kind, String label, String pageUrl) {
        String key = actionPath != null && !actionPath.trim().isEmpty() ? actionPath.trim() : "/ > (unknown)";
        rwl.writeLock().lock();
        try {
            ActionGroup g = byPath.get(key);
            if (g != null) {
                g.touch();
                version.incrementAndGet();
                return g;
            }
            if (byPath.size() >= MAX_GROUPS) {
                key = "/ > (vượt giới hạn nhóm)";
                g = byPath.get(key);
                if (g != null) {
                    g.touch();
                    version.incrementAndGet();
                    return g;
                }
            }
            g = new ActionGroup(seq.incrementAndGet(), key, kind, label, pageUrl, System.currentTimeMillis());
            byPath.put(key, g);
            byId.put(g.id, g);
            version.incrementAndGet();
            return g;
        } finally {
            rwl.writeLock().unlock();
        }
    }

    public ActionGroup getGroup(int id) {
        rwl.readLock().lock();
        try {
            return byId.get(id);
        } finally {
            rwl.readLock().unlock();
        }
    }

    public ActionGroup findByPath(String actionPath) {
        if (actionPath == null) {
            return null;
        }
        String key = actionPath.trim();
        rwl.readLock().lock();
        try {
            return byPath.get(key);
        } finally {
            rwl.readLock().unlock();
        }
    }

    public ApiCall findCallByUid(long callUid) {
        if (callUid <= 0) {
            return null;
        }
        rwl.readLock().lock();
        try {
            return byCallUid.get(callUid);
        } finally {
            rwl.readLock().unlock();
        }
    }

    public void updateCallTriage(ApiCall call, HighlightColor color, ReviewStatus status, String comment) {
        if (call == null) {
            return;
        }
        if (color != null) {
            call.setHighlightColor(color);
        }
        if (status != null) {
            call.setReviewStatus(status);
        }
        if (comment != null) {
            call.setUserComment(comment);
        }
        version.incrementAndGet();
    }

    public ApiCall recordCall(
        ActionGroup group,
        CapturedApiEntry cap,
        String endpointKey,
        String graphqlOp,
        String excelStt,
        String excelPath,
        boolean excelLoaded,
        boolean excelUpgraded
    ) {
        return recordCall(group, cap, endpointKey, graphqlOp, excelStt, excelPath, excelLoaded, excelUpgraded, "");
    }

    /**
     * Records one API call into the group and computes audit notes.
     *
     * @return the stored (or de-duplicated existing) call, or null when the group is full.
     */
    public ApiCall recordCall(
        ActionGroup group,
        CapturedApiEntry cap,
        String endpointKey,
        String graphqlOp,
        String excelStt,
        String excelPath,
        boolean excelLoaded,
        boolean excelUpgraded,
        String mimeType
    ) {
        if (group == null || cap == null) {
            return null;
        }
        String sig = paramSig(cap.paramKeys);
        if (!cap.isStaticFile() && endpointKey != null) {
            // ?action=save vs ?action=delete, JSON-RPC "method", declared split params => distinct APIs everywhere
            String body = requestBodyText(cap);
            String rpc = jsonRpcMethod(cap.requestContentType, body);
            if (rpc.isEmpty()) {
                rpc = com.mythofcrawl.crawler.core.naming.ApiNamer.rpcAction(cap.requestPathWithQuery);
            }
            String split = splitDiscriminator(cap.requestPathWithQuery, cap.requestContentType, body);
            String disc = (rpc.isEmpty() ? "" : "fn=" + rpc) + (split.isEmpty() ? "" : (rpc.isEmpty() ? "" : "&") + split);
            if (!disc.isEmpty()) {
                endpointKey = endpointKey + " [" + disc + "]";
            }
        }

        rwl.writeLock().lock();
        try {
            ApiCall exactDup = group.findDuplicateCall(endpointKey, sig, cap.statusCode, cap.getIdentityLabel());
            if (exactDup != null) {
                exactDup.incrementHits();
                if (!cap.isStaticFile()) {
                    observeInCatalog(cap, graphqlOp, mimeType, group);
                    applyCatalogRemaps();
                }
                version.incrementAndGet();
                return exactDup;
            }
            if (group.callCount() >= MAX_CALLS_PER_GROUP) {
                droppedCallCount++;
                return null;
            }

            ApiCall sameEndpointInGroup = group.firstCallForEndpoint(endpointKey);
            long uid = callUidSeq.incrementAndGet();
            long epoch = sessionEpoch.get();
            ApiCall call = new ApiCall(
                uid, epoch, group.id, group.actionPath, group.callCount() + 1, cap,
                endpointKey, graphqlOp, excelStt, excelPath, mimeType, version::incrementAndGet,
                group.getActionTrail());
            if (cap.isStaticFile()) {
                // static files (JS/CSS/map) are kept only for Logger++ push: no inventory code, no cascade logic
                group.addCall(call);
                call.setOrderInGroup(group.callCount());
                byCallUid.put(uid, call);
                totalCalls++;
                version.incrementAndGet();
                return call;
            }
            ApiCatalog.Entry inv = observeInCatalog(cap, graphqlOp, mimeType, group);
            call.applyCatalogEntry(inv);
            applyCatalogRemaps();
            // Causal chain: the most recent state-changing call already in this action group is the trigger
            ApiCall trigger = null;
            for (ApiCall prior : group.getCalls()) {
                long gap = cap.capturedAtMillis - prior.capture.capturedAtMillis;
                if (prior.isStateChanging() && gap >= 0 && gap <= CASCADE_WINDOW_MS && !prior.capture.isStaticFile()
                    && prior.capture.getIdentityLabel().equals(cap.getIdentityLabel())) {
                    trigger = prior;
                }
            }
            group.addCall(call);
            call.setOrderInGroup(group.callCount());
            byCallUid.put(uid, call);
            totalCalls++;
            if (trigger != null && trigger != call) {
                call.setCausedBy(trigger);
                if (!call.isStateChanging()) {
                    addNote(call, AuditNote.Severity.INFO, AuditNote.Type.CASCADE,
                        "Chạy theo sau thao tác " + trigger.inventoryLabel() + " (nên đẩy kèm để có trạng thái đúng)");
                }
            }

            EndpointStats es = endpoints.get(endpointKey);
            int status = cap.statusCode;
            if (cap.isHeld()) {
                addNote(call, AuditNote.Severity.INFO, AuditNote.Type.HELD_ACTION,
                    "Bị giữ lại (" + CapturedApiEntry.friendlyHoldMode(cap.holdMode) + "): server chưa nhận request này."
                        + " Duyệt rồi đẩy qua Logger++ để gửi thật và lấy HTTP status thật.");
                if (es == null) {
                    es = new EndpointStats(cap.paramKeys, group.actionPath);
                    endpoints.put(endpointKey, es);
                }
                es.groupIds.add(group.id);
                es.paramSigToGroupPath.putIfAbsent(sig, group.actionPath);
                version.incrementAndGet();
                return call;
            }

            if (sameEndpointInGroup != null) {
                Set<String> prev = sameEndpointInGroup.capture.paramKeys;
                if (!sameEndpointInGroup.paramSig.equals(sig)) {
                    addNote(call, AuditNote.Severity.WARN, AuditNote.Type.PARAM_DIFF,
                        "Cùng nhóm, khác tham số so với API #" + sameEndpointInGroup.index + describeDiff(cap.paramKeys, prev));
                } else if (!sameEndpointInGroup.isHeld() && sameEndpointInGroup.capture.statusCode != status) {
                    addNote(call, AuditNote.Severity.WARN, AuditNote.Type.STATUS_DIFF,
                        "Cùng nhóm, HTTP " + status + " khác API #" + sameEndpointInGroup.index
                            + " (HTTP " + sameEndpointInGroup.capture.statusCode + ")");
                }
            } else if (es != null) {
                if (!es.paramSigToGroupPath.containsKey(sig)) {
                    addNote(call, AuditNote.Severity.WARN, AuditNote.Type.PARAM_DIFF,
                        "Khác tham số so với lần đầu ở '" + es.firstGroupPath + "'" + describeDiff(cap.paramKeys, es.firstParams));
                }
                if (!es.statuses.isEmpty() && !es.statuses.contains(status)) {
                    addNote(call, AuditNote.Severity.WARN, AuditNote.Type.STATUS_DIFF,
                        "HTTP " + status + " khác các lần trước " + es.statuses + " (lần đầu ở '" + es.firstGroupPath + "')");
                }
            }

            if (status >= 500) {
                addNote(call, AuditNote.Severity.ERROR, AuditNote.Type.HTTP_SERVER_ERROR, "Server trả về HTTP " + status);
            } else if (status == 401 || status == 403) {
                addNote(call, AuditNote.Severity.ERROR, AuditNote.Type.AUTH,
                    "HTTP " + status + " - thiếu quyền hoặc mất phiên đăng nhập");
            } else if (status >= 400) {
                addNote(call, AuditNote.Severity.WARN, AuditNote.Type.HTTP_CLIENT_ERROR, "HTTP " + status);
            }

            if (excelLoaded && !call.inExcel) {
                addNote(call, AuditNote.Severity.INFO, AuditNote.Type.NOT_IN_EXCEL, "API không có trong file Excel");
            }
            if (excelUpgraded && call.inExcel) {
                addNote(call, AuditNote.Severity.INFO, AuditNote.Type.EXCEL_UPGRADE,
                    "Bản chính của STT " + call.excelStt + " được thay bằng lời gọi này (đầy đủ tham số hơn)");
            }

            if (es == null) {
                es = new EndpointStats(cap.paramKeys, group.actionPath);
                endpoints.put(endpointKey, es);
            }
            es.groupIds.add(group.id);
            es.paramSigToGroupPath.putIfAbsent(sig, group.actionPath);
            es.statuses.add(status);

            version.incrementAndGet();
            return call;
        } finally {
            rwl.writeLock().unlock();
        }
    }

    private ApiCatalog.Entry observeInCatalog(CapturedApiEntry cap, String graphqlOp, String mimeType, ActionGroup group) {
        String body = requestBodyText(cap);
        String rpcHint = jsonRpcMethod(cap.requestContentType, body);
        String split = splitDiscriminator(cap.requestPathWithQuery, cap.requestContentType, body);
        return catalog.observe(cap.method, cap.host, cap.requestPathWithQuery, graphqlOp, rpcHint, split,
            cap.requestContentType, mimeType, cap.isHeld(), cap.statusCode, group.actionPath, cap.fullUrl,
            group.pageUrl, cap.paramKeys);
    }

    /** Re-labels already recorded calls whose inventory entry was merged/renamed by the ID learner. */
    private void applyCatalogRemaps() {
        Map<String, ApiCatalog.Entry> remaps = catalog.drainRemaps();
        if (remaps.isEmpty()) {
            return;
        }
        for (ApiCall c : byCallUid.values()) {
            ApiCatalog.Entry e = remaps.get(c.getApiCode());
            if (e != null) {
                c.applyCatalogEntry(e);
            }
        }
    }

    /** Re-applies pending remaps (after a manual merge triggered from the UI). */
    public void refreshInventoryLabels() {
        rwl.writeLock().lock();
        try {
            applyCatalogRemaps();
            version.incrementAndGet();
        } finally {
            rwl.writeLock().unlock();
        }
    }

    private static String requestBodyText(CapturedApiEntry cap) {
        byte[] raw = cap.requestBytes;
        if (raw == null || raw.length == 0) {
            return "";
        }
        int start = -1;
        for (int i = 0; i + 3 < raw.length; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                start = i + 4;
                break;
            }
        }
        if (start < 0 || start >= raw.length) {
            return "";
        }
        int len = Math.min(raw.length - start, 64 * 1024);
        return new String(raw, start, len, java.nio.charset.StandardCharsets.UTF_8).trim();
    }

    /** JSON-RPC style {"jsonrpc":"2.0","method":"user.save"} (or {"method":"x","params":...}) function name. */
    static String jsonRpcMethod(String contentType, String body) {
        if (body == null || !body.startsWith("{") || body.length() > 64 * 1024) {
            return "";
        }
        if (contentType != null && !contentType.toLowerCase(java.util.Locale.ROOT).contains("json") && !body.contains("\"jsonrpc\"")) {
            return "";
        }
        try {
            Map<String, Object> obj = MiniJson.parseObject(body);
            Object m = obj.get("method");
            if (m instanceof String && (obj.containsKey("jsonrpc") || obj.containsKey("params"))) {
                String v = ((String) m).trim();
                return v.length() <= 80 ? v : "";
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** "type=daily" for each declared split parameter found in the query string or top-level JSON body. */
    String splitDiscriminator(String pathWithQuery, String contentType, String body) {
        java.util.Set<String> names = catalog.getSplitParams();
        if (names.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        Map<String, Object> json = null;
        for (String n : names) {
            String v = com.mythofcrawl.crawler.core.naming.ApiNamer.queryParam(pathWithQuery, n);
            if (v.isEmpty() && body != null && body.startsWith("{")) {
                if (json == null) {
                    try {
                        json = MiniJson.parseObject(body);
                    } catch (Exception ex) {
                        json = new LinkedHashMap<>();
                    }
                }
                for (Map.Entry<String, Object> e : json.entrySet()) {
                    if (e.getKey().equalsIgnoreCase(n) && e.getValue() != null && !(e.getValue() instanceof Map)
                        && !(e.getValue() instanceof List)) {
                        v = String.valueOf(e.getValue());
                    }
                }
            }
            if (!v.isEmpty() && v.length() <= 60) {
                parts.add(n + "=" + v);
            }
        }
        return String.join("&", parts);
    }

    private void addNote(ApiCall call, AuditNote.Severity sev, AuditNote.Type type, String msg) {
        AuditNote n = new AuditNote(sev, type, call.groupId, call.groupPath, call.index,
            call.capture.method, call.displayPath(), msg, System.currentTimeMillis());
        call.addNote(n);
        if (notes.size() < MAX_NOTES) {
            notes.add(n);
            severityCounts[sev.ordinal()]++;
        } else {
            overflowNoteCount++;
        }
    }

    /**
     * Thread-safely attaches an additional semantic audit NOTE (such as GraphQL 200 errors or
     * disguised JSON 401/500 envelopes) to a recorded {@link ApiCall}, deduplicating by {@link AuditNote.Type}.
     */
    public void attachCallNoteIfAbsent(ApiCall call, AuditNote.Severity sev, AuditNote.Type type, String msg) {
        if (call == null || sev == null || type == null || msg == null || msg.trim().isEmpty()) {
            return;
        }
        rwl.writeLock().lock();
        try {
            for (AuditNote existing : call.getNotes()) {
                if (existing.type == type) {
                    return;
                }
            }
            addNote(call, sev, type, msg.trim());
            version.incrementAndGet();
        } finally {
            rwl.writeLock().unlock();
        }
    }

    /**
     * Records a standalone group-level audit NOTE (e.g., external redirect link or deferred redirect trap
     * that did not yield a normal backend API call, so it still appears in Bảng NOTE and on the Group).
     */
    public AuditNote recordStandaloneNote(
        ActionGroup group,
        AuditNote.Severity sev,
        AuditNote.Type type,
        String method,
        String endpoint,
        String msg
    ) {
        if (group == null || type == null || msg == null || msg.trim().isEmpty()) {
            return null;
        }
        String safeMethod = (method != null && !method.trim().isEmpty()) ? method.trim() : "NAV";
        String safeEndpoint = (endpoint != null && !endpoint.trim().isEmpty()) ? endpoint.trim() : group.pageUrl;
        AuditNote.Severity safeSev = sev != null ? sev : AuditNote.Severity.INFO;

        rwl.writeLock().lock();
        try {
            for (AuditNote existing : group.getGroupNotes()) {
                if (existing.type == type && existing.endpoint.equals(safeEndpoint)) {
                    return existing;
                }
            }
            AuditNote n = new AuditNote(safeSev, type, group.id, group.actionPath, 0,
                safeMethod, safeEndpoint, msg.trim(), System.currentTimeMillis());
            group.addGroupNote(n);
            if (notes.size() < MAX_NOTES) {
                notes.add(n);
                severityCounts[safeSev.ordinal()]++;
            } else {
                overflowNoteCount++;
            }
            version.incrementAndGet();
            return n;
        } finally {
            rwl.writeLock().unlock();
        }
    }

    public int sharedGroupCount(String endpointKey) {
        rwl.readLock().lock();
        try {
            EndpointStats es = endpoints.get(endpointKey);
            return es != null ? es.groupIds.size() : 0;
        } finally {
            rwl.readLock().unlock();
        }
    }

    public List<String> sharedGroupPaths(String endpointKey) {
        rwl.readLock().lock();
        try {
            EndpointStats es = endpoints.get(endpointKey);
            List<String> out = new ArrayList<>();
            if (es == null) {
                return out;
            }
            for (Integer id : es.groupIds) {
                ActionGroup g = byId.get(id);
                if (g != null) {
                    out.add(g.actionPath);
                }
            }
            return out;
        } finally {
            rwl.readLock().unlock();
        }
    }

    public List<ActionGroup> snapshotGroups() {
        rwl.readLock().lock();
        try {
            return new ArrayList<>(byPath.values());
        } finally {
            rwl.readLock().unlock();
        }
    }

    public List<AuditNote> snapshotNotes() {
        rwl.readLock().lock();
        try {
            return new ArrayList<>(notes);
        } finally {
            rwl.readLock().unlock();
        }
    }

    public int groupCount() {
        rwl.readLock().lock();
        try {
            return byPath.size();
        } finally {
            rwl.readLock().unlock();
        }
    }

    public int totalCalls() {
        rwl.readLock().lock();
        try {
            return totalCalls;
        } finally {
            rwl.readLock().unlock();
        }
    }

    public int endpointCount() {
        rwl.readLock().lock();
        try {
            return endpoints.size();
        } finally {
            rwl.readLock().unlock();
        }
    }

    public int noteCount(AuditNote.Severity sev) {
        rwl.readLock().lock();
        try {
            return severityCounts[sev.ordinal()];
        } finally {
            rwl.readLock().unlock();
        }
    }

    public int getOverflowNoteCount() {
        rwl.readLock().lock();
        try {
            return overflowNoteCount;
        } finally {
            rwl.readLock().unlock();
        }
    }

    public int getDroppedCallCount() {
        rwl.readLock().lock();
        try {
            return droppedCallCount;
        } finally {
            rwl.readLock().unlock();
        }
    }

    public void clear() {
        rwl.writeLock().lock();
        try {
            // previous target's inventory, JS hints and learned ID rules must not leak into the next report
            catalog.resetObservations();
            byPath.clear();
            byId.clear();
            byCallUid.clear();
            endpoints.clear();
            notes.clear();
            totalCalls = 0;
            overflowNoteCount = 0;
            droppedCallCount = 0;
            for (int i = 0; i < severityCounts.length; i++) {
                severityCounts[i] = 0;
            }
            seq.set(0);
            sessionEpoch.incrementAndGet();
            version.incrementAndGet();
        } finally {
            rwl.writeLock().unlock();
        }
    }

    static String paramSig(Set<String> keys) {
        return ApiCall.computeParamSig(keys);
    }

    private static String describeDiff(Set<String> now, Set<String> before) {
        List<String> added = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String k : now) {
            if (!before.contains(k)) {
                added.add(k);
            }
        }
        for (String k : before) {
            if (!now.contains(k)) {
                missing.add(k);
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!added.isEmpty()) {
            sb.append(" | thêm [").append(String.join(", ", added)).append(']');
        }
        if (!missing.isEmpty()) {
            sb.append(" | thiếu [").append(String.join(", ", missing)).append(']');
        }
        return sb.toString();
    }
}
