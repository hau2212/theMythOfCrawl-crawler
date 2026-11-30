package com.mythofcrawl.crawler.excel;

import com.mythofcrawl.crawler.core.naming.ApiCatalog;
import com.mythofcrawl.crawler.core.naming.ApiNamer;
import com.mythofcrawl.crawler.model.ActionGroup;
import com.mythofcrawl.crawler.model.ActionGroupStore;
import com.mythofcrawl.crawler.model.ActionStep;
import com.mythofcrawl.crawler.model.ApiCall;
import com.mythofcrawl.crawler.model.AuditNote;
import com.mythofcrawl.crawler.model.CapturedApiEntry;
import com.mythofcrawl.crawler.model.PathNamer;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Builds the multi-sheet "API Inventory" workbook (.xlsx) from crawl results, designed for crawls where
 * no reference Excel checklist is provided.
 *
 * <ol>
 *   <li><b>API Inventory</b> - one row per unique API (stable code A0001...), with operationId, Vietnamese
 *       name, CRUD type, template, params, statuses and the UI path to find it again. Its first three
 *       columns are {@code STT | Method | Endpoint}, so the very same file can be re-imported as the target
 *       Excel for the next crawl (coverage tracking with {placeholder} templates).</li>
 *   <li><b>Theo thao tác UI</b> - every UI action group with its API calls in chronological order
 *       (action first, then cascade calls) and the reproduction steps.</li>
 *   <li><b>Action (ghi-xóa)</b> - every state-changing call, whether it was held at Proxy, and the cascade
 *       APIs that should be pushed together with it to Logger++.</li>
 *   <li><b>API JS chưa gọi</b> - endpoints present in JS bundles but never triggered (coverage gap).</li>
 *   <li><b>Đối chiếu Excel gốc</b> - only when a reference checklist was loaded.</li>
 *   <li><b>Tổng quan</b> - summary counters.</li>
 * </ol>
 */
public final class ApiInventoryExporter {

    private ApiInventoryExporter() {
    }

    /** Aggregated data for one inventory code. */
    private static final class Agg {
        final ApiCatalog.Entry entry;
        final List<ApiCall> calls = new ArrayList<>();

        Agg(ApiCatalog.Entry entry) {
            this.entry = entry;
        }
    }

    /** Which APIs to keep when several crawl accounts are selected. */
    public enum FilterMode {
        ALL("Tất cả API (gộp mọi tài khoản đã chọn)"),
        IN_ALL("Chỉ API mà MỌI tài khoản đã chọn đều gọi được"),
        ONLY_FIRST("Chỉ API riêng của tài khoản đầu tiên (các tài khoản khác không có)"),
        DIFFERENT("Chỉ API có khác biệt giữa các tài khoản (thiếu ở 1 bên hoặc khác status)");

        public final String label;

        FilterMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** Row order of the "Danh sách API" sheet. */
    public enum SortMode {
        CODE("Theo mã API (A0001, A0002...)"),
        ENDPOINT("Theo Endpoint (A-Z)"),
        CATEGORY("Theo loại (Đọc / Tạo / Sửa / Xóa...)"),
        ACCOUNT_COUNT("Theo số tài khoản gọi được (nhiều trước)"),
        FIRST_ACCOUNT_FIRST("API của tài khoản đầu tiên lên trước");

        public final String label;

        SortMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** Export choices from the "Xuất Excel danh sách API" dialog. */
    public static final class Options {
        /** Selected crawl accounts in display order; empty = every account found (and untagged calls). */
        public final List<String> accounts = new ArrayList<>();
        public FilterMode filter = FilterMode.ALL;
        public SortMode sort = SortMode.CODE;
        /** Only write the counting sheets ("Đếm số lượng" + "Tổng quan"). */
        public boolean countOnly = false;
        /** Whether the "Thử quyền chéo" sheet should be written. */
        public boolean includeCrossResults = true;
        /** Cross-account test results to include as a sheet (may be empty). */
        public List<com.mythofcrawl.crawler.model.CrossRoleResult> crossResults = new ArrayList<>();
    }

    /** Label used for calls captured while no crawl account was active. */
    public static final String NO_ACCOUNT = "(không gắn tài khoản)";

    public static void export(File file, ActionGroupStore store, ExcelSpecMatcher matcher) throws Exception {
        build(store, matcher, new Options()).write(file);
    }

    public static void export(File file, ActionGroupStore store, ExcelSpecMatcher matcher, Options opt) throws Exception {
        build(store, matcher, opt != null ? opt : new Options()).write(file);
    }

    public static XlsxWriter build(ActionGroupStore store, ExcelSpecMatcher matcher) {
        return build(store, matcher, new Options());
    }

