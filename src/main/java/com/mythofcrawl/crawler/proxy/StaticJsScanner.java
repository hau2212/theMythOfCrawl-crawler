package com.mythofcrawl.crawler.proxy;

import com.mythofcrawl.crawler.core.guardrail.LiveIdPool;
import com.mythofcrawl.crawler.excel.ExcelSpecMatcher;
import com.mythofcrawl.crawler.model.CrawlConfig;
import com.mythofcrawl.crawler.model.CrawlState;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asynchronous Java background scanner that extracts hidden routes, API endpoints,
 * ES6 template-literal endpoints, router config paths, inline SSR state (__NEXT_DATA__ / __NUXT__),
 * GraphQL operations, and gRPC-Web service paths from .js bundles and HTML inline scripts,
 * concretizing parameterized routes with {@link LiveIdPool} as IDs are harvested.
 */
public final class StaticJsScanner {

    private static final int MAX_JS_SCAN_CHARS = 6_000_000;
    private static final int MAX_FINDINGS_PER_BUNDLE = 2500;
    private static final int MAX_PENDING_TEMPLATES = 300;

    private static final Pattern QUOTED_OR_TEMPLATE_PATH = Pattern.compile(
        "[\"'`](?:\\$\\{[^}`\"'\\r\\n]{1,48}\\})?(/(?:[a-zA-Z0-9_\\-.:{}*]+|\\$\\{[^}`\"'\\r\\n]{1,48}\\})(?:/(?:[a-zA-Z0-9_\\-.:{}*]+|\\$\\{[^}`\"'\\r\\n]{1,48}\\}))*)[\"'`]");

    private static final Pattern ROUTER_PATH_PROP = Pattern.compile(
        "\\b(?:path|to|route|href)\\s*:\\s*[\"'`](/?[a-zA-Z0-9_\\-.:{}]+(?:/[a-zA-Z0-9_\\-.:{}]+)*)[\"'`]");

    private static final Pattern FULL_URL_ENDPOINT = Pattern.compile(
        "[\"'`](https?://([a-zA-Z0-9.-]+(?::\\d+)?)(/[a-zA-Z0-9_\\-./:{}*]+))[\"'`]");

    private static final Pattern TEMPLATE_EXPR = Pattern.compile("\\$\\{([^}]+)\\}");

    private static final Pattern INLINE_SCRIPT_BLOCK = Pattern.compile(
        "(?is)<script\\b[^>]*>(.*?)</script>");

    private static final Pattern GRAPHQL_OP_DEF = Pattern.compile(
        "\\b(query|mutation|subscription)\\s+([A-Za-z_][A-Za-z0-9_]{2,48})\\s*[({]");

    // axios.get("/x"), http.post<T>(`/x/${id}`), $http.put('x'), api.delete("..."), ky.patch(...)
    private static final Pattern HTTP_VERB_CALL = Pattern.compile(
        "([A-Za-z_$][\\w$]*)\\s*\\.(get|post|put|patch|delete|del|head)\\s*(?:<[^>()]{0,80}>)?\\s*\\(\\s*[\"'`]([^\"'`\\s]{1,200})[\"'`](\\s*\\+)?");

    private static final Pattern HTTP_CLIENT_RECEIVER = Pattern.compile(
        "(?i).*(axios|http|api|client|request|req|service|svc|fetch|ky|ajax|rest|instance|\\$http|backend|gateway).*");

    // fetch("/x", { method: "POST" ... })
    private static final Pattern FETCH_WITH_METHOD = Pattern.compile(
        "\\bfetch\\s*\\(\\s*[\"'`]([^\"'`\\s]{1,200})[\"'`]\\s*,\\s*\\{(?:[^{}]|\\{[^{}]{0,200}\\}){0,400}?\\bmethod\\s*:\\s*[\"'`]([A-Za-z]{3,7})[\"'`]");

    // plain fetch("/x") / $.getJSON("/x") / $.ajax("/x") without explicit verb
    private static final Pattern FETCH_PLAIN = Pattern.compile(
        "(?:\\bfetch|\\$\\.getJSON|\\$\\.ajax|\\bnew\\s+Request|\\bnew\\s+EventSource)\\s*\\(\\s*[\"'`]([^\"'`\\s]{1,200})[\"'`]");

