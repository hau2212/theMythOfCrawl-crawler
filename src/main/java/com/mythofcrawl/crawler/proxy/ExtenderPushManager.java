package com.mythofcrawl.crawler.proxy;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ToolType;
import burp.api.montoya.http.HttpMode;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.handler.HttpHandler;
import burp.api.montoya.http.handler.HttpRequestToBeSent;
import burp.api.montoya.http.handler.HttpResponseReceived;
import burp.api.montoya.http.handler.RequestToBeSentAction;
import burp.api.montoya.http.handler.ResponseReceivedAction;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import com.mythofcrawl.crawler.core.auth.RoleProfile;
import com.mythofcrawl.crawler.core.auth.RoleStore;
import com.mythofcrawl.crawler.core.auth.SessionHeaderTracker;
import com.mythofcrawl.crawler.model.CrossRoleResult;
import com.mythofcrawl.crawler.model.ActionGroup;
import com.mythofcrawl.crawler.model.ApiCall;
import com.mythofcrawl.crawler.model.CapturedApiEntry;
import com.mythofcrawl.crawler.model.CrawlConfig;
import com.mythofcrawl.crawler.model.ExtenderPushEntry;

import java.io.File;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Explicitly user-triggered queue for replaying clean captured APIs via Burp's Extender tool channel
 * (`api.http().sendRequest`), so Logger++ (`Log From -> Extender`) captures only clean selected APIs
 * and forwards them to Elasticsearch with zero Proxy noise.
 *
 * STRICT PACKET INTEGRITY:
 * - Outgoing wire packets are NEVER modified (no extra headers or bytes added for correlation).
 * - Group metadata rides solely inside Burp Annotations (Comment) correlated via single-flight
 *   {@link AtomicReference} on the dispatch thread, preserving original {@link HttpMode}.
 * - Ledger items deduplicate by monotonic {@code callUid} so resets never collide.
 */
public final class ExtenderPushManager implements HttpHandler {

    private static final long COMMENT_TTL_MS = 60_000L;

    private static final class PendingAnnotation {
        final String comment;
        final String expectedHost;
        final long createdAtMs;

        PendingAnnotation(String comment, String expectedHost) {
            this.comment = comment;
            this.expectedHost = expectedHost != null ? expectedHost : "";
            this.createdAtMs = System.currentTimeMillis();
        }
    }

    private final MontoyaApi api;
    private final CrawlConfig config;
    private final Runnable onUpdated;
    private final Consumer<String> logger;

    private final AtomicInteger seq = new AtomicInteger(0);
    private final List<ExtenderPushEntry> entries = new ArrayList<>();
    private final AtomicBoolean pushing = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final AtomicReference<Thread> activePushThread = new AtomicReference<>();

    private final AtomicReference<PendingAnnotation> activePushAnnotation = new AtomicReference<>();
    private final ConcurrentHashMap<Integer, PendingAnnotation> activeMessageComments = new ConcurrentHashMap<>();
    private volatile SessionHeaderTracker sessionTracker;
    private volatile RoleStore roleStore;

    public ExtenderPushManager(
        MontoyaApi api,
        CrawlConfig config,
        Runnable onUpdated,
        Consumer<String> logger
    ) {
        this.api = api;
        this.config = config;
        this.onUpdated = onUpdated;
        this.logger = logger;
    }

    public void setRoleStore(RoleStore roleStore) {
        this.roleStore = roleStore;
    }

    public void setSessionTracker(SessionHeaderTracker tracker) {
        this.sessionTracker = tracker;
    }

    public boolean isPushing() {
        return pushing.get();
    }

    public void requestCancel() {
        cancelRequested.set(true);
        Thread t = activePushThread.get();
        if (t != null) {
            t.interrupt();
        }
    }

    public synchronized List<ExtenderPushEntry> snapshotEntries() {
        return new ArrayList<>(entries);
    }

    public synchronized int totalCount() {
        return entries.size();
    }

