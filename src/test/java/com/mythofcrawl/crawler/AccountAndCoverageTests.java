package com.mythofcrawl.crawler;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.HttpMode;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.MimeType;
import burp.api.montoya.proxy.MessageReceivedAction;
import burp.api.montoya.proxy.http.InterceptedRequest;
import burp.api.montoya.proxy.http.InterceptedResponse;
import burp.api.montoya.proxy.http.ProxyRequestReceivedAction;
import com.mythofcrawl.crawler.core.auth.RoleProfile;
import com.mythofcrawl.crawler.core.auth.RoleStore;
import com.mythofcrawl.crawler.core.auth.SessionHeaderTracker;
import com.mythofcrawl.crawler.core.guardrail.ActionGateAuditLog;
import com.mythofcrawl.crawler.core.guardrail.GuardrailMode;
import com.mythofcrawl.crawler.core.guardrail.MockResponseStore;
import com.mythofcrawl.crawler.core.guardrail.OneShotAllowList;
import com.mythofcrawl.crawler.core.guardrail.PolicyLedger;
import com.mythofcrawl.crawler.core.guardrail.PolicyRule;
import com.mythofcrawl.crawler.core.guardrail.PolicyScope;
import com.mythofcrawl.crawler.core.guardrail.ProxyInterceptQueue;
import com.mythofcrawl.crawler.core.naming.ApiCatalog;
import com.mythofcrawl.crawler.excel.ApiInventoryExporter;
import com.mythofcrawl.crawler.excel.SimpleXlsxReader;
import com.mythofcrawl.crawler.model.ActionGroup;
import com.mythofcrawl.crawler.model.ActionGroupStore;
import com.mythofcrawl.crawler.model.ApiCall;
import com.mythofcrawl.crawler.model.CapturedApiEntry;
import com.mythofcrawl.crawler.model.CrawlConfig;
import com.mythofcrawl.crawler.model.CrawlState;
import com.mythofcrawl.crawler.model.CrossRoleResult;
import com.mythofcrawl.crawler.proxy.ControlPlaneHandler;
import com.mythofcrawl.crawler.proxy.ExtenderPushManager;
import com.mythofcrawl.crawler.proxy.HtmlAgentInjector;
import com.mythofcrawl.crawler.proxy.LocalControlServer;
import com.mythofcrawl.crawler.proxy.StaticJsScanner;

import java.io.File;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * V_1.3 tests: function-only scope with "Đường dẫn cấm vào", crawl accounts (identity headers, tagging,
 * per-account dedup and sessions), API splitting by function parameter, random-ID learning and manual merge,
 * one-shot unlock, fake-answer templates, per-account Excel (filters, compare, counts), cross-account test,
 * and HTML/JS file capture for Logger++.
 */
