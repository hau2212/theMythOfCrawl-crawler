package com.mythofcrawl.crawler;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.HttpMode;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.proxy.MessageReceivedAction;
import burp.api.montoya.proxy.http.InterceptedRequest;
import burp.api.montoya.proxy.http.ProxyRequestReceivedAction;
import com.mythofcrawl.crawler.core.auth.SessionHeaderTracker;
import com.mythofcrawl.crawler.core.guardrail.ActionGateAuditLog;
import com.mythofcrawl.crawler.core.guardrail.GuardrailMode;
import com.mythofcrawl.crawler.core.guardrail.HttpEncodingGuard;
import com.mythofcrawl.crawler.core.guardrail.PolicyLedger;
import com.mythofcrawl.crawler.core.guardrail.PolicyRule;
import com.mythofcrawl.crawler.core.guardrail.PolicyScope;
import com.mythofcrawl.crawler.core.guardrail.ProxyInterceptQueue;
import com.mythofcrawl.crawler.core.naming.ApiCatalog;
import com.mythofcrawl.crawler.core.naming.ApiNamer;
import com.mythofcrawl.crawler.excel.ApiInventoryExporter;
import com.mythofcrawl.crawler.excel.ExcelSpecMatcher;
import com.mythofcrawl.crawler.excel.SimpleXlsxReader;
import com.mythofcrawl.crawler.model.ActionGroup;
import com.mythofcrawl.crawler.model.ActionGroupStore;
import com.mythofcrawl.crawler.model.ApiCall;
import com.mythofcrawl.crawler.model.AuditNote;
import com.mythofcrawl.crawler.model.CapturedApiEntry;
import com.mythofcrawl.crawler.model.CrawlConfig;
import com.mythofcrawl.crawler.model.CrawlState;
import com.mythofcrawl.crawler.model.ExtenderPushEntry;
import com.mythofcrawl.crawler.model.MiniJson;
import com.mythofcrawl.crawler.proxy.ControlPlaneHandler;
import com.mythofcrawl.crawler.proxy.ExtenderPushManager;
import com.mythofcrawl.crawler.proxy.HtmlAgentInjector;
import com.mythofcrawl.crawler.proxy.StaticJsScanner;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * V_1.2 upgrade tests: API naming without Excel, inventory codes, held-action capture & in-flight release,
 * cascade chains, Logger++ push (ordering, session refresh, verdict), XLSX inventory export + re-import,
 * and verb-aware static JS call-site discovery.
 */