    public synchronized int pendingSelectedCount() {
        int c = 0;
        for (ExtenderPushEntry e : entries) {
            if (e.isSelected() && (e.getStatus() == ExtenderPushEntry.Status.QUEUED
                || e.getStatus() == ExtenderPushEntry.Status.FAILED
                || e.getStatus() == ExtenderPushEntry.Status.CANCELLED)) {
                c++;
            }
        }
        return c;
    }

    public synchronized int sentCount() {
        int c = 0;
        for (ExtenderPushEntry e : entries) {
            if (e.getStatus() == ExtenderPushEntry.Status.SENT) {
                c++;
            }
        }
        return c;
    }

    public synchronized int enqueueGroup(ActionGroup group) {
        if (group == null) {
            return 0;
        }
        return enqueueCalls(group.getCalls());
    }

    /**
     * Enqueues every state-changing call (POST/PUT/PATCH/DELETE, held actions, semantic mutations) together
     * with the cascade calls that followed it inside the same action group, in chronological order, so that
     * Logger++ receives "action -> refetch/detail" exactly as the UI produced it and every row carries the
     * real post-action server state.
     */
    public synchronized int enqueueActionChains(List<ActionGroup> groups) {
        if (groups == null || groups.isEmpty()) {
            return 0;
        }
        List<ApiCall> chain = new ArrayList<>();
        for (ActionGroup g : groups) {
            List<ApiCall> calls = g.getCalls();
            java.util.Set<Long> roots = new java.util.HashSet<>();
            for (ApiCall c : calls) {
                if (c.isStateChanging()) {
                    roots.add(c.callUid);
                }
            }
            if (roots.isEmpty()) {
                continue;
            }
            for (ApiCall c : calls) {
                if (roots.contains(c.callUid) || roots.contains(c.getCausedByCallUid())) {
                    chain.add(c);
                }
            }
        }
        return enqueueCalls(chain);
    }

    /** "Nạp file HTML" / "Nạp file JS-CSS": kind = "HTML", "JS", "CSS", "MAP" or "FILES" (JS+CSS+MAP). */
    public synchronized int enqueueFiles(List<ActionGroup> groups, String kind) {
        List<ApiCall> files = new ArrayList<>();
        if (groups != null) {
            for (ActionGroup g : groups) {
                for (ApiCall c : g.getCalls()) {
                    String k = c.capture.getResourceKind();
                    boolean match = "FILES".equals(kind) ? c.capture.isStaticFile() : kind.equals(k);
                    if (match) {
                        files.add(c);
                    }
                }
            }
        }
        return enqueueCalls(files);
    }

    /** Enqueues every API (not static files) captured by one crawl account ("A / account-a"). */
    public synchronized int enqueueByIdentity(List<ActionGroup> groups, String identity) {
        List<ApiCall> out = new ArrayList<>();
        if (groups != null) {
            for (ActionGroup g : groups) {
                for (ApiCall c : g.getCalls()) {
                    if (!c.capture.isStaticFile() && identity.equals(c.capture.getIdentityLabel())) {
                        out.add(c);
                    }
                }
            }
        }
        return enqueueCalls(out);
    }

    /** Enqueues only the actions that were held/dropped/drafted during crawl (never reached the server). */
    public synchronized int enqueueHeldActions(List<ActionGroup> groups) {
        List<ApiCall> held = new ArrayList<>();
        if (groups != null) {
            for (ActionGroup g : groups) {
                for (ApiCall c : g.getCalls()) {
                    if (c.isHeld()) {
                        held.add(c);
                    }
                }
            }
        }
        return enqueueCalls(held);
    }

    public synchronized int enqueueCalls(List<ApiCall> calls) {
        if (calls == null || calls.isEmpty()) {
            return 0;
        }
        // Chronological replay order preserves server state evolution (create -> list -> detail -> delete)
        List<ApiCall> ordered = new ArrayList<>(calls);
        ordered.removeIf(c -> c == null || c.capture == null);
        ordered.sort(java.util.Comparator
            .comparingLong((ApiCall c) -> c.capture.capturedAtMillis)
            .thenComparingLong(c -> c.callUid));
        int added = 0;
        for (ApiCall call : ordered) {
            if (call == null || call.capture == null) {
                continue;
            }
            if (isAlreadyQueued(call)) {
                continue;
            }
            entries.add(new ExtenderPushEntry(seq.incrementAndGet(), call));
            added++;
        }
        if (added > 0 && onUpdated != null) {
            onUpdated.run();
        }
        return added;
    }

