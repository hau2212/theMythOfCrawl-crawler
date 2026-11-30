package com.mythofcrawl.crawler.core.naming;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java (Law 7) deterministic API namer used when no reference Excel checklist exists.
 *
 * <p>Derives, from HTTP method + path (+ GraphQL operation / RPC-style query action):
 * <ul>
 *   <li>a semantic path template with meaningful placeholders
 *       ({@code /api/v1/orders/123/items/9f..} -> {@code /api/v1/orders/{orderId}/items/{itemId}}),</li>
 *   <li>an OpenAPI-style camelCase {@code operationId} ({@code listOrders}, {@code getOrder},
 *       {@code createOrder}, {@code cancelOrder}, {@code getUserOrder}...),</li>
 *   <li>a Vietnamese human name ("Lấy danh sách orders", "Hủy order"...),</li>
 *   <li>a CRUD/semantic {@link Category} used for Action triage and Logger++ push decisions.</li>
 * </ul>
 * Strategy follows common operationId generators (method-to-verb mapping + path tokens + uniqueness
 * suffix handled by {@link ApiCatalog}).
 */
public final class ApiNamer {

    public enum Category {
        PAGE("Trang", false),
        READ_LIST("Đọc danh sách", false),
        READ_ONE("Đọc chi tiết", false),
        SEARCH("Tìm kiếm", false),
        EXPORT("Xuất / Tải xuống", false),
        CREATE("Tạo mới", true),
        UPDATE("Cập nhật", true),
        DELETE("Xóa", true),
        ACTION("Thao tác nghiệp vụ", true),
        AUTH("Xác thực", true),
        UPLOAD("Tải lên", true),
        GRAPHQL_QUERY("GraphQL query", false),
        GRAPHQL_MUTATION("GraphQL mutation", true),
        RPC("RPC / Gọi hàm", true),
        OTHER("Khác", false);

        public final String labelVi;
        /** True when the call is expected to change server state (should be reviewed before replay). */
        public final boolean stateChanging;

        Category(String labelVi, boolean stateChanging) {
            this.labelVi = labelVi;
            this.stateChanging = stateChanging;
        }
    }

    /** Immutable naming result. */
    public static final class Naming {
        public final String method;
        public final String template;
        public final String operationId;
        public final String nameVi;
        public final Category category;
        public final String resource;
        public final List<String> placeholders;

        Naming(String method, String template, String operationId, String nameVi, Category category,
               String resource, List<String> placeholders) {
            this.method = method;
            this.template = template;
            this.operationId = operationId;
            this.nameVi = nameVi;
            this.category = category;
            this.resource = resource;
            this.placeholders = Collections.unmodifiableList(new ArrayList<>(placeholders));
        }
    }