public final class AccountAndCoverageTests {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        MockMontoyaSupport.installFactory();
        Path tmp = Files.createTempDirectory("mythofcrawl_account_tests_");
        try {
            testFunctionScopeWithExcludedPaths();
            testAgentScopeRulesAndStaleQueueSkip();
            testReadableReproStepsAndCleanReset();
            testPageTemplateSamplingAndSafeProbe();
            testCrawlAccountInjectionTaggingAndOneShot();
            testPerAccountDedupAndSessions();
            testSplitByFunctionParameter();
            testRandomIdLearningAndManualMerge();
            testFakeAnswerTemplates();
            testPerAccountExcel(tmp);
            testCrossAccountReplay();
            testStaticFileCaptureForPush();
            System.out.println("ALL ACCOUNT & COVERAGE TESTS PASSED (" + passed + " test groups verified).");
        } finally {
            deleteRecursive(tmp.toFile());
        }
    }

    // ------------------------------------------------------------------

    private static void testFunctionScopeWithExcludedPaths() {
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("domainabc.com/pathA");
        assertTrue(cfg.isUrlAllowedForCrawl("https://domainabc.com/pathA"), "pathA allowed");
        assertTrue(cfg.isUrlAllowedForCrawl("https://domainabc.com/pathA/orders/1"), "pathA child allowed");
        assertTrue(!cfg.isUrlAllowedForCrawl("https://domainabc.com/pathB"), "pathB blocked");
        assertTrue(!cfg.isUrlAllowedForCrawl("https://domainabc.com/pathAB"), "pathAB blocked (segment boundary)");
        assertTrue(!cfg.isUrlAllowedForCrawl("https://domainabc.com/"), "root blocked");
        cfg.setExcludedPathsCsv("domainabc.com/pathA/admin, /pathA/logout*");
        assertEquals(2, cfg.getExcludedPaths().size(), "two exclusions parsed");
        assertTrue(!cfg.isUrlAllowedForCrawl("https://domainabc.com/pathA/admin/users"), "excluded subtree blocked");
        assertTrue(!cfg.isUrlAllowedForCrawl("https://domainabc.com/pathA/logout-all"), "wildcard exclusion");
        assertTrue(!cfg.isUrlAllowedForCrawl("https://domainabc.com/#/pathA/admin"), "SPA hash route exclusion");
        assertTrue(cfg.isUrlAllowedForCrawl("https://domainabc.com/pathA/administrators"), "boundary: /admin != /administrators");
        CrawlConfig hostOnly = new CrawlConfig();
        hostOnly.setAllowedHostsCsv("domainabc.com");
        hostOnly.setExcludedPathsCsv("/billing");
        assertTrue(hostOnly.hasPathScopeRestriction(), "exclusions turn on path scope checks");
        assertTrue(!hostOnly.isUrlAllowedForCrawl("https://domainabc.com/billing/x"), "host-only + exclusion");
        assertTrue(hostOnly.isUrlAllowedForCrawl("https://domainabc.com/orders"), "other paths still allowed");
        passed++;
    }

    /**
     * Regression: the agent JS reads scopeRules[].hostPattern; Java used to send only "host", so every page was
     * treated as out of scope ("Chặn crawl"). Also: pages left in the queue from a previous Host must be skipped.
     */
    private static void testAgentScopeRulesAndStaleQueueSkip() throws Exception {
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("portal.caodangsaigon.edu.vn");
        cfg.setSeedUrl("https://portal.caodangsaigon.edu.vn/");
        Map<String, Object> rule = cfg.getEffectiveScopeRulesForAgent().get(0);
        assertEquals("portal.caodangsaigon.edu.vn", rule.get("hostPattern"), "agent rule carries hostPattern");

        CrawlState st = new CrawlState();
        CrawlConfig oldScope = new CrawlConfig();
        oldScope.setAllowedHostsCsv("caodangsaigon.edu.vn");
        st.enqueueUrl("https://caodangsaigon.edu.vn/chuyen-muc/gioi-thieu/", oldScope);
        st.enqueueUrl("https://portal.caodangsaigon.edu.vn/ThongBao/Chung", cfg);
        st.setStatus(CrawlState.Status.RUNNING);
        LocalControlServer srv = new LocalControlServer(cfg, st, () -> { }, m -> { }, true);
        srv.start();
        try (Socket s = new Socket("127.0.0.1", srv.getPort())) {
            String req = "GET /__myth_crawl/next_page?url=" + java.net.URLEncoder.encode("https://portal.caodangsaigon.edu.vn/", StandardCharsets.UTF_8)
                + " HTTP/1.1\r\nHost: x\r\nX-Myth-Token: " + srv.getSessionToken() + "\r\nConnection: close\r\n\r\n";
            s.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
            String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(resp.contains("\"nextUrl\":\"https://portal.caodangsaigon.edu.vn/ThongBao/Chung\""),
                "stale out-of-scope page skipped, in-scope page returned: " + resp);
        } finally {
            srv.stop();
        }
        passed++;
    }

    /** Steps must be followable by reading the screen (not the whole crawl history); reset must not leak hints. */
    private static void testReadableReproStepsAndCleanReset() throws Exception {
        ActionGroupStore store = new ActionGroupStore();
        String home = "https://shop.test/";
        String path = "/ > section \u201dchân trang\u201d > button \"Subscribe\"";
        ActionGroup g = store.openGroup(path, "button", "Subscribe", home);
        java.util.List<com.mythofcrawl.crawler.model.ActionStep> trail = new ArrayList<>();
        trail.add(new com.mythofcrawl.crawler.model.ActionStep(0, home, "", List.of(), "", "", "", "button", "Banner",
            "", "/ > button \"Banner\"", List.of()));
        Map<String, String> field = new LinkedHashMap<>();
        field.put("label", "Email");
        field.put("value", "a@b.c");
        trail.add(new com.mythofcrawl.crawler.model.ActionStep(1, home, "", List.of(), "", "", "", "button", "Subscribe",
            "", path, List.of(field)));
        g.setActionTrail(trail);
        ApiCall c = store.recordCall(g, cap("POST", "/catalog/subscribe", 200, "", "{}"), "POST /catalog/subscribe",
            "", "", "", false, false, "");
        String steps = com.mythofcrawl.crawler.model.UiSteps.reproduce(c);
        assertEquals("1. Mở trang https://shop.test/\n2. Nhập \"Email\" = a@b.c\n"
            + "3. Bấm nút \"Subscribe\" (ở khu vực \"chân trang\")\n4. Kết quả: trình duyệt gọi POST /catalog/subscribe",
            steps, "minimal readable steps (unrelated 'Banner' click dropped)");
        assertEquals("Trang /catalog › khu vực \"Fruit Overlays\" › nút \"Check stock\"",
            com.mythofcrawl.crawler.model.UiSteps.humanLocation(
                "/ > catalog > section \u201dFruit Overlays\u201d > button \"Check stock\""), "readable location");

        // JS scanner: fetch('/logger', POST) is an API, {to:"to"} is not a route => nothing queued as a page
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        cfg.setDeepCrawlMode(true);
        CrawlState st = new CrawlState();
        StaticJsScanner sc = new StaticJsScanner(cfg, st, null);
        sc.submitJsScan("https://shop.test/js/a.js",
            "fetch('/logger',{method:'POST',body:x});var o={to:\"to\",href:\"href\"};var r={path:'/orders/list'};");
        long deadline = System.currentTimeMillis() + 3000L;
        while (st.getActionGroups().getCatalog().hintCount() < 1 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        Thread.sleep(150L);
        sc.shutdown();
        java.util.List<String> queued = new ArrayList<>();
        String u;
        while ((u = st.pollNextUnvisitedUrl()) != null) {
            queued.add(u);
        }
        assertTrue(queued.stream().noneMatch(q -> q.endsWith("/logger") || q.endsWith("/to") || q.endsWith("/href")),
            "API and bare words never queued as pages: " + queued);
        assertTrue(queued.contains("https://shop.test/orders/list"), "real router path still queued: " + queued);

        // Reset: previous target's JS hints must not leak into the next report
        assertTrue(st.getActionGroups().getCatalog().hintCount() > 0, "hints exist before reset");
        st.getActionGroups().clear();
        assertEquals(0, st.getActionGroups().getCatalog().hintCount(), "reset clears hints");
        passed++;
    }

    private static void testPageTemplateSamplingAndSafeProbe() {
        String k1 = com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://shop.test/catalog/product?productId=1");
        String k2 = com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://shop.test/catalog/product?productId=99");
        assertEquals(k1, k2, "same product template");
        assertEquals(com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://s.vn/tin-tuc/top-10-truong-cao-dang-tot-nhat-hcm.html"),
            com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://s.vn/tin-tuc/khai-giang-khoa-moi-thang-9.html"),
            "news slugs share a template");
        assertTrue(!com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://s.vn/gioi-thieu").equals(
            com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://s.vn/tuyen-sinh")), "real sections stay distinct");
        assertTrue(!com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://s.vn/index.php?mod=users&id=1").equals(
            com.mythofcrawl.crawler.core.crawl.PageTemplate.key("https://s.vn/index.php?mod=reports&id=1")),
            "function-selecting params keep their value");

        CrawlState st = new CrawlState();
        int admitted = 0;
        for (int i = 1; i <= 6; i++) {
            if (st.admitPageTemplate("https://shop.test/catalog/product?productId=" + i, 3, List.of())) {
                admitted++;
            }
        }
        assertEquals(3, admitted, "3 samples per template");
        assertTrue(st.admitPageTemplate("https://shop.test/catalog/product?productId=2", 3, List.of()), "already counted stays allowed");
        assertTrue(st.admitPageTemplate("https://shop.test/catalog/product?productId=7", 0, List.of()), "0 = no limit");

        for (String bad : new String[]{"/Staff/XoaTin", "/Staff/LuuNhomTin", "/Home/HuyDangKyCTXH", "/Home/DangKyCTXH",
            "/Staff/DiemDanhCTXH", "/Home/DeleteBehaviorDetail", "/Home/ChangPasswordStudent", "/api/logout",
            "/Staff/SaveNhanVien", "/api/users/{id}", "/Home/UploadFiles", "/api/orders/cancelOrder"}) {
            assertTrue(!com.mythofcrawl.crawler.core.guardrail.SafeProbePolicy.isSafeToProbe(bad), "refused: " + bad);
        }
        for (String ok : new String[]{"/Home/ShowMark", "/Staff/GetCourse", "/Public/GetBuilding", "/api/stats",
            "/Professor/ShowSChedules", "/API/Student/StudyPgrograms"}) {
            assertTrue(com.mythofcrawl.crawler.core.guardrail.SafeProbePolicy.isSafeToProbe(ok),
                "allowed read: " + ok + " reason=" + com.mythofcrawl.crawler.core.guardrail.SafeProbePolicy.reasonUnsafe(ok));
        }
        ApiCatalog cat = new ApiCatalog();
        cat.addHint("GET", "/api/stats", "js");
        cat.addHint("POST", "/api/save", "js");
        assertEquals(1, cat.takeProbeCandidates(10).size(), "only GET/unknown hints are probe candidates");
        assertEquals(0, cat.takeProbeCandidates(10).size(), "each hint probed once");
        passed++;
    }

    private static RoleProfile accountA() {
        return new RoleProfile("acc-a", "account-a", true, "A")
            .withHeader("x-crawl-roles", "A").withHeader("x-crawl-account", "account-a").withCookie("tenant", "ta");
    }

    private static RoleProfile accountB() {
        return new RoleProfile("acc-b", "account-b", true, "B")
            .withHeader("x-crawl-roles", "B").withHeader("x-crawl-account", "account-b");
    }

    private static void testCrawlAccountInjectionTaggingAndOneShot() throws Exception {
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        CrawlState state = new CrawlState();
        state.setStatus(CrawlState.Status.RUNNING);
        state.setCurrentContextSnapshot("/ > orders > button 'Lưu'", "button", "Lưu", "https://shop.test/orders", null);
        RoleStore roles = new RoleStore();
        roles.upsertRole(accountA());
        roles.upsertRole(accountB());
        PolicyLedger ledger = new PolicyLedger();
        ledger.addRule(new PolicyRule("r", "Hold writes", 10, true, false,
            PolicyScope.METHOD_OR_ACTION, GuardrailMode.HOLD_AT_PROXY).withMethods("POST"));
        ControlPlaneHandler cph = new ControlPlaneHandler(cfg, state, 19997);
        cph.setGuardrailEngine(ledger, new ProxyInterceptQueue(), new ActionGateAuditLog(), "tok", () -> "click");
        cph.setRoleStore(roles);
        HtmlAgentInjector inj = new HtmlAgentInjector(cfg, state, cph, new StaticJsScanner(cfg, state, null), null, null, null);
        inj.setIdentitySupplier(() -> roles.getActiveRole() != null ? roles.getActiveRole().identityLabel() : "");
        cph.setHeldCaptureSink(inj::recordHeldRequest);
        HttpService svc = HttpService.httpService("shop.test", 443, true);

        // No active account: request untouched
        ProxyRequestReceivedAction plain = cph.handleRequestReceived(MockMontoyaSupport.mockInterceptedRequest(
            1, svc, "GET", "/api/orders", hdrs("Cookie", "sid=1"), new byte[0]));
        assertTrue(!plain.request().hasHeader("x-crawl-roles"), "no account => no identity header");

        roles.setActiveRole("acc-a");
        assertEquals("A / account-a", roles.getActiveRole().identityLabel(), "identity label");
        ProxyRequestReceivedAction getA = cph.handleRequestReceived(MockMontoyaSupport.mockInterceptedRequest(
            2, svc, "GET", "/api/orders", hdrs("Cookie", "sid=1"), new byte[0]));
        assertEquals("A", getA.request().headerValue("x-crawl-roles"), "role header injected");
        assertEquals("account-a", getA.request().headerValue("x-crawl-account"), "account header injected");
        assertEquals("sid=1; tenant=ta", getA.request().headerValue("Cookie"), "cookie merged, browser cookie kept");

        // Held POST carries identity headers + identity tag
        ProxyRequestReceivedAction held = cph.handleRequestReceived(MockMontoyaSupport.mockInterceptedRequest(
            3, svc, "POST", "/api/orders", hdrs("Content-Type", "application/json"), "{\"a\":1}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(held.request().path().startsWith("/__myth_crawl/virtual_hold"), "POST held");
        ApiCall heldCall = waitHeld(state);
        inj.shutdown();
        assertEquals("A / account-a", heldCall.capture.getIdentityLabel(), "held call tagged with account");
        assertTrue(new String(heldCall.capture.requestBytes, StandardCharsets.ISO_8859_1).contains("x-crawl-account: account-a"),
            "held request stored WITH identity header (push keeps the account)");

        // "Cho gửi thật 1 lần": next POST goes through, the one after is held again
        state.getOneShotAllow().allowOnce("POST", "/api/orders");
        ProxyRequestReceivedAction once = cph.handleRequestReceived(MockMontoyaSupport.mockInterceptedRequest(
            4, svc, "POST", "/api/orders", hdrs("Content-Type", "application/json"), "{}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(!once.request().path().startsWith("/__myth_crawl/"), "one-shot ticket lets the POST reach the server");
        ProxyRequestReceivedAction again = cph.handleRequestReceived(MockMontoyaSupport.mockInterceptedRequest(
            5, svc, "POST", "/api/orders", hdrs("Content-Type", "application/json"), "{}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(again.request().path().startsWith("/__myth_crawl/virtual_hold"), "ticket used: held again");
        OneShotAllowList ol = new OneShotAllowList();
        ol.allowOnce("DELETE", "/api/orders/5");
        assertTrue(ol.consume("DELETE", "/api/orders/77"), "ticket matches the endpoint template, any id");
        assertTrue(!ol.consume("DELETE", "/api/orders/77"), "single use");
        passed++;
    }

    private static ApiCall waitHeld(CrawlState state) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            for (ActionGroup g : state.getActionGroups().snapshotGroups()) {
                for (ApiCall c : g.getCalls()) {
                    if (c.isHeld()) {
                        return c;
                    }
                }
            }
            Thread.sleep(15L);
        }
        throw new AssertionError("held call not recorded");
    }

    private static CapturedApiEntry cap(String method, String path, int status, String identity, String body) {
        String raw = method + " " + path + " HTTP/1.1\r\nHost: shop.test\r\nContent-Type: application/json\r\n\r\n"
            + (body != null ? body : "");
        CapturedApiEntry c = new CapturedApiEntry("-", method, "https://shop.test" + path, path, "shop.test", 443, true,
            "", raw.getBytes(StandardCharsets.UTF_8), ("HTTP/1.1 " + status + " OK\r\nContent-Type: application/json\r\n\r\n{\"id\":9}")
            .getBytes(StandardCharsets.UTF_8), status, 8, new LinkedHashSet<>(), System.currentTimeMillis(), null,
            HttpMode.HTTP_1, "", "application/json", "");
        c.setIdentityLabel(identity);
        return c;
    }

    private static void testPerAccountDedupAndSessions() {
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > admin > page load", "page load", "", "https://shop.test/admin");
        ApiCall a = store.recordCall(g, cap("GET", "/api/users", 200, "A / account-a", null), "GET /api/users", "", "", "", false, false, "");
        ApiCall b = store.recordCall(g, cap("GET", "/api/users", 403, "B / account-b", null), "GET /api/users", "", "", "", false, false, "");
        ApiCall a2 = store.recordCall(g, cap("GET", "/api/users", 200, "A / account-a", null), "GET /api/users", "", "", "", false, false, "");
        assertTrue(a != b, "same API, different account => separate calls");
        assertTrue(a == a2, "same account => dedup (hits)");
        assertEquals(a.getApiCode(), b.getApiCode(), "same inventory code across accounts");

        SessionHeaderTracker t = new SessionHeaderTracker();
        t.observe("shop.test", "A / account-a", "Cookie", "sid=A2");
        t.observe("shop.test", "B / account-b", "Cookie", "sid=B2");
        Map<String, String> cur = new LinkedHashMap<>();
        cur.put("Cookie", "sid=A1");
        assertEquals("sid=A2", t.computeRefresh("shop.test", "A / account-a", cur).get("Cookie"), "A refreshed with A's session");
        assertEquals("sid=B2", t.computeRefresh("shop.test", "B / account-b", cur).get("Cookie"), "B uses B's session");
        assertTrue(t.computeRefresh("shop.test", "", cur).isEmpty(), "untagged never borrows an account session");
        passed++;
    }

    private static void testSplitByFunctionParameter() {
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > legacy > page load", "page load", "", "https://shop.test/legacy");
        ApiCall save = store.recordCall(g, cap("POST", "/index.php?action=save", 200, "", "{}"), "POST /index.php", "", "", "", false, false, "");
        ApiCall del = store.recordCall(g, cap("POST", "/index.php?action=delete", 200, "", "{}"), "POST /index.php", "", "", "", false, false, "");
        assertTrue(!save.getApiCode().equals(del.getApiCode()), "?action=save vs ?action=delete are different APIs");
        assertEquals("save", save.getOperationId(), "named after the function");
        ApiCall rpc1 = store.recordCall(g, cap("POST", "/rpc", 200, "", "{\"jsonrpc\":\"2.0\",\"method\":\"user.get\",\"params\":{}}"),
            "POST /rpc", "", "", "", false, false, "");
        ApiCall rpc2 = store.recordCall(g, cap("POST", "/rpc", 200, "", "{\"jsonrpc\":\"2.0\",\"method\":\"user.delete\",\"params\":{}}"),
            "POST /rpc", "", "", "", false, false, "");
        assertTrue(!rpc1.getApiCode().equals(rpc2.getApiCode()), "JSON-RPC methods split");
        assertEquals("userDelete", rpc2.getOperationId(), "JSON-RPC method becomes operationId");
        store.getCatalog().setSplitParams(List.of("type"));
        ApiCall daily = store.recordCall(g, cap("GET", "/api/report?type=daily&page=1", 200, "", null), "GET /api/report", "", "", "", false, false, "");
        ApiCall monthly = store.recordCall(g, cap("GET", "/api/report?type=monthly&page=2", 200, "", null), "GET /api/report", "", "", "", false, false, "");
        ApiCall daily2 = store.recordCall(g, cap("GET", "/api/report?type=daily&page=9", 200, "", null), "GET /api/report", "", "", "", false, false, "");
        assertTrue(!daily.getApiCode().equals(monthly.getApiCode()), "declared split param creates separate APIs");
        assertEquals(daily.getApiCode(), daily2.getApiCode(), "other params (page) do not split");
        assertTrue(daily.getApiNameVi().contains("[type=daily]"), "split value shown in name");
        passed++;
    }

    private static void testRandomIdLearningAndManualMerge() {
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > share > page load", "page load", "", "https://shop.test/share");
        ApiCall s1 = store.recordCall(g, cap("GET", "/api/share/kdjfhsqz/items", 200, "", null), "k1", "", "", "", false, false, "");
        ApiCall s2 = store.recordCall(g, cap("GET", "/api/share/x9ab2k/items", 200, "", null), "k2", "", "", "", false, false, "");
        assertTrue(!s1.getApiCode().equals(s2.getApiCode()), "only 2 samples: not merged yet");
        ApiCall s3 = store.recordCall(g, cap("GET", "/api/share/pq7rtzz/items", 200, "", null), "k3", "", "", "", false, false, "");
        assertEquals(s1.getApiCode(), s3.getApiCode(), "3rd random value: learned and merged into the FIRST code");
        assertEquals(s1.getApiCode(), s2.getApiCode(), "earlier call re-labelled to the merged code");
        assertEquals("/api/share/{shareId}/items", s1.getSemanticTemplate(), "merged template");
        ApiCall s4 = store.recordCall(g, cap("GET", "/api/share/zzqwrt9/items", 200, "", null), "k4", "", "", "", false, false, "");
        assertEquals(s1.getApiCode(), s4.getApiCode(), "later values go straight to the merged API");

        // Function-name words are never auto-merged
        for (String w : new String[]{"profile", "security", "billing", "privacy", "notifications"}) {
            store.recordCall(g, cap("GET", "/api/settings/" + w, 200, "", null), "s-" + w, "", "", "", false, false, "");
        }
        long settingsCodes = store.getCatalog().snapshotEntries().stream().filter(e -> e.template.startsWith("/api/settings/")).count();
        assertEquals(5, (int) settingsCodes, "word-like function names stay separate");

        // Manual merge: slugs with vowels are not auto-merged, the tester merges them
        ApiCall c1 = store.recordCall(g, cap("GET", "/api/catalog/ao-thun-nam", 200, "", null), "c1", "", "", "", false, false, "");
        ApiCall c2 = store.recordCall(g, cap("GET", "/api/catalog/quan-jean", 200, "", null), "c2", "", "", "", false, false, "");
        assertTrue(!c1.getApiCode().equals(c2.getApiCode()), "slugs not auto-merged");
        int merged = store.getCatalog().mergeSegment("*", "shop.test", "/api/catalog/ao-thun-nam", 2);
        store.refreshInventoryLabels();
        assertEquals(1, merged, "manual merge merged 1 entry");
        assertEquals(c1.getApiCode(), c2.getApiCode(), "manually merged");
        ApiCall c3 = store.recordCall(g, cap("GET", "/api/catalog/giay-the-thao", 200, "", null), "c3", "", "", "", false, false, "");
        assertEquals(c1.getApiCode(), c3.getApiCode(), "future slugs follow the manual rule");
        assertTrue(store.getCatalog().findByCode(c2.getApiCode()) != null, "merged code resolvable");
        passed++;
    }

    private static void testFakeAnswerTemplates() throws Exception {
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        CrawlState st = new CrawlState();
        LocalControlServer srv = new LocalControlServer(cfg, st, () -> { }, m -> { }, true);
        srv.start();
        try {
            // 1) auto: a real 2xx answer already seen for POST /api/orders/{id}/pay
            ActionGroup g = st.getActionGroups().openGroup("/ > pay", "button", "Pay", "https://shop.test/pay");
            CapturedApiEntry real = new CapturedApiEntry("-", "POST", "https://shop.test/api/orders/5/pay", "/api/orders/5/pay",
                "shop.test", 443, true, "", "POST /api/orders/5/pay HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8),
                "HTTP/1.1 201 Created\r\nContent-Type: application/json\r\n\r\n{\"paymentUrl\":\"https://pay/x\"}".getBytes(StandardCharsets.UTF_8),
                201, 30, Set.of(), System.currentTimeMillis(), null, HttpMode.HTTP_1, "", "application/json", "");
            st.getActionGroups().recordCall(g, real, "POST /api/orders/{id}/pay", "", "", "", false, false, "");
            String resp = virtualHold(srv, "POST", "/api/orders/99/pay");
            assertTrue(resp.startsWith("HTTP/1.1 201"), "real status reused: " + resp);
            assertTrue(resp.contains("paymentUrl"), "real body reused so the app follows the success path");
            assertTrue(resp.contains("X-Myth-Proxy-Hold: 1"), "still marked as held");
            // 2) manual template wins
            st.getMockResponses().put(new MockResponseStore.Mock("POST", "/api/orders/{orderId}/pay", 200,
                "application/json", "{\"step\":\"otp\"}", "nhap tay"));
            String resp2 = virtualHold(srv, "POST", "/api/orders/7/pay");
            assertTrue(resp2.contains("\"step\":\"otp\""), "manual template preferred: " + resp2);
            // 3) persistence round trip
            MockResponseStore copy = new MockResponseStore();
            copy.loadFromJson(st.getMockResponses().toJson());
            assertTrue(copy.find("POST", "/api/orders/123/pay") != null, "templates persist");
            // 4) nothing known: generic echo
            String resp3 = virtualHold(srv, "PUT", "/api/profile");
            assertTrue(resp3.contains("heldAtProxy"), "fallback echo");
        } finally {
            srv.stop();
        }
        passed++;
    }

    private static String virtualHold(LocalControlServer srv, String method, String endpoint) throws Exception {
        try (Socket s = new Socket("127.0.0.1", srv.getPort())) {
            String req = "GET /__myth_crawl/virtual_hold?method=" + method + "&endpoint="
                + java.net.URLEncoder.encode(endpoint, StandardCharsets.UTF_8) + "&reason=x HTTP/1.1\r\nHost: x\r\nX-Myth-Token: "
                + srv.getSessionToken() + "\r\nConnection: close\r\n\r\n";
            s.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void testPerAccountExcel(Path tmp) throws Exception {
        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > admin > page load", "page load", "", "https://shop.test/admin");
        store.recordCall(g, cap("GET", "/api/users", 200, "A / account-a", null), "GET /api/users", "", "", "", false, false, "");
        store.recordCall(g, cap("GET", "/api/users", 403, "B / account-b", null), "GET /api/users", "", "", "", false, false, "");
        store.recordCall(g, cap("GET", "/api/orders", 200, "A / account-a", null), "GET /api/orders", "", "", "", false, false, "");
        store.recordCall(g, cap("GET", "/api/orders", 200, "B / account-b", null), "GET /api/orders", "", "", "", false, false, "");
        store.recordCall(g, cap("DELETE", "/api/users/5", 204, "A / account-a", null), "DELETE /api/users/{id}", "", "", "", false, false, "");
        assertEquals(List.of("A / account-a", "B / account-b"), ApiInventoryExporter.accountsIn(store), "accounts found");

        ApiInventoryExporter.Options all = new ApiInventoryExporter.Options();
        File f = tmp.resolve("all.xlsx").toFile();
        ApiInventoryExporter.export(f, store, null, all);
        SimpleXlsxReader.WorkbookData wb = SimpleXlsxReader.readFile(f);
        List<List<String>> inv = wb.getRows("Danh sách API");
        assertEquals(4, inv.size(), "header + 3 APIs");
        int colA = inv.get(0).indexOf("TK: A / account-a");
        int colB = inv.get(0).indexOf("TK: B / account-b");
        assertTrue(colA > 0 && colB > 0, "one column per account");
        assertEquals("403", inv.get(1).get(colB), "B got 403 on /api/users");
        assertTrue(wb.getSheetNames().contains("So sánh tài khoản"), "compare sheet");
        List<List<String>> cmp = wb.getRows("So sánh tài khoản");
        assertEquals(3, cmp.size(), "header + /api/users (B blocked) + DELETE (only A)");
        assertTrue(wb.getSheetNames().contains("Đếm số lượng"), "count sheet");

        ApiInventoryExporter.Options both = new ApiInventoryExporter.Options();
        both.accounts.addAll(List.of("A / account-a", "B / account-b"));
        both.filter = ApiInventoryExporter.FilterMode.IN_ALL;
        assertEquals(2, rowsOf(tmp, store, both, "both.xlsx"), "only /api/orders reachable by both (+header)");
        both.filter = ApiInventoryExporter.FilterMode.ONLY_FIRST;
        assertEquals(3, rowsOf(tmp, store, both, "onlyA.xlsx"), "A-only: /api/users (B=403) and DELETE (+header)");
        ApiInventoryExporter.Options onlyB = new ApiInventoryExporter.Options();
        onlyB.accounts.add("B / account-b");
        assertEquals(3, rowsOf(tmp, store, onlyB, "b.xlsx"), "selecting only B lists B's 2 APIs");
        ApiInventoryExporter.Options counts = new ApiInventoryExporter.Options();
        counts.countOnly = true;
        File cf = tmp.resolve("counts.xlsx").toFile();
        ApiInventoryExporter.export(cf, store, null, counts);
        assertEquals(List.of("Đếm số lượng", "Tổng quan"), SimpleXlsxReader.readFile(cf).getSheetNames(), "count-only export");
        passed++;
    }

    private static int rowsOf(Path tmp, ActionGroupStore store, ApiInventoryExporter.Options o, String name) throws Exception {
        File f = tmp.resolve(name).toFile();
        ApiInventoryExporter.export(f, store, null, o);
        return SimpleXlsxReader.readFile(f).getRows("Danh sách API").size();
    }

    private static void testCrossAccountReplay() throws Exception {
        assertEquals(CrossRoleResult.Verdict.BLOCKED_OK, CrossRoleResult.judge(200, 100, 403, 10), "403 = blocked");
        assertEquals(CrossRoleResult.Verdict.SAME_AS_SOURCE, CrossRoleResult.judge(200, 1000, 200, 960), "same size 2xx = suspect");
        assertEquals(CrossRoleResult.Verdict.ALLOWED_DIFFERENT, CrossRoleResult.judge(200, 1000, 200, 80), "different body");
        assertEquals(CrossRoleResult.Verdict.NOT_FOUND, CrossRoleResult.judge(200, 1000, 404, 0), "404");

        MockMontoyaSupport.MockEnv env = new MockMontoyaSupport.MockEnv();
        env.nextSendBody = "{\"id\":9}";
        MontoyaApi api = MockMontoyaSupport.mockMontoyaApi(env);
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        RoleStore roles = new RoleStore();
        roles.upsertRole(accountA());
        roles.upsertRole(accountB());
        SessionHeaderTracker tracker = new SessionHeaderTracker();
        tracker.observe("shop.test", "B / account-b", "Cookie", "sid=BBB");
        ExtenderPushManager pm = new ExtenderPushManager(api, cfg, null, null);
        pm.setRoleStore(roles);
        pm.setSessionTracker(tracker);
        api.http().registerHttpHandler(pm);

        ActionGroupStore store = new ActionGroupStore();
        ActionGroup g = store.openGroup("/ > admin", "page load", "", "");
        String raw = "GET /api/users HTTP/1.1\r\nHost: shop.test\r\nx-crawl-roles: A\r\nx-crawl-account: account-a\r\n"
            + "Cookie: sid=AAA; tenant=ta\r\nIf-None-Match: \"abc\"\r\n\r\n";
        CapturedApiEntry getA = new CapturedApiEntry("-", "GET", "https://shop.test/api/users", "/api/users", "shop.test", 443,
            true, "", raw.getBytes(StandardCharsets.ISO_8859_1), new byte[0], 200, 8, Set.of(), System.currentTimeMillis(),
            null, HttpMode.HTTP_1, "", "", "");
        getA.setIdentityLabel("A / account-a");
        ApiCall callGet = store.recordCall(g, getA, "GET /api/users", "", "", "", false, false, "");
        ApiCall callDel = store.recordCall(g, cap("DELETE", "/api/users/5", 204, "A / account-a", null), "DEL", "", "", "", false, false, "");

        List<CrossRoleResult> res = pm.runCrossRoleTest(List.of(callGet, callDel), roles.getRole("acc-b"), false, 0, null);
        assertEquals(2, res.size(), "two results");
        assertEquals(CrossRoleResult.Verdict.SAME_AS_SOURCE, res.get(0).verdict, "B got 200 with same size => suspect");
        assertEquals(CrossRoleResult.Verdict.SKIPPED, res.get(1).verdict, "DELETE skipped unless allowed");
        assertEquals(1, env.sentRequests.size(), "only the GET was sent");
        String sent = new String(env.sentRequests.get(0).rawBytes, StandardCharsets.ISO_8859_1);
        assertTrue(sent.contains("x-crawl-account: account-b") && !sent.contains("account-a"), "A identity replaced by B: " + sent);
        assertTrue(sent.contains("sid=BBB") && !sent.contains("sid=AAA"), "B's own session used: " + sent);
        assertTrue(!sent.contains("tenant=ta"), "A's identity cookie removed");
        assertTrue(!sent.contains("If-None-Match"), "cache header stripped (no 304)");
        assertTrue(env.capturedHandlerNotes.stream().anyMatch(n -> n.contains("[THỬ QUYỀN]")), "tagged for Logger++ filtering");
        passed++;
    }

    private static void testStaticFileCaptureForPush() throws Exception {
        MockMontoyaSupport.MockEnv env = new MockMontoyaSupport.MockEnv();
        MontoyaApi api = MockMontoyaSupport.mockMontoyaApi(env);
        CrawlConfig cfg = new CrawlConfig();
        cfg.setAllowedHostsCsv("shop.test");
        CrawlState state = new CrawlState();
        state.setStatus(CrawlState.Status.RUNNING);
        ControlPlaneHandler cph = new ControlPlaneHandler(cfg, state, 19996);
        HtmlAgentInjector inj = new HtmlAgentInjector(api, cfg, state, cph, new StaticJsScanner(cfg, state, null), null, null, null);
        HttpService svc = HttpService.httpService("shop.test", 443, true);
        int id = 50;
        for (String p : new String[]{"/static/js/main.3f2a.js", "/static/css/app.css", "/static/js/vendor.91ab.js",
            "/img/logo.png", "/static/js/main.3f2a.js"}) {
            InterceptedRequest req = MockMontoyaSupport.mockInterceptedRequest(id, svc, "GET", p,
                hdrs("Referer", "https://shop.test/orders"), new byte[0]);
            InterceptedResponse resp = MockMontoyaSupport.mockInterceptedResponse(id++, req, 200,
                hdrs("Content-Type", p.endsWith(".css") ? "text/css" : "application/javascript"),
                "/* code */".getBytes(StandardCharsets.UTF_8), MimeType.SCRIPT, MimeType.SCRIPT, env);
            inj.handleResponseReceived(resp);
        }
        long deadline = System.currentTimeMillis() + 3000L;
        List<ApiCall> files = new ArrayList<>();
        while (System.currentTimeMillis() < deadline) {
            files.clear();
            for (ActionGroup g : state.getActionGroups().snapshotGroups()) {
                for (ApiCall c : g.getCalls()) {
                    if (c.capture.isStaticFile()) {
                        files.add(c);
                    }
                }
            }
            if (files.size() >= 2) {
                break;
            }
            Thread.sleep(20L);
        }
        Thread.sleep(150L);
        inj.shutdown();
        assertEquals(2, files.size(), "main.js + app.css kept; vendor bundle and image skipped; duplicate merged");
        ApiCall js = files.stream().filter(c -> "JS".equals(c.capture.getResourceKind())).findFirst().orElse(null);
        assertTrue(js != null && js.getHits() == 2, "same JS loaded twice = 1 entry, 2 hits");
        assertTrue(js.getApiCode().isEmpty(), "files get no API code (not mixed into the API list)");
        assertTrue(js.groupPath.contains("[File tĩnh] > JS"), "grouped under [File tĩnh]");
        ExtenderPushManager pm = new ExtenderPushManager(api, cfg, null, null);
        assertEquals(2, pm.enqueueFiles(state.getActionGroups().snapshotGroups(), "FILES"), "push queue: JS/CSS");
        passed++;
    }

    // ------------------------------------------------------------------

    private static Map<String, String> hdrs(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("Host", "shop.test");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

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