    /** Every crawl-account label present in the captured data (untagged calls appear as {@link #NO_ACCOUNT}). */
    public static List<String> accountsIn(ActionGroupStore store) {
        Set<String> out = new LinkedHashSet<>();
        for (ActionGroup g : store.snapshotGroups()) {
            for (ApiCall c : g.getCalls()) {
                if (!c.capture.isStaticFile()) {
                    out.add(accountOf(c));
                }
            }
        }
        return new ArrayList<>(out);
    }

    static String accountOf(ApiCall c) {
        String id = c.capture.getIdentityLabel();
        return id == null || id.isEmpty() ? NO_ACCOUNT : id;
    }

    public static XlsxWriter build(ActionGroupStore store, ExcelSpecMatcher matcher, Options opt) {
        ApiCatalog catalog = store.getCatalog();
        List<ActionGroup> groups = store.snapshotGroups();
        List<String> accounts = opt.accounts.isEmpty() ? accountsIn(store) : new ArrayList<>(opt.accounts);
        Set<String> accountSet = new LinkedHashSet<>(accounts);

        // ---- aggregate calls by inventory code (only codes observed in the current session)
        Map<String, Agg> byCode = new LinkedHashMap<>();
        for (ApiCatalog.Entry e : catalog.snapshotEntries()) {
            byCode.put(e.code, new Agg(e));
        }
        Map<Long, List<ApiCall>> cascadeChildren = new LinkedHashMap<>();
        for (ActionGroup g : groups) {
            for (ApiCall c : g.getCalls()) {
                if (c.capture.isStaticFile() || !accountSet.contains(accountOf(c))) {
                    continue;
                }
                Agg a = byCode.get(c.getApiCode());
                if (a != null) {
                    a.calls.add(c);
                }
                if (c.getCausedByCallUid() > 0) {
                    cascadeChildren.computeIfAbsent(c.getCausedByCallUid(), k -> new ArrayList<>()).add(c);
                }
            }
        }
        byCode.values().removeIf(a -> a.calls.isEmpty());
        byCode.values().removeIf(a -> !passesFilter(a, accounts, opt.filter));
        List<Agg> ordered = sortAggs(new ArrayList<>(byCode.values()), accounts, opt.sort);

        XlsxWriter wb = new XlsxWriter();
        if (!opt.countOnly) {
            writeInventorySheet(wb, ordered, accounts);
            if (accounts.size() > 1) {
                writeAccountCompareSheet(wb, ordered, accounts);
            }
            writeByUiSheet(wb, groups, accountSet);
            writeActionSheet(wb, groups, cascadeChildren, accountSet);
            writeGapSheet(wb, catalog);
            writeFilesSheet(wb, groups);
            if (opt.includeCrossResults && opt.crossResults != null && !opt.crossResults.isEmpty()) {
                writeCrossRoleSheet(wb, opt.crossResults);
            }
            if (matcher != null && matcher.isLoaded()) {
                writeExcelCompareSheet(wb, matcher);
            }
        }
        writeCountSheet(wb, ordered, accounts);
        writeSummarySheet(wb, byCode, groups, catalog, matcher, opt);
        return wb;
    }

    /** account -> statuses seen ("200", "GIỮ") for one API. */
    private static Map<String, Set<String>> statusesByAccount(Agg a) {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (ApiCall c : a.calls) {
            m.computeIfAbsent(accountOf(c), k -> new TreeSet<>())
                .add(c.isHeld() ? "GIỮ" : String.valueOf(c.capture.statusCode));
        }
        return m;
    }

    private static boolean passesFilter(Agg a, List<String> accounts, FilterMode mode) {
        if (mode == FilterMode.ALL || accounts.isEmpty()) {
            return true;
        }
        Map<String, Set<String>> by = statusesByAccount(a);
        switch (mode) {
            case IN_ALL:
                for (String acc : accounts) {
                    if (!reached(by.get(acc))) {
                        return false;
                    }
                }
                return true;
            case ONLY_FIRST: {
                if (!reached(by.get(accounts.get(0)))) {
                    return false;
                }
                for (int i = 1; i < accounts.size(); i++) {
                    if (reached(by.get(accounts.get(i)))) {
                        return false;
                    }
                }
                return true;
            }
            case DIFFERENT: {
                String ref = null;
                for (String acc : accounts) {
                    Set<String> st = by.get(acc);
                    String sig = st == null ? "-" : String.join(",", st);
                    if (ref == null) {
                        ref = sig;
                    } else if (!ref.equals(sig)) {
                        return true;
                    }
                }
                return false;
            }
            default:
                return true;
        }
    }