    private static final Pattern NUMERIC = Pattern.compile("^\\d+$");
    private static final Pattern UUID = Pattern.compile(
        "^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$");
    private static final Pattern LONG_HEX = Pattern.compile("^[0-9a-fA-F]{16,}$");
    private static final Pattern ULID = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{26}$");
    private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}(?:[T ][0-9:.Z+-]*)?$");
    private static final Pattern EMAIL = Pattern.compile("^[^@/\\s]+@[^@/\\s]+\\.[A-Za-z]{2,}$");
    private static final Pattern VERSION = Pattern.compile("^v\\d+(?:\\.\\d+)*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER = Pattern.compile("^(?:\\{[^}]*\\}|:[A-Za-z_][A-Za-z0-9_]*|\\[[^\\]]+\\])$");
    private static final Pattern TOKEN_LIKE = Pattern.compile("^[A-Za-z0-9_-]{20,}$");
    private static final Pattern FILE_EXT = Pattern.compile("^(.+)\\.(json|xml|php|aspx?|jsp|do|action|cgi|html?)$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern DOC_EXT = Pattern.compile("^.+\\.(html?|php|aspx?|jsp)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CAMEL_VERB_PREFIX = Pattern.compile(
        "^(get|list|fetch|load|query|find|search|create|add|insert|new|update|edit|modify|set|save|put|patch|"
            + "delete|remove|del|destroy|cancel|approve|reject|submit|send|confirm|verify|check|validate|"
            + "export|import|download|upload|login|logout|register|refresh|reset|sync|count|calc|calculate|"
            + "generate|toggle|enable|disable|activate|deactivate|assign|move|copy|clone|preview|publish)"
            + "(?:[A-Z_-].*)?$");

    private static final Set<String> NOISE_PREFIX = new HashSet<>(List.of(
        "api", "apis", "rest", "public", "private", "internal", "external", "service", "services",
        "gateway", "gw", "app", "web", "backend", "bff", "svc", "ajax", "json", "data", "mobile", "client", "proxy"));

    private static final Map<String, String> VERB_VI = new HashMap<>();
    private static final Set<String> AUTH_VERBS = new HashSet<>(List.of(
        "login", "logout", "signin", "signout", "signup", "register", "token", "refresh", "otp", "2fa", "mfa",
        "authorize", "authenticate", "auth", "oauth", "sso", "password", "forgot-password", "reset-password",
        "change-password", "verify-otp", "captcha", "session", "sessions"));
    private static final Set<String> SEARCH_WORDS = new HashSet<>(List.of(
        "search", "filter", "query", "lookup", "autocomplete", "suggest", "suggestions", "find"));
    private static final Set<String> EXPORT_WORDS = new HashSet<>(List.of(
        "export", "download", "print", "report", "reports", "pdf", "excel", "csv", "xlsx"));
    private static final Set<String> UPLOAD_WORDS = new HashSet<>(List.of(
        "upload", "uploads", "import", "attachment", "attachments", "avatar", "file", "files", "media"));
    private static final Set<String> SELF_WORDS = new HashSet<>(List.of(
        "me", "self", "current", "mine", "my", "profile", "whoami", "userinfo"));

    static {
        String[][] pairs = {
            {"cancel", "Hủy"}, {"approve", "Duyệt"}, {"reject", "Từ chối"}, {"submit", "Gửi"},
            {"send", "Gửi"}, {"confirm", "Xác nhận"}, {"verify", "Xác minh"}, {"validate", "Kiểm tra hợp lệ"},
            {"check", "Kiểm tra"}, {"reset", "Đặt lại"}, {"activate", "Kích hoạt"}, {"deactivate", "Vô hiệu hóa"},
            {"enable", "Bật"}, {"disable", "Tắt"}, {"publish", "Xuất bản"}, {"unpublish", "Gỡ xuất bản"},
            {"archive", "Lưu trữ"}, {"unarchive", "Bỏ lưu trữ"}, {"restore", "Khôi phục"}, {"assign", "Gán"},
            {"unassign", "Bỏ gán"}, {"lock", "Khóa"}, {"unlock", "Mở khóa"}, {"close", "Đóng"}, {"open", "Mở"},
            {"complete", "Hoàn tất"}, {"start", "Bắt đầu"}, {"stop", "Dừng"}, {"pause", "Tạm dừng"},
            {"resume", "Tiếp tục"}, {"retry", "Thử lại"}, {"preview", "Xem trước"}, {"calculate", "Tính toán"},
            {"calc", "Tính toán"}, {"generate", "Sinh"}, {"duplicate", "Nhân bản"}, {"clone", "Nhân bản"},
            {"copy", "Sao chép"}, {"move", "Di chuyển"}, {"share", "Chia sẻ"}, {"invite", "Mời"},
            {"accept", "Chấp nhận"}, {"decline", "Từ chối"}, {"follow", "Theo dõi"}, {"unfollow", "Bỏ theo dõi"},
            {"like", "Thích"}, {"unlike", "Bỏ thích"}, {"subscribe", "Đăng ký nhận"}, {"unsubscribe", "Hủy đăng ký nhận"},
            {"pay", "Thanh toán"}, {"checkout", "Thanh toán"}, {"refund", "Hoàn tiền"}, {"login", "Đăng nhập"},
            {"signin", "Đăng nhập"}, {"logout", "Đăng xuất"}, {"signout", "Đăng xuất"}, {"register", "Đăng ký"},
            {"signup", "Đăng ký"}, {"refresh", "Làm mới"}, {"token", "Cấp token"}, {"upload", "Tải lên"},
            {"import", "Nhập dữ liệu"}, {"download", "Tải xuống"}, {"export", "Xuất dữ liệu"}, {"print", "In"},
            {"search", "Tìm kiếm"}, {"filter", "Lọc"}, {"sync", "Đồng bộ"}, {"count", "Đếm"},
            {"toggle", "Bật/tắt"}, {"mark", "Đánh dấu"}, {"read", "Đánh dấu đã đọc"}, {"rate", "Đánh giá"},
            {"review", "Đánh giá"}, {"comment", "Bình luận"}, {"reply", "Trả lời"}, {"report", "Báo cáo"},
            {"block", "Chặn"}, {"unblock", "Bỏ chặn"}, {"ban", "Cấm"}, {"kick", "Loại"}, {"join", "Tham gia"},
            {"leave", "Rời"}, {"vote", "Bình chọn"}, {"apply", "Áp dụng"}, {"redeem", "Đổi"}, {"transfer", "Chuyển"},
            {"withdraw", "Rút"}, {"deposit", "Nạp"}, {"order", "Đặt hàng"}, {"book", "Đặt chỗ"}, {"sort", "Sắp xếp"},
            {"reorder", "Sắp xếp lại"}, {"bulk", "Thao tác hàng loạt"}, {"batch", "Thao tác hàng loạt"},
            {"otp", "Gửi/kiểm OTP"}, {"captcha", "Lấy captcha"}, {"autocomplete", "Gợi ý"}, {"suggest", "Gợi ý"},
            {"lookup", "Tra cứu"}, {"notify", "Thông báo"}, {"ping", "Kiểm tra kết nối"}, {"health", "Kiểm tra sức khỏe"},
            {"status", "Xem trạng thái"}, {"summary", "Xem tổng hợp"}, {"stats", "Xem thống kê"},
            {"statistics", "Xem thống kê"}, {"dashboard", "Xem dashboard"}
        };
        for (String[] p : pairs) {
            VERB_VI.put(p[0], p[1]);
        }
    }

    private ApiNamer() {
    }

    // ------------------------------------------------------------------ public API

    public static Naming name(String method, String pathWithQuery) {
        return name(method, pathWithQuery, "", "", "");
    }

    /**
     * @param method        HTTP method
     * @param pathWithQuery request path (may include query string, may be a full URL)
     * @param graphqlOp     GraphQL operation name ("" when none)
     * @param reqContentType request Content-Type ("" when unknown)
     * @param respMimeHint  response MIME hint (e.g. "HTML"), used to classify page loads
     */
    public static Naming name(String method, String pathWithQuery, String graphqlOp, String reqContentType,
                              String respMimeHint) {
        return name(method, pathWithQuery, graphqlOp, reqContentType, respMimeHint, "");
    }

    /**
     * @param rpcHint function name carried in the body (JSON-RPC {@code "method"}), used like {@code ?action=}
     */
    public static Naming name(String method, String pathWithQuery, String graphqlOp, String reqContentType,
                              String respMimeHint, String rpcHint) {
        String m = method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        String rawPath = stripToPath(pathWithQuery);
        String query = extractQuery(pathWithQuery);
        List<String> placeholders = new ArrayList<>();
        List<String> rawSegs = splitSegments(rawPath);
        List<String> tplSegs = templateSegments(rawSegs, placeholders);
        String template = tplSegs.isEmpty() ? "/" : "/" + String.join("/", tplSegs);
        if (rawPath.endsWith("/") && !"/".equals(template)) {
            template = template + "/";
        }

        // 1. GraphQL operation name wins: it is the most precise human handle there is
        if (graphqlOp != null && !graphqlOp.isBlank()) {
            String op = graphqlOp.trim();
            boolean mutation = op.toLowerCase(Locale.ROOT).startsWith("mutation")
                || CAMEL_VERB_PREFIX.matcher(lowerFirst(op)).matches() && isMutatingVerb(lowerFirst(op));
            String clean = op.replaceFirst("(?i)^(query|mutation|subscription)\\s*[:\\s]\\s*", "");
            String opId = toCamel(clean);
            Category cat = mutation ? Category.GRAPHQL_MUTATION : Category.GRAPHQL_QUERY;
            return new Naming(m, template, opId.isEmpty() ? "graphql" : opId,
                "GraphQL " + (mutation ? "mutation" : "query") + " '" + clean + "'", cat, "graphql", placeholders);
        }

        // 2. RPC-style query action (?action=saveUser, ?act=, ?cmd=, ?op=, ?method=, ?do=, ?task=)
        String rpcAction = rpcHint != null && !rpcHint.isBlank() ? rpcHint.trim() : findRpcAction(query);

        // 3. Resource chain analysis (ignore versions & infrastructure prefixes)
        List<String> literals = new ArrayList<>();
        List<Boolean> literalFollowedByParam = new ArrayList<>();
        boolean lastIsParam = false;
        for (int i = 0; i < tplSegs.size(); i++) {
            String s = tplSegs.get(i);
            boolean isParam = s.startsWith("{");
            if (isParam) {
                if (!literalFollowedByParam.isEmpty()) {
                    literalFollowedByParam.set(literalFollowedByParam.size() - 1, Boolean.TRUE);
                }
                lastIsParam = (i == tplSegs.size() - 1);
                continue;
            }
            lastIsParam = false;
            String base = stripExt(s);
            String low = base.toLowerCase(Locale.ROOT);
            if (literals.isEmpty() && (NOISE_PREFIX.contains(low) || VERSION.matcher(low).matches())) {
                continue;
            }
            if (VERSION.matcher(low).matches()) {
                continue;
            }
            literals.add(base);
            literalFollowedByParam.add(Boolean.FALSE);
        }
        if (literals.isEmpty() && !tplSegs.isEmpty()) {
            // e.g. "/api/v1" -> fall back to last literal so we still produce a name
            for (int i = tplSegs.size() - 1; i >= 0; i--) {
                if (!tplSegs.get(i).startsWith("{")) {
                    literals.add(stripExt(tplSegs.get(i)));
                    literalFollowedByParam.add(Boolean.FALSE);
                    break;
                }
            }
        }

        boolean isDocument = "HTML".equalsIgnoreCase(respMimeHint)
            || (DOC_EXT.matcher(lastOrEmpty(rawSegs)).matches() && rpcAction.isEmpty() && "GET".equals(m));
        if (isDocument && "GET".equals(m)) {
            String pagePath = template;
            return new Naming(m, template, "page" + pascal(joinCamel(literals.isEmpty() ? List.of("home") : literals)),
                "Tải trang " + pagePath, Category.PAGE, lastOrEmpty(literals), placeholders);
        }

        if (!rpcAction.isEmpty()) {
            String opId = toCamel(rpcAction);
            String host = literals.isEmpty() ? "" : literals.get(literals.size() - 1);
            Category cat = "GET".equals(m) && !isMutatingVerb(opId) ? Category.READ_LIST : Category.RPC;
            String vi = "Gọi thao tác '" + rpcAction + "'" + (host.isEmpty() ? "" : " (" + host + ")");
            return new Naming(m, template, opId, vi, cat, host, placeholders);
        }

        String last = lastOrEmpty(literals);
        String lastLow = last.toLowerCase(Locale.ROOT);
        String lastNorm = lastLow.replace('_', '-');

        // 4. RPC camelCase endpoint (/api/getUserInfo, /svc/order.create, /UserService/CreateUser)
        if (!lastIsParam && !last.isEmpty()) {
            String camelLast = toCamel(last.replace('.', '_'));
            if (CAMEL_VERB_PREFIX.matcher(camelLast).matches() && hasInnerCapitalOrSeparator(last)) {
                Category cat = categoryForVerb(firstWord(camelLast), m);
                return new Naming(m, template, camelLast, humanizeRpc(camelLast), cat,
                    literals.size() >= 2 ? literals.get(literals.size() - 2) : last, placeholders);
            }
        }

        // 5. Auth endpoints
        if (!last.isEmpty() && (AUTH_VERBS.contains(lastNorm) || (literals.size() >= 2
            && AUTH_VERBS.contains(literals.get(literals.size() - 2).toLowerCase(Locale.ROOT)) && !lastIsParam))) {
            String verb = AUTH_VERBS.contains(lastNorm) ? lastNorm : literals.get(literals.size() - 2).toLowerCase(Locale.ROOT);
            String opId = toCamel(literals.size() >= 2 && !AUTH_VERBS.contains(lastNorm)
                ? (verb + "-" + last) : (literals.size() >= 2 ? literals.get(literals.size() - 2) + "-" + last : last));
            if (literals.size() >= 2 && NOISE_PREFIX.contains(literals.get(literals.size() - 2).toLowerCase(Locale.ROOT))) {
                opId = toCamel(last);
            }
            String vi = VERB_VI.getOrDefault(lastNorm.replace("-", ""), VERB_VI.getOrDefault(lastNorm, ""));
            if (vi.isEmpty()) {
                vi = "Xác thực: " + String.join("/", literals);
            }
            return new Naming(m, template, opId, vi, Category.AUTH, verb, placeholders);
        }

        // 6. Action / sub-resource verb at the end: POST /orders/{orderId}/cancel
        boolean lastIsVerb = !lastIsParam && literals.size() >= 1 && isActionVerb(lastNorm)
            && !(literals.size() == 1 && "GET".equals(m) && !SEARCH_WORDS.contains(lastNorm) && !EXPORT_WORDS.contains(lastNorm)
                 && !VERB_VI.containsKey(lastNorm));
        if (lastIsVerb) {
            List<String> resourceChain = literals.subList(0, literals.size() - 1);
            String verbCamel = toCamel(last);
            String resPascal = pascal(joinCamelSingular(resourceChain, resourceChain.size() > 0
                && literalFollowedByParam.size() >= resourceChain.size()
                && literalFollowedByParam.get(resourceChain.size() - 1)));
            String opId = verbCamel + resPascal;
            String verbVi = VERB_VI.getOrDefault(lastNorm, VERB_VI.getOrDefault(lastNorm.replace("-", ""), "Thực hiện '" + last + "'"));
            String resVi = resourceChain.isEmpty() ? "" : " " + displayResource(resourceChain);
            Category cat;
            if (SEARCH_WORDS.contains(lastNorm)) {
                cat = Category.SEARCH;
            } else if (EXPORT_WORDS.contains(lastNorm)) {
                cat = Category.EXPORT;
            } else if (UPLOAD_WORDS.contains(lastNorm) && !"GET".equals(m)) {
                cat = Category.UPLOAD;
            } else if ("GET".equals(m) || "HEAD".equals(m)) {
                cat = Category.READ_ONE;
            } else {
                cat = Category.ACTION;
            }
            return new Naming(m, template, opId, (verbVi + resVi).trim(), cat, lastOrEmpty(resourceChain), placeholders);
        }

        // 7. Plain REST CRUD
        boolean selfResource = SELF_WORDS.contains(lastLow);
        boolean item = lastIsParam || selfResource;
        List<String> chain = literals;
        String resPlural = pascal(joinCamelSingular(chain, false));
        String resSingular = pascal(joinCamelSingular(chain, true));
        String resVi = chain.isEmpty() ? "gốc /" : displayResource(chain);
        String opId;
        String vi;
        Category cat;
        boolean multipart = reqContentType != null && reqContentType.toLowerCase(Locale.ROOT).contains("multipart");
        switch (m) {
            case "GET":
            case "HEAD":
                if (EXPORT_WORDS.contains(lastNorm)) {
                    opId = "export" + resPlural;
                    vi = "Xuất dữ liệu " + resVi;
                    cat = Category.EXPORT;
                } else if (SEARCH_WORDS.contains(lastNorm)) {
                    opId = "search" + resPlural;
                    vi = "Tìm kiếm " + resVi;
                    cat = Category.SEARCH;
                } else if (item) {
                    opId = "get" + resSingular;
                    vi = selfResource ? "Xem thông tin " + resVi : "Xem chi tiết " + resVi;
                    cat = Category.READ_ONE;
                } else {
                    opId = "list" + resPlural;
                    vi = hasSearchParams(query) ? "Tìm/lọc danh sách " + resVi : "Lấy danh sách " + resVi;
                    cat = hasSearchParams(query) ? Category.SEARCH : Category.READ_LIST;
                }
                break;
            case "POST":
                if (multipart || UPLOAD_WORDS.contains(lastNorm)) {
                    opId = "upload" + resSingular;
                    vi = "Tải lên " + resVi;
                    cat = Category.UPLOAD;
                } else if (item) {
                    opId = "post" + resSingular;
                    vi = "Gửi dữ liệu tới " + resVi;
                    cat = Category.ACTION;
                } else {
                    opId = "create" + resSingular;
                    vi = "Tạo mới " + resVi;
                    cat = Category.CREATE;
                }
                break;
            case "PUT":
                opId = (item ? "update" + resSingular : "replace" + resPlural);
                vi = "Cập nhật " + resVi;
                cat = Category.UPDATE;
                break;
            case "PATCH":
                opId = "patch" + (item ? resSingular : resPlural);
                vi = "Cập nhật một phần " + resVi;
                cat = Category.UPDATE;
                break;
            case "DELETE":
                opId = "delete" + (item ? resSingular : resPlural);
                vi = "Xóa " + resVi;
                cat = Category.DELETE;
                break;
            default:
                opId = m.toLowerCase(Locale.ROOT) + resPlural;
                vi = m + " " + resVi;
                cat = Category.OTHER;
                break;
        }
        if (opId.length() <= 6 && chain.isEmpty()) {
            opId = opId + "Root";
        }
        return new Naming(m, template, opId, vi, cat, lastOrEmpty(chain), placeholders);
    }

    /**
     * Builds the semantic template only (e.g. for dedup keys / Excel spec rows).
     */
    public static String semanticTemplate(String pathWithQuery) {
        List<String> ph = new ArrayList<>();
        List<String> segs = templateSegments(splitSegments(stripToPath(pathWithQuery)), ph);
        return segs.isEmpty() ? "/" : "/" + String.join("/", segs);
    }

    /** True when the segment value looks like a dynamic identifier (id, uuid, hash, ulid, date, email, token). */
    public static boolean isDynamicSegment(String seg) {
        if (seg == null || seg.isEmpty()) {
            return false;
        }
        String s = seg;
        if (NUMERIC.matcher(s).matches() || UUID.matcher(s).matches() || LONG_HEX.matcher(s).matches()
            || ULID.matcher(s).matches() || ISO_DATE.matcher(s).matches() || EMAIL.matcher(s).matches()) {
            return true;
        }
        if (VERSION.matcher(s).matches()) {
            return false;
        }
        int digits = 0;
        int letters = 0;
        int upper = 0;
        int lower = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) {
                digits++;
            } else if (Character.isLetter(c)) {
                letters++;
                if (Character.isUpperCase(c)) {
                    upper++;
                } else {
                    lower++;
                }
            }
        }
        // Business codes such as ORD-2024-000123, INV20240001, SKU_88812
        if (s.length() >= 6 && digits >= 4 && digits * 10 >= s.length() * 4) {
            return true;
        }
        // Opaque random tokens / base64url ids (mixed case + digits, long)
        if (TOKEN_LIKE.matcher(s).matches() && digits >= 2 && upper >= 2 && lower >= 2) {
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ template building

    static List<String> templateSegments(List<String> rawSegs, List<String> placeholdersOut) {
        List<String> out = new ArrayList<>();
        Map<String, Integer> used = new HashMap<>();
        String prevLiteral = "";
        for (String raw : rawSegs) {
            String seg = raw;
            if (PLACEHOLDER.matcher(seg).matches()) {
                String inner = seg.replaceAll("^[{:\\[]|[}\\]]$", "").replace("...", "");
                String name = inner.isEmpty() ? paramNameFor(prevLiteral) : toCamel(inner);
                name = uniquify(name, used);
                out.add("{" + name + "}");
                placeholdersOut.add(name);
                continue;
            }
            if (isDynamicSegment(seg)) {
                String name;
                if (EMAIL.matcher(seg).matches()) {
                    name = "email";
                } else if (ISO_DATE.matcher(seg).matches()) {
                    name = "date";
                } else {
                    name = paramNameFor(prevLiteral);
                }
                name = uniquify(name, used);
                out.add("{" + name + "}");
                placeholdersOut.add(name);
                continue;
            }
            out.add(seg);
            prevLiteral = seg;
        }
        return out;
    }

    private static String uniquify(String name, Map<String, Integer> used) {
        int n = used.merge(name, 1, Integer::sum);
        return n == 1 ? name : name + n;
    }

    public static String paramNameFor(String prevLiteral) {
        if (prevLiteral == null || prevLiteral.isEmpty()) {
            return "id";
        }
        String low = prevLiteral.toLowerCase(Locale.ROOT);
        if (VERSION.matcher(low).matches() || NOISE_PREFIX.contains(low)) {
            return "id";
        }
        String camel = toCamel(singularize(stripExt(prevLiteral)));
        if (camel.isEmpty() || camel.length() > 32) {
            return "id";
        }
        if (camel.endsWith("Id") || camel.equals("id")) {
            return camel;
        }
        return camel + "Id";
    }

    // ------------------------------------------------------------------ helpers

    private static String stripToPath(String pathWithQuery) {
        if (pathWithQuery == null) {
            return "/";
        }
        String p = pathWithQuery.trim();
        int scheme = p.indexOf("://");
        if (scheme > 0 && scheme < 10) {
            int slash = p.indexOf('/', scheme + 3);
            p = slash >= 0 ? p.substring(slash) : "/";
        }
        int hash = p.indexOf('#');
        if (hash >= 0) {
            p = p.substring(0, hash);
        }
        int q = p.indexOf('?');
        if (q >= 0) {
            p = p.substring(0, q);
        }
        int semi = p.indexOf(';');
        if (semi >= 0) {
            p = p.substring(0, semi); // ;jsessionid=...
        }
        return p.isEmpty() ? "/" : p;
    }

    private static String extractQuery(String pathWithQuery) {
        if (pathWithQuery == null) {
            return "";
        }
        int q = pathWithQuery.indexOf('?');
        if (q < 0) {
            return "";
        }
        String s = pathWithQuery.substring(q + 1);
        int hash = s.indexOf('#');
        return hash >= 0 ? s.substring(0, hash) : s;
    }

    private static List<String> splitSegments(String path) {
        List<String> segs = new ArrayList<>();
        for (String s : path.split("/")) {
            if (!s.isEmpty()) {
                segs.add(urlDecodeLite(s));
            }
        }
        return segs;
    }

    private static String urlDecodeLite(String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        try {
            return java.net.URLDecoder.decode(s.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return s;
        }
    }

    /** Function name carried in the query (?action= / ?cmd= / ?op= ...), or "". */
    public static String rpcAction(String pathWithQuery) {
        return findRpcAction(extractQuery(pathWithQuery));
    }

    /** Value of one query parameter (case-insensitive name), or "". */
    public static String queryParam(String pathWithQuery, String name) {
        String q = extractQuery(pathWithQuery);
        if (q.isEmpty() || name == null) {
            return "";
        }
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (k.equalsIgnoreCase(name.trim())) {
                return eq >= 0 ? urlDecodeLite(pair.substring(eq + 1)) : "";
            }
        }
        return "";
    }

    private static final Set<String> EXTRA_RESERVED = new HashSet<>(List.of(
        "new", "create", "add", "edit", "update", "delete", "remove", "list", "all", "detail", "details", "info",
        "config", "settings", "setting", "admin", "home", "index", "graphql", "page", "pages", "default",
        "latest", "recent", "top", "popular", "count", "summary", "stats", "options", "meta", "metadata",
        "health", "status", "version", "manifest", "public", "private", "batch", "bulk", "tree", "children"));

    /** Words that are functions/resources, never IDs: they must never be auto-merged into a {param}. */
    public static boolean isReservedWord(String seg) {
        if (seg == null || seg.isEmpty()) {
            return true;
        }
        String low = stripExt(seg).toLowerCase(Locale.ROOT);
        String norm = low.replace('_', '-');
        return NOISE_PREFIX.contains(low) || SELF_WORDS.contains(low) || VERSION.matcher(low).matches()
            || VERB_VI.containsKey(norm) || VERB_VI.containsKey(norm.replace("-", "")) || AUTH_VERBS.contains(norm)
            || SEARCH_WORDS.contains(norm) || EXPORT_WORDS.contains(norm) || UPLOAD_WORDS.contains(norm)
            || EXTRA_RESERVED.contains(norm);
    }

    /**
     * True when a literal segment value looks like data rather than a function name: contains a digit,
     * is long, or is a random-looking letter string (very few vowels, e.g. "kdjfhsqz").
     */
    public static boolean looksLikeData(String seg) {
        if (seg == null || seg.isEmpty()) {
            return false;
        }
        if (isDynamicSegment(seg)) {
            return true;
        }
        int digits = 0;
        int letters = 0;
        int vowels = 0;
        for (int i = 0; i < seg.length(); i++) {
            char c = Character.toLowerCase(seg.charAt(i));
            if (Character.isDigit(c)) {
                digits++;
            } else if (Character.isLetter(c)) {
                letters++;
                if ("aeiouy".indexOf(c) >= 0) {
                    vowels++;
                }
            }
        }
        if (digits > 0) {
            return true;
        }
        if (seg.length() >= 16) {
            return true;
        }
        return letters >= 6 && vowels * 5 < letters; // < 20% vowels: random-looking
    }

    private static String findRpcAction(String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = pair.substring(0, eq).toLowerCase(Locale.ROOT);
            String v = urlDecodeLite(pair.substring(eq + 1)).trim();
            if (v.isEmpty() || v.length() > 64 || isDynamicSegment(v)) {
                continue;
            }
            if (k.equals("action") || k.equals("act") || k.equals("cmd") || k.equals("command") || k.equals("op")
                || k.equals("operation") || k.equals("method") || k.equals("do") || k.equals("task")
                || k.equals("func") || k.equals("function") || k.equals("route") || k.equals("r")
                || k.equals("handler") || k.equals("api")) {
                return v;
            }
        }
        return "";
    }

    private static boolean hasSearchParams(String query) {
        if (query == null || query.isEmpty()) {
            return false;
        }
        String low = "&" + query.toLowerCase(Locale.ROOT);
        return low.contains("&q=") || low.contains("&query=") || low.contains("&keyword") || low.contains("&search")
            || low.contains("&filter") || low.contains("&term=") || low.contains("&s=");
    }

    private static boolean isActionVerb(String lowNorm) {
        if (lowNorm.isEmpty()) {
            return false;
        }
        String compact = lowNorm.replace("-", "");
        return VERB_VI.containsKey(lowNorm) || VERB_VI.containsKey(compact)
            || SEARCH_WORDS.contains(lowNorm) || EXPORT_WORDS.contains(lowNorm)
            || (lowNorm.contains("-") && VERB_VI.containsKey(lowNorm.substring(0, lowNorm.indexOf('-'))));
    }

    private static boolean isMutatingVerb(String camel) {
        String w = firstWord(camel).toLowerCase(Locale.ROOT);
        return !(w.equals("get") || w.equals("list") || w.equals("fetch") || w.equals("load") || w.equals("query")
            || w.equals("find") || w.equals("search") || w.equals("count") || w.equals("check")
            || w.equals("preview") || w.equals("export") || w.equals("download") || w.equals("calc")
            || w.equals("calculate") || w.equals("validate"));
    }

    private static Category categoryForVerb(String verb, String method) {
        String v = verb.toLowerCase(Locale.ROOT);
        switch (v) {
            case "get": case "fetch": case "load": case "find": case "query":
                return Category.READ_ONE;
            case "list":
                return Category.READ_LIST;
            case "search":
                return Category.SEARCH;
            case "export": case "download":
                return Category.EXPORT;
            case "create": case "add": case "insert": case "new":
                return Category.CREATE;
            case "update": case "edit": case "modify": case "set": case "save": case "put": case "patch":
                return Category.UPDATE;
            case "delete": case "remove": case "del": case "destroy":
                return Category.DELETE;
            case "login": case "logout": case "register": case "refresh":
                return Category.AUTH;
            case "upload": case "import":
                return Category.UPLOAD;
            default:
                return "GET".equals(method) ? Category.READ_ONE : Category.ACTION;
        }
    }

    private static String humanizeRpc(String camel) {
        String verb = firstWord(camel);
        String rest = camel.substring(verb.length());
        String vVi;
        switch (verb.toLowerCase(Locale.ROOT)) {
            case "get": case "fetch": case "load": case "find": case "query": vVi = "Lấy"; break;
            case "list": vVi = "Lấy danh sách"; break;
            case "create": case "add": case "insert": case "new": vVi = "Tạo mới"; break;
            case "update": case "edit": case "modify": case "set": case "save": case "put": case "patch": vVi = "Cập nhật"; break;
            case "delete": case "remove": case "del": case "destroy": vVi = "Xóa"; break;
            default: vVi = VERB_VI.getOrDefault(verb.toLowerCase(Locale.ROOT), verb); break;
        }
        String words = splitCamelWords(rest);
        return (vVi + (words.isEmpty() ? "" : " " + words)).trim();
    }

    private static String splitCamelWords(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replace('_', ' ').trim();
    }

    private static boolean hasInnerCapitalOrSeparator(String s) {
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isUpperCase(c) || c == '_' || c == '.' || c == '-') {
                return true;
            }
        }
        return false;
    }

    private static String firstWord(String camel) {
        if (camel == null || camel.isEmpty()) {
            return "";
        }
        int i = 1;
        while (i < camel.length() && !Character.isUpperCase(camel.charAt(i))) {
            i++;
        }
        return camel.substring(0, i);
    }

    private static String displayResource(List<String> chain) {
        if (chain.isEmpty()) {
            return "";
        }
        if (chain.size() == 1) {
            return chain.get(0);
        }
        // "items của orders" style keeps the original tokens the tester sees in Burp/DevTools
        List<String> rev = new ArrayList<>(chain);
        Collections.reverse(rev);
        return String.join(" của ", rev.subList(0, Math.min(3, rev.size())));
    }

    private static String stripExt(String seg) {
        java.util.regex.Matcher fm = FILE_EXT.matcher(seg);
        return fm.matches() ? fm.group(1) : seg;
    }

    private static String lastOrEmpty(List<String> list) {
        return list == null || list.isEmpty() ? "" : list.get(list.size() - 1);
    }

    private static String joinCamel(List<String> chain) {
        StringBuilder sb = new StringBuilder();
        for (String c : chain) {
            sb.append(pascal(toCamel(c)));
        }
        return sb.toString();
    }

    /** Joins resource chain singularizing every element except possibly the last (when it is a collection). */
    private static String joinCamelSingular(List<String> chain, boolean singularLast) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chain.size(); i++) {
            String c = chain.get(i);
            boolean isLast = i == chain.size() - 1;
            String word = (!isLast || singularLast) ? singularize(c) : c;
            sb.append(pascal(toCamel(word)));
        }
        return sb.toString();
    }

    static String singularize(String word) {
        if (word == null) {
            return "";
        }
        String w = word;
        String low = w.toLowerCase(Locale.ROOT);
        if (low.length() <= 3 || low.endsWith("ss") || low.endsWith("us") || low.endsWith("is")
            || low.endsWith("news") || low.endsWith("data") || low.endsWith("status")) {
            return w;
        }
        if (low.endsWith("ies") && low.length() > 4) {
            return w.substring(0, w.length() - 3) + "y";
        }
        if (low.endsWith("sses") || low.endsWith("xes") || low.endsWith("ches") || low.endsWith("shes")
            || low.endsWith("zes")) {
            return w.substring(0, w.length() - 2);
        }
        if (low.endsWith("s")) {
            return w.substring(0, w.length() - 1);
        }
        return w;
    }

    /** kebab/snake/dot/space -> camelCase, preserving inner capitals (getUserInfo stays getUserInfo). */
    public static String toCamel(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean upperNext = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isLetterOrDigit(c) && c < 0x80) {
                if (sb.length() == 0) {
                    if (Character.isDigit(c)) {
                        sb.append('n');
                    }
                    sb.append(Character.toLowerCase(c));
                } else if (upperNext) {
                    sb.append(Character.toUpperCase(c));
                } else {
                    sb.append(c);
                }
                upperNext = false;
            } else {
                upperNext = sb.length() > 0;
            }
        }
        // ALLCAPS words (USERS) -> users
        String s = sb.toString();
        if (s.length() > 1 && s.substring(1).equals(s.substring(1).toUpperCase(Locale.ROOT))
            && s.chars().anyMatch(Character::isLetter)) {
            s = s.toLowerCase(Locale.ROOT);
        }
        return s;
    }

    private static String lowerFirst(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String pascal(String camel) {
        if (camel == null || camel.isEmpty()) {
            return "";
        }
        return Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
    }
}