    private boolean isAlreadyQueued(ApiCall call) {
        for (ExtenderPushEntry e : entries) {
            boolean active = (e.getStatus() == ExtenderPushEntry.Status.QUEUED
                || e.getStatus() == ExtenderPushEntry.Status.SENDING);
            if (!active) {
                continue;
            }
            if (call.callUid > 0 && e.callUid > 0) {
                if (e.callUid == call.callUid) {
                    return true;
                }
            } else if (e.groupId == call.groupId && e.callIndex == call.index) {
                return true;
            }
        }
        return false;
    }

    public synchronized void clearAll() {
        if (pushing.get()) {
            return;
        }
        entries.clear();
        seq.set(0);
        if (onUpdated != null) {
            onUpdated.run();
        }
    }

    public synchronized void clearFinished() {
        entries.removeIf(e -> e.getStatus() == ExtenderPushEntry.Status.SENT
            || e.getStatus() == ExtenderPushEntry.Status.CANCELLED);
        if (onUpdated != null) {
            onUpdated.run();
        }
    }

    public synchronized void selectAll(boolean sel) {
        for (ExtenderPushEntry e : entries) {
            e.setSelected(sel);
        }
        if (onUpdated != null) {
            onUpdated.run();
        }
    }

    public synchronized void requeueSelected() {
        for (ExtenderPushEntry e : entries) {
            if (e.isSelected() && e.getStatus() != ExtenderPushEntry.Status.SENDING) {
                e.setStatus(ExtenderPushEntry.Status.QUEUED);
                e.setErrorText("");
            }
        }
        if (onUpdated != null) {
            onUpdated.run();
        }
    }