    // { url: "/x", method: "post" } and { method: "DELETE", url: "/x" } (axios/jQuery/umi-request/ofetch configs)
    private static final Pattern OBJ_URL_THEN_METHOD = Pattern.compile(
        "\\b(?:url|path|endpoint)\\s*:\\s*[\"'`]([^\"'`\\s]{1,200})[\"'`][^{};]{0,240}?\\b(?:method|type)\\s*:\\s*[\"'`]([A-Za-z]{3,7})[\"'`]");
    private static final Pattern OBJ_METHOD_THEN_URL = Pattern.compile(
        "\\b(?:method|type)\\s*:\\s*[\"'`]([A-Za-z]{3,7})[\"'`][^{};]{0,240}?\\b(?:url|path|endpoint)\\s*:\\s*[\"'`]([^\"'`\\s]{1,200})[\"'`]");

    // xhr.open("POST", "/x")
    private static final Pattern XHR_OPEN = Pattern.compile(
        "\\.open\\s*\\(\\s*[\"'`](GET|POST|PUT|PATCH|DELETE|HEAD)[\"'`]\\s*,\\s*[\"'`]([^\"'`\\s]{1,200})[\"'`]",
        Pattern.CASE_INSENSITIVE);

    // axios.create({ baseURL: "https://api.x.com/v1" }) / baseUrl: "/api"
    private static final Pattern BASE_URL = Pattern.compile(
        "\\b(?:baseURL|baseUrl|BASE_URL|apiBase|API_BASE|apiUrl|API_URL|apiPrefix|API_PREFIX)\\s*[:=]\\s*[\"'`]([^\"'`\\s]{1,160})[\"'`]");