public final class InventoryUpgradeTests {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        MockMontoyaSupport.installFactory();
        Path tmp = Files.createTempDirectory("mythofcrawl_inventory_tests_");
        try {
            testApiNamer();
            testApiCatalogCodesHintsAndSuffixMatching();
            testHeldCallCascadeAndNotes();
            testSmartVirtualEcho();
            testControlPlaneHoldRecordsAndReleasesInFlight();
            testPushChainsOrderingSessionRefreshAndVerdict();
            testXlsxInventoryExportAndReimport(tmp);
            testStaticJsCallSiteDiscovery();
            System.out.println("ALL INVENTORY UPGRADE TESTS PASSED (" + passed + " test groups verified).");
        } finally {
            deleteRecursive(tmp.toFile());
        }
    }

    // ------------------------------------------------------------------

    private static void testApiNamer() {
        check("GET", "/api/v1/orders?page=2", "listOrders", "/api/v1/orders", ApiNamer.Category.READ_LIST);
        check("GET", "/api/v1/orders/123", "getOrder", "/api/v1/orders/{orderId}", ApiNamer.Category.READ_ONE);
        check("POST", "/api/v1/orders", "createOrder", "/api/v1/orders", ApiNamer.Category.CREATE);
        check("PUT", "/api/v1/orders/9f8a7b6c-1234-4abc-9def-0123456789ab", "updateOrder", "/api/v1/orders/{orderId}",
            ApiNamer.Category.UPDATE);
        check("DELETE", "/api/v1/orders/123/items/77", "deleteOrderItem", "/api/v1/orders/{orderId}/items/{itemId}",
            ApiNamer.Category.DELETE);
        check("POST", "/api/v1/orders/123/cancel", "cancelOrder", "/api/v1/orders/{orderId}/cancel", ApiNamer.Category.ACTION);
        check("GET", "/api/products/search?q=x", "searchProducts", "/api/products/search", ApiNamer.Category.SEARCH);
        check("POST", "/api/getUserInfo", "getUserInfo", "/api/getUserInfo", ApiNamer.Category.READ_ONE);
        check("POST", "/index.php?action=saveUser", "saveUser", "/index.php", ApiNamer.Category.RPC);
        check("GET", "/admin/orders/ORD-2024-000123", "getAdminOrder", "/admin/orders/{orderId}", ApiNamer.Category.READ_ONE);
        check("GET", "/api/users/john@x.com/addresses", "listUserAddresses", "/api/users/{email}/addresses",
            ApiNamer.Category.READ_LIST);
        check("GET", "/api/v1/user-groups/12/members", "listUserGroupMembers",
            "/api/v1/user-groups/{userGroupId}/members", ApiNamer.Category.READ_LIST);
        ApiNamer.Naming gql = ApiNamer.name("POST", "/graphql", "CreateOrder", "application/json", "");
        assertEquals("createOrder", gql.operationId, "GraphQL op name becomes operationId");
        assertEquals(ApiNamer.Category.GRAPHQL_MUTATION, gql.category, "GraphQL create* is a mutation");
        assertTrue(ApiNamer.name("POST", "/auth/login").category == ApiNamer.Category.AUTH, "login is AUTH");
        assertTrue(ApiNamer.name("POST", "/api/files/upload").category == ApiNamer.Category.UPLOAD, "upload category");
        assertTrue(ApiNamer.name("POST", "/api/v1/orders").nameVi.startsWith("Tạo mới"), "Vietnamese name for create");
        assertTrue(ApiNamer.isDynamicSegment("01ARZ3NDEKTSV4RRFFQ69G5FAV"), "ULID is dynamic");
        assertTrue(!ApiNamer.isDynamicSegment("v2"), "version segment is not dynamic");
        assertTrue(!ApiNamer.isDynamicSegment("oauth2"), "oauth2 is not dynamic");
        passed++;
    }

    private static void check(String method, String path, String opId, String template, ApiNamer.Category cat) {
        ApiNamer.Naming n = ApiNamer.name(method, path);
        assertEquals(opId, n.operationId, "operationId for " + method + " " + path);
        assertEquals(template, n.template, "template for " + method + " " + path);
        assertEquals(cat, n.category, "category for " + method + " " + path);
    }

    private static void testApiCatalogCodesHintsAndSuffixMatching() {
        ApiCatalog cat = new ApiCatalog();
        assertTrue(cat.addHint("POST", "/orders/{id}/cancel", "JS main.js"), "hint added");
        assertTrue(cat.addHint("", "/api/v2/coupons", "JS main.js"), "method-less hint added");
        assertTrue(!cat.addHint("", "/orders/{x}/cancel", "JS other.js"), "verb-less duplicate of known hint ignored");
        ApiCatalog.Entry a = cat.observe("GET", "shop.test", "/api/v2/orders/5", "", "", "", false, 200,
            "/ > orders > row 'Xem'", "https://shop.test/api/v2/orders/5", "https://shop.test/orders", List.of());
        ApiCatalog.Entry b = cat.observe("GET", "shop.test", "/api/v2/orders/77", "", "", "", false, 200,
            "/ > orders > row 'Xem'", "https://shop.test/api/v2/orders/77", "https://shop.test/orders", List.of());
        assertTrue(a == b, "same template => same inventory entry");
        assertEquals("A0001", a.code, "first code");
        assertEquals(2, a.getCount(), "observed twice");
        ApiCatalog.Entry c = cat.observe("POST", "shop.test", "/api/v2/orders/5/cancel", "", "application/json", "",
            true, 0, "/ > orders > button 'Hủy'", "https://shop.test/api/v2/orders/5/cancel", "", List.of("reason"));
        assertEquals("A0002", c.code, "second code");
        assertEquals(1, c.getHeldCount(), "held observation counted");
        assertEquals(1, cat.unobservedHints().size(), "suffix-matched hint (/orders/{}/cancel) now observed; coupons remains");
        assertEquals("/api/v2/coupons", cat.unobservedHints().get(0).template, "coupons is the gap");
        ApiCatalog.Entry d = cat.observe("GET", "other.test", "/api/v2/orders/5", "", "", "", false, 200, "", "", "", List.of());
        assertEquals("getOrder_2", d.operationId, "operationId uniquified across hosts");
        assertTrue(cat.findByCode("a0002") == c, "findByCode is case-insensitive");
        passed++;
    }

    private static CapturedApiEntry cap(String method, String path, int status, long at, String holdMode) {
        String raw = method + " " + path + " HTTP/1.1\r\nHost: shop.test\r\nCookie: sid=OLD\r\nContent-Type: application/json\r\n\r\n";
        Set<String> params = new LinkedHashSet<>();
        if (!"GET".equals(method)) {
            params.add("name");
        }
        return new CapturedApiEntry("-", method, "https://shop.test" + path, path, "shop.test", 443, true,
            "/ > orders > button 'Lưu'", raw.getBytes(StandardCharsets.ISO_8859_1), new byte[0], status, 0, params, at,
            null, HttpMode.HTTP_1, "", "application/json", holdMode);
    }

    private static void testHeldCallCascadeAndNotes() {
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > orders > button 'Lưu'", "button", "Lưu", "https://shop.test/orders");
        long t0 = System.currentTimeMillis();
        ApiCall held = store.recordCall(g, cap("POST", "/api/orders", 0, t0, "HOLD_AT_PROXY"),
            "POST /api/orders", "", "", "", false, false, "");
        ApiCall refetch = store.recordCall(g, cap("GET", "/api/orders?page=1", 200, t0 + 400, ""),
            "GET /api/orders", "", "", "", false, false, "JSON");
        assertTrue(held.isHeld(), "held flag");
        assertTrue(held.isStateChanging(), "POST is state-changing");
        assertEquals("createOrder", held.getOperationId(), "held call named");
        assertTrue(held.getNotes().stream().anyMatch(n -> n.type == AuditNote.Type.HELD_ACTION), "HELD_ACTION note");
        assertTrue(held.getNotes().stream().noneMatch(n -> n.type == AuditNote.Type.STATUS_DIFF), "no fake status diff");
        assertEquals(held.callUid, refetch.getCausedByCallUid(), "refetch caused by held action");
        assertTrue(refetch.getCausedByLabel().startsWith(held.getApiCode()), "cascade label carries API code");
        assertTrue(refetch.getNotes().stream().anyMatch(n -> n.type == AuditNote.Type.CASCADE), "CASCADE note");
        assertEquals(2, refetch.getOrderInGroup(), "chronological order in group");
        // A later real POST to the same endpoint must not produce STATUS_DIFF against the held 0 status
        ApiCall real = store.recordCall(g, cap("POST", "/api/orders", 201, t0 + 900, ""),
            "POST /api/orders", "", "", "", false, false, "");
        assertTrue(real.getNotes().stream().noneMatch(n -> n.type == AuditNote.Type.STATUS_DIFF),
            "real POST after held POST has no STATUS_DIFF");
        assertEquals(held.getApiCode(), real.getApiCode(), "held and real share inventory code");
        passed++;
    }

    private static void testSmartVirtualEcho() {
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("name", "Áo");
        echo.put("password", "secret");
        String json = new String(HttpEncodingGuard.buildVirtual200OkResponseBytes("hold", "/api/orders", echo, "7788"),
            StandardCharsets.UTF_8);
        Map<String, Object> parsed = MiniJson.parseObject(json);
        assertEquals("Áo", parsed.get("name"), "echoed field at top level");
        assertEquals("7788", String.valueOf(parsed.get("id")), "live id injected");
        assertTrue(parsed.get("data") instanceof Map, "data envelope present");
        assertTrue(!json.contains("secret"), "password-like fields never echoed");
        assertEquals(Boolean.TRUE, parsed.get("heldAtProxy"), "agent hold marker kept");
        passed++;
    }

    private static void testControlPlaneHoldRecordsAndReleasesInFlight() throws Exception {
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        CrawlState state = new CrawlState();
        state.setStatus(CrawlState.Status.RUNNING);
        state.setCurrentContextSnapshot("/ > orders > button 'Lưu'", "button", "Lưu", "https://shop.test/orders", null);

        PolicyLedger ledger = new PolicyLedger();
        ledger.addRule(new PolicyRule("r-hold", "Hold writes", 10, true, false,
            PolicyScope.METHOD_OR_ACTION, GuardrailMode.HOLD_AT_PROXY).withMethods("POST"));
        ControlPlaneHandler cph = new ControlPlaneHandler(cfg, state, 19998);
        cph.setGuardrailEngine(ledger, new ProxyInterceptQueue(), new ActionGateAuditLog(), "tok", () -> "click");
        SessionHeaderTracker tracker = new SessionHeaderTracker();
        cph.setSessionTracker(tracker);
        HtmlAgentInjector injector = new HtmlAgentInjector(cfg, state, cph, new StaticJsScanner(cfg, state, null),
            ExcelSpecMatcher.empty(), null, null);
        cph.setHeldCaptureSink(injector::recordHeldRequest);

        HttpService svc = HttpService.httpService("shop.test", 443, true);
        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("Host", "shop.test");
        hdrs.put("Content-Type", "application/json");
        hdrs.put("Cookie", "sid=LIVE1");
        hdrs.put("Referer", "https://shop.test/orders");
        InterceptedRequest post = MockMontoyaSupport.mockInterceptedRequest(901, svc, "POST", "/api/orders",
            hdrs, "{\"name\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        ProxyRequestReceivedAction act = cph.handleRequestReceived(post);
        assertEquals(MessageReceivedAction.DO_NOT_INTERCEPT, act.action(), "held request redirected locally");
        assertTrue(act.request().path().startsWith("/__myth_crawl/virtual_hold"), "virtual hold path");
        assertEquals("POST", act.request().method(), "small JSON body forwarded for smart echo");
        assertEquals(0, state.getInFlightCount(), "held request releases its in-flight slot immediately");
        assertEquals("sid=LIVE1", tracker.latest("shop.test", "Cookie"), "session header tracked");

        long deadline = System.currentTimeMillis() + 3000L;
        ApiCall held = null;
        while (held == null && System.currentTimeMillis() < deadline) {
            for (ActionGroup g : state.getActionGroups().snapshotGroups()) {
                for (ApiCall c : g.getCalls()) {
                    if (c.isHeld()) {
                        held = c;
                    }
                }
            }
            Thread.sleep(15L);
        }
        injector.shutdown();
        assertTrue(held != null, "held POST recorded as an API call");
        assertEquals("/ > orders > button 'Lưu'", held.groupPath, "held call attributed to UI action");
        assertEquals("HOLD_AT_PROXY", held.capture.holdMode, "hold mode recorded");
        assertTrue(new String(held.capture.requestBytes, StandardCharsets.ISO_8859_1).contains("{\"name\":\"x\"}"),
            "full original body kept for later push");
        assertTrue(held.capture.paramKeys.contains("json.name"), "body params extracted: " + held.capture.paramKeys);
        passed++;
    }

    private static void testPushChainsOrderingSessionRefreshAndVerdict() throws Exception {
        MockMontoyaSupport.MockEnv env = new MockMontoyaSupport.MockEnv();
        MontoyaApi api = MockMontoyaSupport.mockMontoyaApi(env);
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > orders > button 'Lưu'", "button", "Lưu", "https://shop.test/orders");
        ActionGroup other = store.openGroup("/ > home > page load", "page load", "", "https://shop.test/");
        long t0 = System.currentTimeMillis();
        store.recordCall(other, cap("GET", "/api/banners", 200, t0 - 5000, ""), "GET /api/banners", "", "", "", false, false, "");
        ApiCall refetch = store.recordCall(g, cap("GET", "/api/orders", 200, t0 + 300, ""), "GET /api/orders", "", "", "", false, false, "");
        // recorded out of order on purpose: the held POST happened first
        ApiCall held = store.recordCall(g, cap("POST", "/api/orders", 0, t0, "HOLD_AT_PROXY"), "POST /api/orders", "", "", "", false, false, "");

        SessionHeaderTracker tracker = new SessionHeaderTracker();
        tracker.observe("shop.test", "Cookie", "sid=FRESH");
        ExtenderPushManager pm = new ExtenderPushManager(api, cfg, null, null);
        pm.setSessionTracker(tracker);
        api.http().registerHttpHandler(pm);
        int added = pm.enqueueActionChains(store.snapshotGroups());
        assertEquals(1, added, "only the action root (+ its cascade) is enqueued; banners skipped");
        added += pm.enqueueCalls(Collections.singletonList(refetch));
        List<ExtenderPushEntry> entries = pm.snapshotEntries();
        assertEquals(held.callUid, entries.get(0).callUid, "action enqueued first");
        assertTrue(entries.get(0).held, "entry marks held");
        assertTrue(entries.get(0).buildBurpComment().contains(held.getApiCode()), "Logger++ comment carries API code");

        assertTrue(pm.startPushAsync(0), "push started");
        long deadline = System.currentTimeMillis() + 3000L;
        while (pm.isPushing() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L);
        }
        assertTrue(env.sentRequests.size() >= 1, "pushed via Extender");
        String sent = new String(env.sentRequests.get(0).rawBytes, StandardCharsets.ISO_8859_1);
        assertTrue(sent.contains("Cookie: sid=FRESH"), "stale captured Cookie refreshed with latest live value: " + sent);
        assertTrue(!sent.contains("sid=OLD"), "old cookie gone");
        ExtenderPushEntry first = pm.snapshotEntries().get(0);
        assertEquals("Cookie", first.getRefreshedHeaders(), "refreshed header reported");
        assertTrue(!first.verdict().isEmpty(), "verdict computed");

        // Verdict mapping
        ExtenderPushEntry v = new ExtenderPushEntry(99, refetch);
        v.setStatus(ExtenderPushEntry.Status.SENT);
        v.setPushedHttpStatus(401);
        assertTrue(v.verdict().startsWith("Mất phiên"), "401 => lost session verdict");
        v.setPushedHttpStatus(204);
        assertTrue(v.isVerdictOk(), "204 is OK");

        // Opt-out keeps exact bytes
        cfg.setRefreshAuthOnPush(false);
        pm.clearAll();
        env.sentRequests.clear();
        pm.enqueueCalls(Collections.singletonList(refetch));
        pm.startPushAsync(0);
        deadline = System.currentTimeMillis() + 3000L;
        while (pm.isPushing() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L);
        }
        assertTrue(new String(env.sentRequests.get(0).rawBytes, StandardCharsets.ISO_8859_1).contains("sid=OLD"),
            "refresh disabled => original cookie kept");
        passed++;
    }

    private static void testXlsxInventoryExportAndReimport(Path tmp) throws Exception {
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > orders > button 'Lưu'", "button", "Lưu", "https://shop.test/orders");
        long t0 = System.currentTimeMillis();
        store.recordCall(g, cap("POST", "/api/orders", 0, t0, "HOLD_AT_PROXY"), "POST /api/orders", "", "", "", false, false, "");
        store.recordCall(g, cap("GET", "/api/orders/15", 200, t0 + 100, ""), "GET /api/orders/{id}", "", "", "", false, false, "");
        store.recordCall(g, cap("DELETE", "/api/orders/15", 403, t0 + 200, ""), "DELETE /api/orders/{id}", "", "", "", false, false, "");
        store.getCatalog().addHint("PATCH", "/api/orders/{id}/status", "JS main.js");

        File out = tmp.resolve("inventory.xlsx").toFile();
        ApiInventoryExporter.export(out, store, null);
        assertTrue(out.length() > 500, "xlsx written");

        SimpleXlsxReader.WorkbookData wb = SimpleXlsxReader.readFile(out);
        assertEquals("API Inventory", wb.getSheetNames().get(0), "inventory is the first sheet");
        assertTrue(wb.getSheetNames().contains("API JS chưa gọi"), "gap sheet present");
        List<List<String>> rows = wb.getRows("API Inventory");
        SimpleXlsxReader.ColumnGuess guess = SimpleXlsxReader.guessColumns(rows);
        assertEquals(0, guess.headerRowIndex, "header row detected");
        assertEquals(0, guess.sttCol, "STT column");
        assertEquals(1, guess.methodCol, "Method column");
        assertEquals(2, guess.pathCol, "Endpoint column");
        assertEquals(4, rows.size(), "header + 3 unique APIs");
        assertTrue(rows.get(2).get(2).equals("/api/orders/{orderId}"), "semantic template exported: " + rows.get(2));

        ExcelSpecMatcher reimported = ExcelSpecMatcher.buildFromRows(out.getName(), rows, guess.headerRowIndex,
            guess.sttCol, guess.methodCol, guess.pathCol, true);
        assertEquals(3, reimported.getEntries().size(), "re-imported as checklist");
        assertTrue(reimported.findMatch("GET", "/api/orders/999", new CrawlConfig()) != null,
            "re-imported {orderId} template matches a new concrete id");

        List<List<String>> gaps = wb.getRows("API JS chưa gọi");
        assertTrue(gaps.size() == 2 && gaps.get(1).get(1).contains("/api/orders/{"), "gap row exported");
        List<List<String>> actions = wb.getRows("Action (ghi-xóa)");
        assertTrue(actions.size() >= 3, "action sheet lists POST + DELETE");
        assertTrue(actions.get(1).get(6).contains("GET"), "cascade GET listed under held POST: " + actions.get(1));
        passed++;
    }

    private static void testStaticJsCallSiteDiscovery() throws Exception {
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        CrawlState st = new CrawlState();
        StaticJsScanner sc = new StaticJsScanner(cfg, st, null);
        String js = "const c=axios.create({baseURL:\"/api/v2\"});c.get(\"orders\");c.post(`orders/${o.id}/cancel`,d);"
            + "this.http.put<Order>('/api/v2/orders/'+id,b);fetch('/api/v2/reports/export',{headers:{a:1},method:'POST'});"
            + "h.get(\"Content-Type\");m.get('key');x.open(\"DELETE\",\"/api/v2/users/1\");"
            + "request({url:'/api/v2/coupons/apply',method:'post'});r({method:\"PATCH\",url:\"/api/v2/profile\"});"
            + "fetch(\"https://cdn.other.com/x/y\");";
        sc.submitJsScan("https://shop.test/static/main.js", js);
        long deadline = System.currentTimeMillis() + 3000L;
        while (st.getActionGroups().getCatalog().hintCount() < 7 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        sc.shutdown();
        List<String> keys = new ArrayList<>();
        for (ApiCatalog.Hint h : st.getActionGroups().getCatalog().snapshotHints()) {
            keys.add(h.method + " " + ApiCatalog.structuralKey(h.template));
        }
        assertTrue(keys.contains("GET /api/v2/orders"), "minified axios relative + baseURL: " + keys);
        assertTrue(keys.contains("POST /api/v2/orders/{}/cancel"), "template literal relative POST: " + keys);
        assertTrue(keys.contains("PUT /api/v2/orders/{}"), "string concat id: " + keys);
        assertTrue(keys.contains("POST /api/v2/reports/export"), "fetch with nested init object: " + keys);
        assertTrue(keys.contains("DELETE /api/v2/users/{}"), "xhr.open DELETE: " + keys);
        assertTrue(keys.contains("POST /api/v2/coupons/apply"), "config object url->method: " + keys);
        assertTrue(keys.contains("PATCH /api/v2/profile"), "config object method->url: " + keys);
        assertTrue(keys.stream().noneMatch(k -> k.contains("key") || k.toLowerCase().contains("content-type")),
            "map/header getters are not endpoints: " + keys);
        assertTrue(keys.stream().noneMatch(k -> k.contains("/x/y")), "out-of-scope host ignored: " + keys);
        passed++;
    }

    // ------------------------------------------------------------------

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " | expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    private static void assertEquals(int expected, int actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + " | expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteRecursive(k);
            }
        }
        f.delete();
    }
}