    /** Starts pushing queued & checked items sequentially on a background daemon thread. */
    public boolean startPushAsync(int delayMs) {
        if (api == null) {
            if (logger != null) {
                logger.accept("Chỉ đẩy được qua Extender khi đang chạy trong Burp Suite.");
            }
            return false;
        }
        if (!pushing.compareAndSet(false, true)) {
            return false;
        }
        cancelRequested.set(false);
        final int safeDelay = Math.max(0, Math.min(10000, delayMs));

        Thread t = new Thread(() -> {
            activePushThread.set(Thread.currentThread());
            int okCount = 0;
            int failCount = 0;
            try {
                List<ExtenderPushEntry> batch = new ArrayList<>();
                synchronized (ExtenderPushManager.this) {
                    for (ExtenderPushEntry e : entries) {
                        if (e.isSelected() && (e.getStatus() == ExtenderPushEntry.Status.QUEUED
                            || e.getStatus() == ExtenderPushEntry.Status.FAILED
                            || e.getStatus() == ExtenderPushEntry.Status.CANCELLED)) {
                            batch.add(e);
                        }
                    }
                }
                if (logger != null) {
                    logger.accept("Bắt đầu đẩy " + batch.size() + " API sạch qua kênh Extender -> Logger++ (delay " + safeDelay + "ms)...");
                }
                SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS");
                for (int i = 0; i < batch.size(); i++) {
                    ExtenderPushEntry item = batch.get(i);
                    if (cancelRequested.get()) {
                        item.setStatus(ExtenderPushEntry.Status.CANCELLED);
                        continue;
                    }
                    item.setStatus(ExtenderPushEntry.Status.SENDING);
                    notifyUi();

                    try {
                        CapturedApiEntry cap = item.capture;
                        HttpService svc = HttpService.httpService(cap.host, cap.port, cap.https);
                        HttpRequest req = cap.toMontoyaRequest(svc);
                        // Strict packet integrity: never add correlation headers; only apply user header filter if explicitly toggled ON
                        req = config.getHeaderFilterProfile()
                            .applyToMontoyaRequest(req, cap.host, cap.fullUrl, true);
                        req = refreshSessionHeaders(req, cap.host, item);
                        if (config.isStripCacheHeadersOnPush()) {
                            req = IdentityInjector.stripConditionalHeaders(req);
                        }

                        activePushAnnotation.set(new PendingAnnotation(item.buildBurpComment(), svc.host()));
                        item.setPushedAtText(fmt.format(new Date()));
                        HttpMode mode = cap.getHttpMode();
                        HttpRequestResponse res;
                        try {
                            res = api.http().sendRequest(req, mode);
                        } finally {
                            activePushAnnotation.set(null);
                        }
                        int st = res != null && res.hasResponse() ? res.response().statusCode() : 0;
                        item.setPushedHttpStatus(st);
                        item.setStatus(ExtenderPushEntry.Status.SENT);
                        item.setErrorText("");
                        okCount++;
                    } catch (Exception ex) {
                        activePushAnnotation.set(null);
                        item.setStatus(ExtenderPushEntry.Status.FAILED);
                        item.setErrorText(ex.getMessage() != null ? ex.getMessage() : "Error");
                        failCount++;
                    }
                    notifyUi();

                    if (i + 1 < batch.size() && safeDelay > 0 && !cancelRequested.get()) {
                        try {
                            Thread.sleep(safeDelay);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            cancelRequested.set(true);
                        }
                    }
                }
                if (cancelRequested.get()) {
                    synchronized (ExtenderPushManager.this) {
                        for (ExtenderPushEntry e : entries) {
                            if (e.getStatus() == ExtenderPushEntry.Status.SENDING) {
                                e.setStatus(ExtenderPushEntry.Status.CANCELLED);
                            }
                        }
                    }
                }
                if (logger != null) {
                    logger.accept("Hoàn tất đẩy qua Extender: thành công " + okCount + ", lỗi " + failCount
                        + (cancelRequested.get() ? " (đã hủy giữa chừng)." : "."));
                }
            } finally {
                activePushAnnotation.set(null);
                activePushThread.set(null);
                pushing.set(false);
                pruneOldPending();
                notifyUi();
            }
        }, "MythCrawler-ExtenderPush");
        t.setDaemon(true);
        t.start();
        return true;
    }

    /**
     * Replaces session-bearing headers that already exist in the captured request (Cookie, Authorization,
     * CSRF...) with the most recent live value seen in Proxy traffic for the same host. Never adds headers.
     */
    private HttpRequest refreshSessionHeaders(HttpRequest req, String host, ExtenderPushEntry item) {
        SessionHeaderTracker tracker = this.sessionTracker;
        if (tracker == null || req == null || !config.isRefreshAuthOnPush()) {
            item.setRefreshedHeaders("");
            return req;
        }
        try {
            java.util.Map<String, String> current = new java.util.LinkedHashMap<>();
            for (burp.api.montoya.http.message.HttpHeader h : req.headers()) {
                if (SessionHeaderTracker.isTracked(h.name()) && !current.containsKey(h.name())) {
                    current.put(h.name(), h.value());
                }
            }
            java.util.Map<String, String> fresh = tracker.computeRefresh(host, item.identityLabel, current);
            HttpRequest out = req;
            for (java.util.Map.Entry<String, String> e : fresh.entrySet()) {
                out = out.withUpdatedHeader(e.getKey(), e.getValue());
            }
            item.setRefreshedHeaders(String.join(", ", fresh.keySet()));
            return out;
        } catch (Exception ex) {
            item.setRefreshedHeaders("");
            return req;
        }
    }