    private static final java.util.Set<String> HTTP_VERBS = new java.util.HashSet<>(
        java.util.List.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"));

    private static final Pattern STATIC_NOISE = Pattern.compile(
        ".*\\.(png|jpe?g|gif|svg|ico|webp|css|scss|less|woff2?|ttf|eot|map|mp4|mp3|pdf)$",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern MIME_OR_NOISE = Pattern.compile(
        "^/(?:application|text|image|audio|video|font|multipart|node_modules|webpack|__webpack|_next/static|assets/|static/).*",
        Pattern.CASE_INSENSITIVE);

    private final ExecutorService executor;
    private final CrawlConfig config;
    private final CrawlState state;
    private volatile ExcelSpecMatcher matcher;
    private volatile LiveIdPool liveIdPool;
    private volatile Runnable onUpdateCallback;
    private final Object templateLock = new Object();
    // routeTemplate -> sourceJsUrl
    private final Map<String, String> pendingParameterizedRoutes = new LinkedHashMap<>();
    // API base paths seen in client configs (e.g. "/api/v2"), used to anchor relative call sites
    private final java.util.Set<String> knownBasePaths = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    public StaticJsScanner(CrawlConfig config, CrawlState state, ExcelSpecMatcher matcher) {
        this.config = config;
        this.state = state;
        this.matcher = matcher;
        this.executor = new ThreadPoolExecutor(
            1,
            2,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(128),
            r -> {
                Thread t = new Thread(r, "MythCrawler-JsScanner");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy()
        );
    }

    public void setMatcher(ExcelSpecMatcher matcher) {
        this.matcher = matcher;
    }

    public void setLiveIdPool(LiveIdPool liveIdPool) {
        this.liveIdPool = liveIdPool;
    }

    public void setOnUpdateCallback(Runnable cb) {
        this.onUpdateCallback = cb;
    }

    public void submitJsScan(String jsUrl, String jsBody) {
        if (jsBody == null || jsBody.isEmpty() || !config.isCaptureJsEndpoints()) {
            return;
        }
        String slice = jsBody.length() > MAX_JS_SCAN_CHARS ? jsBody.substring(0, MAX_JS_SCAN_CHARS) : jsBody;
        executor.execute(() -> scanBody(jsUrl, slice));
    }

    /**
     * Extracts inline {@code <script>} blocks (including Next.js {@code __NEXT_DATA__} and Nuxt state)
     * from HTML documents and scans them asynchronously for routes and API endpoints.
     */
    public void submitHtmlInlineScan(String pageUrl, String htmlBody) {
        if (htmlBody == null || htmlBody.isEmpty() || !config.isCaptureJsEndpoints()) {
            return;
        }
        String slice = htmlBody.length() > 1_500_000 ? htmlBody.substring(0, 1_500_000) : htmlBody;
        executor.execute(() -> {
            StringBuilder scripts = new StringBuilder();
            Matcher sm = INLINE_SCRIPT_BLOCK.matcher(slice);
            int blocks = 0;
            while (sm.find() && blocks < 40 && scripts.length() < 512_000) {
                String chunk = sm.group(1);
                if (chunk != null && chunk.length() >= 8 && !chunk.contains("__MYTH_CRAWLER_LOADED__")) {
                    scripts.append(chunk).append('\n');
                    blocks++;
                }
            }
            if (scripts.length() > 0) {
                scanBody(pageUrl, scripts.toString());
            }
        });
    }

    /**
     * Re-evaluates previously discovered parameterized JS routes (e.g. {@code /orders/{orderId}})
     * whenever {@link LiveIdPool} harvests fresh IDs from backend JSON responses.
     */
    public void tryConcretizePendingRoutes() {
        LiveIdPool pool = this.liveIdPool;
        if (pool == null || !config.isDeepCrawlMode()) {
            return;
        }
        List<Map.Entry<String, String>> snapshot;
        synchronized (templateLock) {
            if (pendingParameterizedRoutes.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(pendingParameterizedRoutes.entrySet());
        }
        boolean anyEnqueued = false;
        for (Map.Entry<String, String> entry : snapshot) {
            if (state.enqueueJsRouteIfEligible(entry.getKey(), entry.getValue(), config, pool)) {
                anyEnqueued = true;
                synchronized (templateLock) {
                    pendingParameterizedRoutes.remove(entry.getKey());
                }
            }
        }
        if (anyEnqueued && onUpdateCallback != null) {
            onUpdateCallback.run();
        }
    }

    private void scanBody(String jsUrl, String jsBody) {
        try {
            ExcelSpecMatcher currentMatcher = this.matcher;
            if (currentMatcher != null && currentMatcher.isLoaded()) {
                currentMatcher.attachJsHintIfMentioned(jsBody, jsUrl);
            }

            String origin = extractOrigin(jsUrl);
            String shortName = shortJsName(jsUrl);
            boolean changed = false;
            int count = 0;

            // 0. HTTP client call sites first: these are APIs (fetch('/logger', {method:'POST'})), never pages to visit
            java.util.Set<String> apiCallPaths = new java.util.HashSet<>();
            if (scanHttpCallSites(jsBody, origin, shortName, apiCallPaths)) {
                changed = true;
            }
            currentApiCallPaths.set(apiCallPaths);

            // 1. Quoted paths & ES6 template-literal paths (`${base}/orders/${order.id}`)
            Matcher m = QUOTED_OR_TEMPLATE_PATH.matcher(jsBody);
            while (m.find() && count < MAX_FINDINGS_PER_BUNDLE) {
                String rawPath = m.group(1);
                String path = normalizeTemplatePlaceholders(rawPath);
                if (recordDiscoveredPath(path, origin, jsUrl, shortName)) {
                    changed = true;
                    count++;
                }
            }

            // 2. Router object definitions (e.g. { path: "orders/:orderId" } in React/Vue Router)
            Matcher rm = ROUTER_PATH_PROP.matcher(jsBody);
            int rCount = 0;
            while (rm.find() && rCount < 400) {
                String rp = rm.group(1);
                // bare words ({to:"to"}, {href:"href"}) are property values, not routes: require a slash
                if (rp == null || rp.length() < 2 || rp.length() > 120 || !rp.contains("/")) {
                    continue;
                }
                String normRp = rp.startsWith("/") ? rp : ("/" + rp);
                if (recordDiscoveredPath(normRp, origin, jsUrl, shortName)) {
                    changed = true;
                    rCount++;
                }
            }

            // 3. Full in-scope subdomain URLs (e.g. https://api.example.com/v1/orders)
            Matcher fm = FULL_URL_ENDPOINT.matcher(jsBody);
            int fCount = 0;
            while (fm.find() && fCount < 300) {
                String hostWithPort = fm.group(2);
                String subPath = fm.group(3);
                int colon = hostWithPort.indexOf(':');
                String hostOnly = colon > 0 ? hostWithPort.substring(0, colon) : hostWithPort;
                if (config.isHostAllowed(hostOnly)) {
                    String cleanSubPath = normalizeTemplatePlaceholders(subPath);
                    if (recordDiscoveredPath(cleanSubPath, extractOrigin(fm.group(1)), fm.group(1), shortName)) {
                        changed = true;
                        fCount++;
                    }
                }
            }


            // 4. Extract GraphQL operation definitions embedded in JS bundles
            if (jsBody.contains("query ") || jsBody.contains("mutation ") || jsBody.contains("subscription ")) {
                Matcher gm = GRAPHQL_OP_DEF.matcher(jsBody);
                int gCount = 0;
                while (gm.find() && gCount < 200) {
                    state.addDiscoveredJsEndpoint(
                        "[GraphQL " + gm.group(1) + "] " + gm.group(2) + "  (from " + shortName + ")");
                    changed = true;
                    gCount++;
                }
            }

            if (changed && onUpdateCallback != null) {
                onUpdateCallback.run();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Extracts endpoints together with their HTTP verb from client call sites (axios/fetch/XHR/jQuery/Angular
     * HttpClient/config objects) and registers them as inventory hints, so endpoints that exist in the bundle
     * but were never triggered at runtime show up as a coverage gap instead of being silently missed.
     */
    boolean scanHttpCallSites(String jsBody, String origin, String shortName) {
        return scanHttpCallSites(jsBody, origin, shortName, null);
    }

    private final ThreadLocal<java.util.Set<String>> currentApiCallPaths =
        ThreadLocal.withInitial(java.util.HashSet::new);
    private final ThreadLocal<java.util.Set<String>> collectSink = new ThreadLocal<>();

    boolean scanHttpCallSites(String jsBody, String origin, String shortName, java.util.Set<String> apiPathsOut) {
        collectSink.set(apiPathsOut);
        try {
            return scanHttpCallSitesInner(jsBody, origin, shortName);
        } finally {
            collectSink.remove();
        }
    }

    private boolean scanHttpCallSitesInner(String jsBody, String origin, String shortName) {
        boolean changed = false;
        Matcher bm = BASE_URL.matcher(jsBody);
        int bCount = 0;
        while (bm.find() && bCount < 20) {
            String base = toPathPart(bm.group(1));
            if (base != null && base.length() > 1 && base.length() < 80 && !base.contains("${")) {
                knownBasePaths.add(base.endsWith("/") ? base.substring(0, base.length() - 1) : base);
                bCount++;
            }
        }
        int budget = 1500;
        Matcher vm = HTTP_VERB_CALL.matcher(jsBody);
        while (vm.find() && budget-- > 0) {
            String receiver = vm.group(1);
            String verb = vm.group(2).toUpperCase(Locale.ROOT);
            if ("DEL".equals(verb)) {
                verb = "DELETE";
            }
            String url = vm.group(3);
            boolean concatenated = vm.group(4) != null;
            if (concatenated && url.endsWith("/")) {
                url = url + "{id}"; // '/api/orders/' + id
            }
            // Bare words (".get('key')") only count when the receiver looks like an HTTP client
            boolean clientReceiver = HTTP_CLIENT_RECEIVER.matcher(receiver).matches();
            // Minified axios instance ("c.get('orders')") next to a known baseURL: accept plural/kebab resources
            boolean minifiedClient = receiver.length() <= 2 && !knownBasePaths.isEmpty()
                && url.matches("[a-z][a-z0-9-]{3,40}") && (url.endsWith("s") || url.contains("-"));
            if (!url.contains("/") && !clientReceiver && !minifiedClient) {
                continue;
            }
            if (("GET".equals(verb) || "DELETE".equals(verb)) && !url.contains("/") && isMapLikeReceiver(receiver)) {
                continue;
            }
            changed |= registerCallSite(verb, url, origin, shortName, true);
        }
        Matcher fm = FETCH_WITH_METHOD.matcher(jsBody);
        while (fm.find() && budget-- > 0) {
            changed |= registerCallSite(fm.group(2).toUpperCase(Locale.ROOT), fm.group(1), origin, shortName, false);
        }
        Matcher pm = FETCH_PLAIN.matcher(jsBody);
        while (pm.find() && budget-- > 0) {
            changed |= registerCallSite("", pm.group(1), origin, shortName, false);
        }
        Matcher om = OBJ_URL_THEN_METHOD.matcher(jsBody);
        while (om.find() && budget-- > 0) {
            changed |= registerCallSite(om.group(2).toUpperCase(Locale.ROOT), om.group(1), origin, shortName, true);
        }
        Matcher om2 = OBJ_METHOD_THEN_URL.matcher(jsBody);
        while (om2.find() && budget-- > 0) {
            changed |= registerCallSite(om2.group(1).toUpperCase(Locale.ROOT), om2.group(2), origin, shortName, true);
        }
        Matcher xm = XHR_OPEN.matcher(jsBody);
        while (xm.find() && budget-- > 0) {
            changed |= registerCallSite(xm.group(1).toUpperCase(Locale.ROOT), xm.group(2), origin, shortName, false);
        }
        return changed;
    }

    private boolean registerCallSite(String verb, String rawUrl, String origin, String shortName, boolean strictShape) {
        if (rawUrl == null) {
            return false;
        }
        String method = HTTP_VERBS.contains(verb) ? verb : "";
        if (!verb.isEmpty() && method.isEmpty()) {
            return false; // e.g. type: "text" in a non-request object
        }
        String url = rawUrl.trim();
        if (url.startsWith("http://") || url.startsWith("https://")) {
            String host = extractHost(url);
            if (host.isEmpty() || !config.isHostAllowed(host)) {
                return false;
            }
        } else if (url.startsWith("//") || url.startsWith("data:") || url.startsWith("blob:")
            || url.startsWith("#") || url.startsWith("mailto:") || url.startsWith("javascript:")) {
            return false;
        }
        String path = toPathPart(normalizeTemplatePlaceholders(url));
        if (path == null || path.isEmpty()) {
            return false;
        }
        boolean relative = !path.startsWith("/");
        if (relative) {
            // ".get('Content-Type')", ".get('key')": only keep relative strings that look like paths
            if (strictShape && !path.contains("/") && !looksLikeResourceWord(path)) {
                return false;
            }
            if (path.contains(" ") || path.contains(".") && !path.contains("/")) {
                return false;
            }
            path = "/" + path;
        }
        if (path.length() < 2 || path.length() > 160 || STATIC_NOISE.matcher(path).matches()
            || MIME_OR_NOISE.matcher(path).matches() || path.contains("..") || path.contains("*")) {
            return false;
        }
        java.util.Set<String> sink = collectSink.get();
        if (sink != null) {
            sink.add(path);
        }
        boolean added = false;
        List<String> bases = relative ? snapshotBases() : java.util.Collections.emptyList();
        if (bases.isEmpty()) {
            added = state.getActionGroups().getCatalog().addHint(method, path, "JS " + shortName);
        } else {
            for (String base : bases) {
                added |= state.getActionGroups().getCatalog().addHint(method, base + path, "JS " + shortName + " (baseURL)");
            }
        }
        if (added) {
            state.addDiscoveredJsEndpoint((method.isEmpty() ? "" : method + " ") + path + "  (from " + shortName + ")");
        }
        return added;
    }

    private static boolean isMapLikeReceiver(String receiver) {
        String r = receiver.toLowerCase(Locale.ROOT);
        return r.contains("map") || r.contains("cache") || r.contains("store") || r.contains("storage")
            || r.contains("param") || r.contains("header") || r.contains("cookie") || r.contains("form")
            || r.contains("config") || r.contains("option") || r.contains("searchparams");
    }

    private List<String> snapshotBases() {
        synchronized (knownBasePaths) {
            return new ArrayList<>(knownBasePaths);
        }
    }

    private static boolean looksLikeResourceWord(String s) {
        // a bare resource name relative to a baseURL, e.g. axios.get("orders") / api.post("login")
        return s.length() >= 3 && s.length() <= 40 && s.matches("[a-z][a-zA-Z0-9_-]*(?:\\?.*)?")
            && !s.equalsIgnoreCase("length") && !s.equalsIgnoreCase("value");
    }

    private static String toPathPart(String url) {
        if (url == null) {
            return null;
        }
        String u = url.trim();
        int scheme = u.indexOf("://");
        if (scheme > 0 && scheme < 8) {
            int slash = u.indexOf('/', scheme + 3);
            u = slash >= 0 ? u.substring(slash) : "/";
        }
        int q = u.indexOf('?');
        if (q >= 0) {
            u = u.substring(0, q);
        }
        int h = u.indexOf('#');
        if (h >= 0) {
            u = u.substring(0, h);
        }
        return u;
    }

    private static String extractHost(String url) {
        try {
            URI uri = URI.create(url.replaceAll("\\$\\{[^}]*\\}", "x").replace("{", "").replace("}", ""));
            return uri.getHost() != null ? uri.getHost() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private boolean recordDiscoveredPath(String path, String origin, String sourceUrl, String shortName) {
        if (path == null || path.length() < 2 || path.length() > 150) {
            return false;
        }
        if (path.startsWith("//") || STATIC_NOISE.matcher(path).matches()
            || MIME_OR_NOISE.matcher(path).matches()) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/api/") || lower.contains("/v1/") || lower.contains("/v2/")
            || lower.contains("/v3/") || lower.contains("/v4/") || lower.contains("/graphql")
            || lower.contains("/rest/") || lower.contains("/rpc/") || lower.contains("/internal/")
            || path.matches("^/[a-zA-Z0-9_.]+\\.[A-Z][a-zA-Z0-9_]+/[A-Z][a-zA-Z0-9_]+$")) {
            state.addDiscoveredJsEndpoint(path + "  (from " + shortName + ")");
            state.getActionGroups().getCatalog().addHint("", path, "JS " + shortName);
            return true;
        }
        if (currentApiCallPaths.get().contains(path)) {
            return false; // called with fetch/XHR/axios: an API, not a page route
        }
        if (!origin.isEmpty() && !path.contains("*") && !path.contains("..") && !lower.endsWith(".js")) {
            boolean hasParam = path.contains("{") || path.contains(":");
            if (config.isDeepCrawlMode()) {
                if (!hasParam) {
                    state.enqueueJsRouteIfEligible(path, sourceUrl, config, liveIdPool);
                } else {
                    boolean enqueuedNow = state.enqueueJsRouteIfEligible(path, sourceUrl, config, liveIdPool);
                    if (!enqueuedNow) {
                        rememberParameterizedTemplate(path, sourceUrl);
                    }
                }
            }
            state.addDiscoveredJsEndpoint(path + "  [route] (from " + shortName + ")");
            return true;
        }
        return false;
    }

    private void rememberParameterizedTemplate(String routeTemplate, String sourceUrl) {
        synchronized (templateLock) {
            if (pendingParameterizedRoutes.size() < MAX_PENDING_TEMPLATES) {
                pendingParameterizedRoutes.putIfAbsent(routeTemplate, sourceUrl);
            }
        }
    }

    static String normalizeTemplatePlaceholders(String raw) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        Matcher m = TEMPLATE_EXPR.matcher(raw);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String expr = m.group(1).trim();
            String token = extractCleanParamName(expr);
            m.appendReplacement(sb, Matcher.quoteReplacement("{" + token + "}"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String extractCleanParamName(String expr) {
        if (expr == null || expr.isEmpty()) {
            return "id";
        }
        String cleaned = expr.replaceAll("[^a-zA-Z0-9_.]", "");
        int dot = cleaned.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < cleaned.length()) {
            String prop = cleaned.substring(dot + 1);
            String obj = cleaned.substring(0, dot);
            int prevDot = obj.lastIndexOf('.');
            if (prevDot >= 0) {
                obj = obj.substring(prevDot + 1);
            }
            if ("id".equalsIgnoreCase(prop) && !obj.isEmpty() && obj.length() <= 20) {
                return obj + "Id";
            }
            cleaned = prop;
        }
        if (cleaned.isEmpty() || cleaned.length() > 32) {
            return "id";
        }
        return cleaned;
    }

    private static String extractOrigin(String url) {
        try {
            URI u = URI.create(url);
            if (u.getScheme() != null && u.getHost() != null) {
                String port = u.getPort() > 0 ? (":" + u.getPort()) : "";
                return u.getScheme() + "://" + u.getHost() + port;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String shortJsName(String url) {
        if (url == null) {
            return "";
        }
        int q = url.indexOf('?');
        String clean = q >= 0 ? url.substring(0, q) : url;
        int slash = clean.lastIndexOf('/');
        return slash >= 0 && slash + 1 < clean.length() ? clean.substring(slash + 1) : clean;
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