    /** "Gọi được" = at least one 2xx/3xx answer (or held, which means the UI exposed it). */
    private static boolean reached(Set<String> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return false;
        }
        for (String st : statuses) {
            if ("GIỮ".equals(st)) {
                return true;
            }
            try {
                int v = Integer.parseInt(st);
                if (v >= 200 && v < 400) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return false;
    }

    private static List<Agg> sortAggs(List<Agg> list, List<String> accounts, SortMode mode) {
        java.util.Comparator<Agg> byCode = java.util.Comparator.comparingInt(a -> a.entry.seq);
        switch (mode) {
            case ENDPOINT:
                list.sort(java.util.Comparator.comparing((Agg a) -> a.entry.template.toLowerCase())
                    .thenComparing(a -> a.entry.method).thenComparing(byCode));
                break;
            case CATEGORY:
                list.sort(java.util.Comparator.comparingInt((Agg a) -> a.entry.category.ordinal()).thenComparing(byCode));
                break;
            case ACCOUNT_COUNT:
                list.sort(java.util.Comparator.comparingInt((Agg a) -> -reachedCount(a, accounts)).thenComparing(byCode));
                break;
            case FIRST_ACCOUNT_FIRST: {
                String first = accounts.isEmpty() ? "" : accounts.get(0);
                list.sort(java.util.Comparator.comparingInt((Agg a) -> reached(statusesByAccount(a).get(first)) ? 0 : 1)
                    .thenComparing(byCode));
                break;
            }
            default:
                list.sort(byCode);
        }
        return list;
    }

    private static int reachedCount(Agg a, List<String> accounts) {
        Map<String, Set<String>> by = statusesByAccount(a);
        int n = 0;
        for (String acc : accounts) {
            if (reached(by.get(acc))) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ sheet 1

    private static void writeInventorySheet(XlsxWriter wb, List<Agg> rows, List<String> accounts) {
        XlsxWriter.Sheet s = wb.addSheet("Danh sách API");
        s.column("STT", 6).column("Method", 9).column("Endpoint", 48)
            .column("Mã API", 8).column("operationId", 26).column("Tên API (VN)", 34)
            .column("Tên theo thao tác (copy làm tên)", 70).column("Loại", 16)
            .column("Host", 22).column("URL mẫu", 50).column("Tham số", 34).column("Content-Type", 22)
            .column("HTTP status đã thấy", 16).column("Số lần gọi", 9).column("Thật / Giữ", 14)
            .column("Vị trí trên giao diện", 60).column("Các bước tái hiện (làm theo trên web)", 70)
            .column("Trang chứa", 40).column("Chạy theo sau thao tác", 24).column("NOTE", 50).column("Số nhánh UI", 9)
            .column("Số tài khoản gọi được", 10);
        for (String acc : accounts) {
            s.column("TK: " + acc, 14);
        }
        s.wrapByDefault();
        int stt = 0;
        for (Agg a : rows) {
            stt++;
            ApiCatalog.Entry e = a.entry;
            Set<Integer> statuses = new TreeSet<>();
            int real = 0;
            int held = 0;
            Set<String> heldModes = new LinkedHashSet<>();
            Set<String> uiPaths = new LinkedHashSet<>();
            Set<String> notes = new LinkedHashSet<>();
            Set<String> causedBy = new LinkedHashSet<>();
            Set<String> params = new LinkedHashSet<>();
            int hits = 0;
            ApiCall first = a.calls.get(0);
            for (ApiCall c : a.calls) {
                hits += c.getHits();
                if (c.isHeld()) {
                    held++;
                    heldModes.add(c.capture.holdMode);
                } else {
                    real++;
                    if (c.capture.statusCode > 0) {
                        statuses.add(c.capture.statusCode);
                    }
                }
                uiPaths.add(c.groupPath);
                params.addAll(c.capture.paramKeys);
                if (!c.getCausedByLabel().isEmpty()) {
                    causedBy.add(c.getCausedByLabel());
                }
                for (AuditNote n : c.getNotes()) {
                    if (n.type != AuditNote.Type.CASCADE && n.type != AuditNote.Type.HELD_ACTION) {
                        notes.add(n.shortText());
                    }
                }
            }
            String realHeld = held == 0 ? "Đã gửi thật" : (real == 0 ? "Chỉ bị giữ lại (chưa gửi)"
                : "Có cả gửi thật và bị giữ");
            XlsxWriter.Style rowStyle = XlsxWriter.Style.WRAP;
            if (real == 0) {
                rowStyle = XlsxWriter.Style.WARN;
            } else if (!statuses.isEmpty() && statuses.stream().allMatch(st -> st >= 400)) {
                rowStyle = XlsxWriter.Style.DANGER;
            } else if (e.category.stateChanging) {
                rowStyle = XlsxWriter.Style.INFO;
            }
            List<Object> row = new ArrayList<>();
            row.add(stt);
            row.add(e.method);
            row.add(XlsxWriter.cell(e.template, XlsxWriter.Style.MONO));
            row.add(XlsxWriter.cell(e.code, rowStyle));
            row.add(e.operationId);
            row.add(XlsxWriter.cell(e.nameVi, rowStyle));
            row.add(bestExample(a.calls).getActionName());
            row.add(e.category.labelVi);
            row.add(e.host);
            row.add(first.capture.fullUrl);
            row.add(String.join(", ", params));
            row.add(first.capture.requestContentType);
            row.add(statuses.isEmpty() ? (held > 0 ? "GIỮ" : "-") : joinInts(statuses));
            row.add(hits);
            row.add(XlsxWriter.cell(realHeld, held > 0 ? XlsxWriter.Style.WARN : XlsxWriter.Style.WRAP));
            Set<String> human = new LinkedHashSet<>();
            for (String p : uiPaths) {
                human.add(com.mythofcrawl.crawler.model.UiSteps.humanLocation(p));
            }
            row.add(String.join("\n", limit(human, 6)));
            row.add(com.mythofcrawl.crawler.model.UiSteps.reproduce(bestExample(a.calls)));
            row.add(firstNonEmpty(e.getSamplePageUrl(), pageOf(first.groupPath)));
            row.add(String.join(", ", causedBy));
            row.add(String.join("\n", limit(notes, 6)));
            row.add(uiPaths.size());
            Map<String, Set<String>> byAcc = statusesByAccount(a);
            row.add(reachedCount(a, accounts));
            for (String acc : accounts) {
                Set<String> st = byAcc.get(acc);
                row.add(XlsxWriter.cell(st == null ? "-" : String.join(", ", st), accountStyle(st)));
            }
            s.row(row);
        }
    }

    // ------------------------------------------------------------------ sheet 2

    private static void writeByUiSheet(XlsxWriter wb, List<ActionGroup> groups, Set<String> accountSet) {
        XlsxWriter.Sheet s = wb.addSheet("Theo từng thao tác");
        s.column("Nhóm", 7).column("Đường dẫn UI", 60).column("Loại thao tác", 14).column("Nhãn", 24)
            .column("Thứ tự", 7).column("Mã API", 8).column("Tên API", 40).column("Method", 9)
            .column("Path thực tế", 50).column("HTTP", 12).column("Chạy theo sau thao tác", 24).column("Hits", 6)
            .column("NOTE", 44).column("Các bước tái hiện (làm theo trên web)", 70).column("Tài khoản", 20)
            .column("Vị trí trên giao diện", 50).column("Tên theo thao tác (copy làm tên)", 70);
        s.wrapByDefault();
        for (ActionGroup g : groups) {
            List<ApiCall> calls = new ArrayList<>(g.getCalls());
            calls.removeIf(c -> c.capture.isStaticFile() || !accountSet.contains(accountOf(c)));
            calls.sort((x, y) -> Integer.compare(x.getOrderInGroup(), y.getOrderInGroup()));
            boolean firstRow = true;
            for (ApiCall c : calls) {
                CapturedApiEntry cap = c.capture;
                List<Object> row = new ArrayList<>();
                row.add("G" + g.id);
                row.add(g.actionPath);
                row.add(g.kind);
                row.add(g.label);
                row.add(c.getOrderInGroup());
                row.add(c.getApiCode());
                row.add(c.getOperationId() + " - " + c.getApiNameVi());
                row.add(cap.method);
                row.add(XlsxWriter.cell(c.displayPath(), XlsxWriter.Style.MONO));
                row.add(XlsxWriter.cell(cap.statusLabel(), statusStyle(c)));
                row.add(c.getCausedByLabel());
                row.add(c.getHits());
                row.add(c.notesSummary());
                row.add(firstRow ? com.mythofcrawl.crawler.model.UiSteps.reproduce(c) : "");
                row.add(accountOf(c));
                row.add(firstRow ? com.mythofcrawl.crawler.model.UiSteps.humanLocation(g.actionPath) : "");
                row.add(c.getActionName());
                s.row(row);
                firstRow = false;
            }
        }
    }

    // ------------------------------------------------------------------ sheet 3

    private static void writeActionSheet(XlsxWriter wb, List<ActionGroup> groups, Map<Long, List<ApiCall>> children,
                                         Set<String> accountSet) {
        XlsxWriter.Sheet s = wb.addSheet("API thêm-sửa-xóa");
        s.column("Mã API", 8).column("Tên API", 40).column("Loại", 16).column("Method", 9).column("Path", 50)
            .column("Trạng thái lúc crawl", 22).column("API chạy theo sau (đẩy kèm, đúng thứ tự)", 60)
            .column("Tham số body", 36).column("Vị trí trên giao diện", 60).column("Hướng dẫn đẩy Logger++", 56)
            .column("Tài khoản", 20).column("Các bước tái hiện (làm theo trên web)", 70);
        s.wrapByDefault();
        for (ActionGroup g : groups) {
            for (ApiCall c : g.getCalls()) {
                if (!c.isStateChanging() || c.capture.isStaticFile() || !accountSet.contains(accountOf(c))) {
                    continue;
                }
                List<String> cascade = new ArrayList<>();
                for (ApiCall child : children.getOrDefault(c.callUid, List.of())) {
                    cascade.add(child.getOrderInGroup() + ". " + child.getApiCode() + " " + child.capture.method + " "
                        + child.displayPath() + " [" + child.capture.statusLabel() + "]");
                }
                String guide = c.isHeld()
                    ? "Chưa gửi server lúc crawl. Tab 'Đẩy Logger++' > Actions > 'Nạp API thêm-sửa-xóa + API chạy theo sau', "
                        + "duyệt rồi Đẩy để lấy HTTP status thật (kiểm tra cột Kết quả = OK 2xx)."
                    : "Đã gửi thật lúc crawl (HTTP " + c.capture.statusCode + "). Đẩy lại sẽ thực hiện thao tác thêm 1 lần.";
                s.row(
                    XlsxWriter.cell(c.getApiCode(), c.isHeld() ? XlsxWriter.Style.WARN : XlsxWriter.Style.INFO),
                    c.getOperationId() + " - " + c.getApiNameVi(),
                    c.getCategory().labelVi,
                    c.capture.method,
                    XlsxWriter.cell(c.displayPath(), XlsxWriter.Style.MONO),
                    XlsxWriter.cell(c.capture.statusLabel(), statusStyle(c)),
                    String.join("\n", cascade),
                    c.capture.paramSignature(),
                    com.mythofcrawl.crawler.model.UiSteps.humanLocation(g.actionPath),
                    guide,
                    accountOf(c),
                    com.mythofcrawl.crawler.model.UiSteps.reproduce(c));
            }
        }
    }

    // ------------------------------------------------------------------ sheet 4

    private static void writeGapSheet(XlsxWriter wb, ApiCatalog catalog) {
        XlsxWriter.Sheet s = wb.addSheet("Chưa bấm tới");
        s.column("Method", 9).column("Endpoint (template)", 56).column("Nguồn", 36).column("Gợi ý", 70);
        s.wrapByDefault();
        for (ApiCatalog.Hint h : catalog.unobservedHints()) {
            String hint = h.method.isEmpty() || "GET".equals(h.method)
                ? "Tìm màn hình/nút gọi API này (tìm theo từ khóa resource trong Cây), hoặc bật Deep Crawl để tự mở route."
                : "API ghi/xóa: tìm form/nút tương ứng trên UI và thao tác thủ công ở chế độ Capture (Giữ ở Proxy).";
            s.row(h.method.isEmpty() ? "?" : h.method, XlsxWriter.cell(h.template, XlsxWriter.Style.MONO), h.source, hint);
        }
    }

    // ------------------------------------------------------------------ sheet 5

    private static void writeExcelCompareSheet(XlsxWriter wb, ExcelSpecMatcher matcher) {
        XlsxWriter.Sheet s = wb.addSheet("So với Excel gốc");
        s.column("STT", 7).column("Method", 9).column("Path (Excel)", 50).column("Trạng thái", 12)
            .column("Đường dẫn UI", 60).column("HTTP", 8).column("URL bắt được", 50).column("NOTE", 40);
        s.wrapByDefault();
        for (ApiSpecEntry entry : matcher.getEntries()) {
            CapturedApiEntry p = entry.getPrimaryCapture();
            s.row(entry.stt, entry.displayMethod, XlsxWriter.cell(entry.rawSpecPath, XlsxWriter.Style.MONO),
                XlsxWriter.cell(p != null ? "MATCHED" : "MISSING", p != null ? XlsxWriter.Style.OK : XlsxWriter.Style.DANGER),
                p != null ? p.actionPath : "", p != null ? String.valueOf(p.statusCode) : "",
                p != null ? p.fullUrl : "", entry.getNotesSummary());
        }
    }

    // ------------------------------------------------------------------ sheet 6

    private static void writeSummarySheet(XlsxWriter wb, Map<String, Agg> byCode, List<ActionGroup> groups,
                                          ApiCatalog catalog, ExcelSpecMatcher matcher, Options opt) {
        XlsxWriter.Sheet s = wb.addSheet("Tổng quan");
        s.column("Chỉ số", 46).column("Giá trị", 18).column("Ghi chú", 70);
        int totalCalls = 0;
        int heldCalls = 0;
        int actionApis = 0;
        int errApis = 0;
        Map<String, Integer> byCategory = new LinkedHashMap<>();
        for (ActionGroup g : groups) {
            for (ApiCall c : g.getCalls()) {
                totalCalls++;
                if (c.isHeld()) {
                    heldCalls++;
                }
            }
        }
        for (Agg a : byCode.values()) {
            byCategory.merge(a.entry.category.labelVi, 1, Integer::sum);
            if (a.entry.category.stateChanging || !"GET".equals(a.entry.method)) {
                actionApis++;
            }
            boolean allErr = true;
            boolean anyReal = false;
            for (ApiCall c : a.calls) {
                if (!c.isHeld()) {
                    anyReal = true;
                    if (c.capture.statusCode < 400) {
                        allErr = false;
                    }
                }
            }
            if (anyReal && allErr) {
                errApis++;
            }
        }
        s.row("Thời điểm xuất", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()), "");
        s.row("Tài khoản đã chọn", opt.accounts.isEmpty() ? "Tất cả" : String.join(" | ", opt.accounts),
            "Lọc: " + opt.filter.label + " | Sắp xếp: " + opt.sort.label);
        s.row("API duy nhất (theo Method + Endpoint template)", byCode.size(),
            "Sheet 'Danh sách API'. Có thể nạp lại file này làm Excel chuẩn cho lần crawl sau (cột STT/Method/Endpoint).");
        s.row("Nhóm thao tác UI", groups.size(), "Sheet 'Theo từng thao tác'");
        s.row("Tổng lời gọi đã ghi nhận", totalCalls, "");
        s.row("API thêm/sửa/xóa (thao tác)", actionApis, "Sheet 'API thêm-sửa-xóa'");
        s.row(XlsxWriter.cell("Lời gọi bị GIỮ LẠI lúc crawl (chưa gửi server)", XlsxWriter.Style.WARN), heldCalls,
            "Đẩy qua Logger++ (Actions > Nạp API thêm-sửa-xóa + API chạy theo sau) để lấy HTTP status thật");
        s.row(XlsxWriter.cell("API chỉ trả lỗi (>= 400)", XlsxWriter.Style.DANGER), errApis, "Kiểm tra quyền/phiên/tham số");
        s.row("API có trong code web nhưng chưa bấm tới", catalog.unobservedHints().size(), "Sheet 'Chưa bấm tới'");
        s.row("Quy tắc tự gộp ID đã học", catalog.learnedRuleCount(), "Đoạn path ngẫu nhiên đã gộp thành {tham số}");
        for (Map.Entry<String, Integer> e : byCategory.entrySet()) {
            s.row("  Loại: " + e.getKey(), e.getValue(), "");
        }
        if (matcher != null && matcher.isLoaded()) {
            ExcelSpecMatcher.CoverageStats cs = matcher.getCoverageStats();
            s.row("Excel gốc: đã khớp / tổng", cs.matched + " / " + cs.total, "Sheet 'So với Excel gốc'");
        }
    }

    // ------------------------------------------------------------------ per-account sheets

    private static void writeAccountCompareSheet(XlsxWriter wb, List<Agg> rows, List<String> accounts) {
        XlsxWriter.Sheet s = wb.addSheet("So sánh tài khoản");
        s.column("Mã API", 8).column("Method", 9).column("Endpoint", 46).column("Tên API", 34)
            .column("Khác biệt", 40);
        for (String acc : accounts) {
            s.column("TK: " + acc, 14);
        }
        s.wrapByDefault();
        for (Agg a : rows) {
            Map<String, Set<String>> by = statusesByAccount(a);
            List<String> have = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            Set<String> sigs = new LinkedHashSet<>();
            for (String acc : accounts) {
                Set<String> st = by.get(acc);
                if (reached(st)) {
                    have.add(acc);
                } else {
                    missing.add(acc);
                }
                sigs.add(st == null ? "-" : String.join(",", st));
            }
            if (sigs.size() <= 1) {
                continue; // identical for every account
            }
            String diff;
            if (have.isEmpty()) {
                diff = "Không tài khoản nào gọi được (" + String.join(" / ", sigs) + ")";
            } else if (!missing.isEmpty()) {
                diff = "Chỉ có ở: " + String.join(", ", have) + " | Thiếu/bị chặn ở: " + String.join(", ", missing);
            } else {
                diff = "Cùng gọi được nhưng khác HTTP status";
            }
            List<Object> row = new ArrayList<>();
            row.add(a.entry.code);
            row.add(a.entry.method);
            row.add(XlsxWriter.cell(a.entry.template, XlsxWriter.Style.MONO));
            row.add(a.entry.nameVi);
            row.add(XlsxWriter.cell(diff, missing.isEmpty() ? XlsxWriter.Style.INFO : XlsxWriter.Style.WARN));
            for (String acc : accounts) {
                Set<String> st = by.get(acc);
                row.add(XlsxWriter.cell(st == null ? "-" : String.join(", ", st), accountStyle(st)));
            }
            s.row(row);
        }
    }

    private static void writeCountSheet(XlsxWriter wb, List<Agg> rows, List<String> accounts) {
        XlsxWriter.Sheet s = wb.addSheet("Đếm số lượng");
        s.column("Loại API", 26);
        for (String acc : accounts) {
            s.column("TK: " + acc, 14);
        }
        s.column("Tổng (API duy nhất)", 14);
        List<ApiNamer.Category> cats = new ArrayList<>();
        for (ApiNamer.Category c : ApiNamer.Category.values()) {
            cats.add(c);
        }
        int[] colTotals = new int[accounts.size()];
        int grand = 0;
        for (ApiNamer.Category cat : cats) {
            int total = 0;
            int[] per = new int[accounts.size()];
            for (Agg a : rows) {
                if (a.entry.category != cat) {
                    continue;
                }
                total++;
                Map<String, Set<String>> by = statusesByAccount(a);
                for (int i = 0; i < accounts.size(); i++) {
                    if (reached(by.get(accounts.get(i)))) {
                        per[i]++;
                    }
                }
            }
            if (total == 0) {
                continue;
            }
            List<Object> row = new ArrayList<>();
            row.add(cat.labelVi);
            for (int i = 0; i < per.length; i++) {
                row.add(per[i]);
                colTotals[i] += per[i];
            }
            row.add(total);
            grand += total;
            s.row(row);
        }
        List<Object> totalRow = new ArrayList<>();
        totalRow.add(XlsxWriter.cell("TỔNG", XlsxWriter.Style.INFO));
        for (int v : colTotals) {
            totalRow.add(XlsxWriter.cell(v, XlsxWriter.Style.INFO));
        }
        totalRow.add(XlsxWriter.cell(grand, XlsxWriter.Style.INFO));
        s.row(totalRow);
        if (accounts.size() > 1) {
            int shared = 0;
            int[] onlyThis = new int[accounts.size()];
            for (Agg a : rows) {
                Map<String, Set<String>> by = statusesByAccount(a);
                int n = 0;
                int last = -1;
                for (int i = 0; i < accounts.size(); i++) {
                    if (reached(by.get(accounts.get(i)))) {
                        n++;
                        last = i;
                    }
                }
                if (n == accounts.size()) {
                    shared++;
                } else if (n == 1) {
                    onlyThis[last]++;
                }
            }
            List<Object> sharedRow = new ArrayList<>();
            sharedRow.add("Mọi tài khoản đều gọi được");
            for (int i = 0; i < accounts.size(); i++) {
                sharedRow.add("");
            }
            sharedRow.add(shared);
            s.row(sharedRow);
            List<Object> onlyRow = new ArrayList<>();
            onlyRow.add("Chỉ riêng tài khoản này gọi được");
            for (int v : onlyThis) {
                onlyRow.add(v);
            }
            onlyRow.add("");
            s.row(onlyRow);
        }
    }

    private static void writeFilesSheet(XlsxWriter wb, List<ActionGroup> groups) {
        List<ApiCall> files = new ArrayList<>();
        for (ActionGroup g : groups) {
            for (ApiCall c : g.getCalls()) {
                String k = c.capture.getResourceKind();
                if (k != null && !k.isEmpty()) {
                    files.add(c);
                }
            }
        }
        if (files.isEmpty()) {
            return;
        }
        XlsxWriter.Sheet s = wb.addSheet("File HTML-JS");
        s.column("Loại", 8).column("URL", 80).column("HTTP", 8).column("Dung lượng (byte)", 14)
            .column("Số lần tải", 10).column("Trang / nhánh", 50).column("Tài khoản", 20);
        s.wrapByDefault();
        for (ApiCall c : files) {
            s.row(c.capture.getResourceKind(), XlsxWriter.cell(c.capture.fullUrl, XlsxWriter.Style.MONO),
                c.capture.statusCode, c.capture.responseLength, c.getHits(), c.groupPath, accountOf(c));
        }
    }

    private static void writeCrossRoleSheet(XlsxWriter wb, List<com.mythofcrawl.crawler.model.CrossRoleResult> results) {
        XlsxWriter.Sheet s = wb.addSheet("Thử quyền chéo");
        s.column("Mã API", 8).column("Tên API", 34).column("Method", 9).column("Path", 50)
            .column("Tài khoản gốc", 20).column("HTTP gốc", 9).column("Tài khoản thử", 20).column("HTTP thử", 9)
            .column("Độ dài gốc / thử", 16).column("Kết luận", 46);
        s.wrapByDefault();
        for (com.mythofcrawl.crawler.model.CrossRoleResult r : results) {
            XlsxWriter.Style st;
            switch (r.verdict) {
                case SAME_AS_SOURCE: st = XlsxWriter.Style.DANGER; break;
                case ALLOWED_DIFFERENT: st = XlsxWriter.Style.WARN; break;
                case BLOCKED_OK: case NOT_FOUND: st = XlsxWriter.Style.OK; break;
                default: st = XlsxWriter.Style.WRAP; break;
            }
            s.row(r.apiCode, r.apiName, r.method, XlsxWriter.cell(r.path, XlsxWriter.Style.MONO), r.sourceIdentity,
                r.sourceStatus, r.targetIdentity, r.targetStatus, r.sourceLength + " / " + r.targetLength,
                XlsxWriter.cell(r.verdict.label, st));
        }
    }

    private static XlsxWriter.Style accountStyle(Set<String> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return XlsxWriter.Style.WRAP;
        }
        if (statuses.contains("GIỮ")) {
            return XlsxWriter.Style.WARN;
        }
        return reached(statuses) ? XlsxWriter.Style.OK : XlsxWriter.Style.DANGER;
    }

    // ------------------------------------------------------------------ helpers

    private static XlsxWriter.Style statusStyle(ApiCall c) {
        if (c.isHeld()) {
            return XlsxWriter.Style.WARN;
        }
        int st = c.capture.statusCode;
        if (st >= 400) {
            return XlsxWriter.Style.DANGER;
        }
        if (st >= 200 && st < 300) {
            return XlsxWriter.Style.OK;
        }
        return XlsxWriter.Style.WRAP;
    }

    /** Prefers a call triggered by a real control (not a page load) and actually sent, for the example steps. */
    private static ApiCall bestExample(List<ApiCall> calls) {
        ApiCall best = calls.get(0);
        int bestScore = -1;
        for (ApiCall c : calls) {
            int score = (c.groupPath.endsWith("page load") ? 0 : 2) + (c.isHeld() ? 0 : 1);
            if (score > bestScore) {
                best = c;
                bestScore = score;
            }
        }
        return best;
    }

    static String formatSteps(List<ActionStep> trail) {
        if (trail == null || trail.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int i = 1;
        String lastPage = "";
        for (ActionStep st : trail) {
            String page = routeOf(st.pageUrl);
            if (!page.isEmpty() && !page.equals(lastPage)) {
                sb.append(i++).append(". Mở trang ").append(page).append('\n');
                lastPage = page;
            }
            if ("page load".equalsIgnoreCase(st.kind) || st.kind.isEmpty() && st.label.isEmpty()) {
                continue;
            }
            sb.append(i++).append(". ").append(st.kind.isEmpty() ? "thao tác" : st.kind);
            if (!st.label.isEmpty()) {
                sb.append(" '").append(st.label).append('\'');
            }
            if (!st.inputValue.isEmpty()) {
                sb.append(" = ").append(st.inputValue);
            }
            if (!st.filledFields.isEmpty()) {
                sb.append(" (điền ").append(st.filledFields.size()).append(" ô)");
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private static String routeOf(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        List<String> segs = PathNamer.extractRouteSegments(url, false);
        return "/" + String.join("/", segs);
    }

    private static String pageOf(String groupPath) {
        List<String> parts = PathNamer.splitHierarchyPath(groupPath);
        return parts.size() > 1 ? String.join(" > ", parts.subList(0, parts.size() - 1)) : groupPath;
    }

    private static String joinInts(Set<Integer> s) {
        StringBuilder sb = new StringBuilder();
        for (Integer i : s) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(i);
        }
        return sb.toString();
    }

    private static List<String> limit(Set<String> s, int max) {
        List<String> out = new ArrayList<>();
        for (String v : s) {
            if (out.size() >= max) {
                out.add("... (+" + (s.size() - max) + ")");
                break;
            }
            out.add(v);
        }
        return out;
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b != null ? b : "");
    }
}