    /**
     * "Thử quyền chéo": replays APIs captured by one account with another account's identity headers/cookies
     * and its latest live session (Cookie/Authorization seen while crawling as that account), then judges
     * whether the second account could see the same data. GET/HEAD only unless {@code allowStateChanging}.
     * Runs synchronously (call it off the EDT). Requests go through the Extender channel tagged
     * "[theMythOfCrawl][THỬ QUYỀN]" in the Burp comment so they can be filtered out in Logger++.
     */
    public List<CrossRoleResult> runCrossRoleTest(List<ApiCall> calls, RoleProfile target, boolean allowStateChanging,
                                                  int delayMs, java.util.function.Consumer<CrossRoleResult> onResult) {
        List<CrossRoleResult> out = new ArrayList<>();
        if (api == null || calls == null || target == null) {
            return out;
        }
        if (!pushing.compareAndSet(false, true)) {
            if (logger != null) {
                logger.accept("Đang đẩy Logger++, hãy chờ xong rồi mới Thử quyền chéo.");
            }
            return out;
        }
        cancelRequested.set(false);
        try {
            String targetId = target.identityLabel();
            for (ApiCall call : calls) {
                if (cancelRequested.get()) {
                    break;
                }
                CapturedApiEntry cap = call.capture;
                if (cap == null || cap.isStaticFile()) {
                    continue;
                }
                String sourceId = cap.getIdentityLabel();
                if (call.isStateChanging() && !allowStateChanging) {
                    CrossRoleResult skipped = new CrossRoleResult(call.callUid, call.getApiCode(), call.getApiNameVi(),
                        cap.method, cap.requestPathWithQuery, sourceId, targetId, cap.statusCode, cap.responseLength,
                        0, 0, CrossRoleResult.Verdict.SKIPPED);
                    out.add(skipped);
                    if (onResult != null) {
                        onResult.accept(skipped);
                    }
                    continue;
                }
                CrossRoleResult res;
                try {
                    HttpService svc = HttpService.httpService(cap.host, cap.port, cap.https);
                    HttpRequest req = cap.toMontoyaRequest(svc);
                    RoleStore rs = this.roleStore;
                    RoleProfile source = rs != null ? rs.findByIdentityLabel(sourceId) : null;
                    if (source != null) {
                        req = IdentityInjector.strip(req, source);
                    }
                    req = IdentityInjector.apply(req, target);
                    SessionHeaderTracker tracker = this.sessionTracker;
                    if (tracker != null) {
                        java.util.Map<String, String> current = new java.util.LinkedHashMap<>();
                        for (burp.api.montoya.http.message.HttpHeader h : req.headers()) {
                            if (SessionHeaderTracker.isTracked(h.name()) && !current.containsKey(h.name())
                                && !target.headers.containsKey(h.name())) {
                                current.put(h.name(), h.value());
                            }
                        }
                        for (java.util.Map.Entry<String, String> e
                            : tracker.computeRefresh(cap.host, targetId, current).entrySet()) {
                            req = req.withUpdatedHeader(e.getKey(), e.getValue());
                        }
                    }
                    req = IdentityInjector.stripConditionalHeaders(req);
                    String comment = "[theMythOfCrawl][THỬ QUYỀN] " + sourceId + " -> " + targetId + " | "
                        + call.getApiCode() + " " + call.getOperationId() + " | UI: " + call.groupPath;
                    activePushAnnotation.set(new PendingAnnotation(comment, svc.host()));
                    HttpRequestResponse rr;
                    try {
                        rr = api.http().sendRequest(req, cap.getHttpMode());
                    } finally {
                        activePushAnnotation.set(null);
                    }
                    int st = rr != null && rr.hasResponse() ? rr.response().statusCode() : 0;
                    int len = rr != null && rr.hasResponse() ? rr.response().body().length() : 0;
                    int srcLen = cap.responseLength;
                    res = new CrossRoleResult(call.callUid, call.getApiCode(), call.getApiNameVi(), cap.method,
                        cap.requestPathWithQuery, sourceId, targetId, cap.statusCode, srcLen, st, len,
                        CrossRoleResult.judge(cap.isHeld() ? 0 : cap.statusCode, srcLen, st, len));
                } catch (Exception ex) {
                    activePushAnnotation.set(null);
                    res = new CrossRoleResult(call.callUid, call.getApiCode(), call.getApiNameVi(), cap.method,
                        cap.requestPathWithQuery, sourceId, targetId, cap.statusCode, cap.responseLength, 0, 0,
                        CrossRoleResult.Verdict.FAILED);
                }
                out.add(res);
                if (onResult != null) {
                    onResult.accept(res);
                }
                if (delayMs > 0) {
                    try {
                        Thread.sleep(Math.min(10000, delayMs));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            activePushAnnotation.set(null);
            pushing.set(false);
            pruneOldPending();
        }
        return out;
    }

    private void notifyUi() {
        if (onUpdated != null) {
            onUpdated.run();
        }
    }

    @Override
    public RequestToBeSentAction handleHttpRequestToBeSent(HttpRequestToBeSent req) {
        if (req.toolSource() != null && req.toolSource().isFromTool(ToolType.EXTENSIONS)) {
            PendingAnnotation active = activePushAnnotation.get();
            if (active != null && (System.currentTimeMillis() - active.createdAtMs) < COMMENT_TTL_MS) {
                HttpService svc = req.httpService();
                String reqHost = svc != null && svc.host() != null ? svc.host() : "";
                if (active.expectedHost.isEmpty() || active.expectedHost.equalsIgnoreCase(reqHost)) {
                    if (activePushAnnotation.compareAndSet(active, null)) {
                        if (activeMessageComments.size() > 2048) {
                            pruneOldPending();
                        }
                        activeMessageComments.put(req.messageId(), active);
                        // Keep exact HTTP packet untouched; attach Burp Comment metadata only
                        return RequestToBeSentAction.continueWith(req, req.annotations().withNotes(active.comment));
                    }
                }
            }
        }
        return RequestToBeSentAction.continueWith(req);
    }

    @Override
    public ResponseReceivedAction handleHttpResponseReceived(HttpResponseReceived resp) {
        PendingAnnotation meta = activeMessageComments.remove(resp.messageId());
        if (meta != null && meta.comment != null && !meta.comment.isEmpty()) {
            return ResponseReceivedAction.continueWith(resp, resp.annotations().withNotes(meta.comment));
        }
        return ResponseReceivedAction.continueWith(resp);
    }

    private void pruneOldPending() {
        long now = System.currentTimeMillis();
        activeMessageComments.entrySet().removeIf(e -> (now - e.getValue().createdAtMs) > COMMENT_TTL_MS);
    }

    /** Exports 1-to-1 timestamped Push Ledger CSV so the user can cross-reference names on Elastic UI. */
    public void exportLedgerCsv(File file) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("#,Gio Day,Trang Thai,Ma API,operationId,Ten API,Loai,Ten Nhom (Action Path),Method,Endpoint,Params,Excel STT,HTTP Goc,HTTP Day,Ket qua,Lam moi phien,Sau action,NOTE\n");
        for (ExtenderPushEntry e : snapshotEntries()) {
            sb.append(e.seq).append(',')
              .append(csv(e.getPushedAtText())).append(',')
              .append(csv(e.getStatus().label)).append(',')
              .append(csv(e.apiCode)).append(',')
              .append(csv(e.operationId)).append(',')
              .append(csv(e.apiNameVi)).append(',')
              .append(csv(e.categoryLabel)).append(',')
              .append(csv(e.groupPath)).append(',')
              .append(csv(e.method)).append(',')
              .append(csv(e.endpoint)).append(',')
              .append(csv(e.paramsSummary)).append(',')
              .append(csv(e.excelStt)).append(',')
              .append(csv(e.originalStatusLabel())).append(',')
              .append(e.getPushedHttpStatus() > 0 ? String.valueOf(e.getPushedHttpStatus()) : "-").append(',')
              .append(csv(e.verdict())).append(',')
              .append(csv(e.getRefreshedHeaders())).append(',')
              .append(csv(e.causedByLabel)).append(',')
              .append(csv(e.notesSummary)).append('\n');
        }
        try (Writer w = new OutputStreamWriter(Files.newOutputStream(file.toPath()), StandardCharsets.UTF_8)) {
            w.write(sb.toString());
        }
    }

    private static String csv(String v) {
        if (v == null) {
            return "\"\"";
        }
        String safe = v;
        if (!"-".equals(safe) && !safe.isEmpty()) {
            char first = safe.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                safe = "'" + safe;
            }
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }
}
