package com.mythofcrawl.crawler.excel;

import com.mythofcrawl.crawler.core.naming.ApiCatalog;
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

    public static void export(File file, ActionGroupStore store, ExcelSpecMatcher matcher) throws Exception {
        build(store, matcher).write(file);
    }

    public static XlsxWriter build(ActionGroupStore store, ExcelSpecMatcher matcher) {
        ApiCatalog catalog = store.getCatalog();
        List<ActionGroup> groups = store.snapshotGroups();

        // ---- aggregate calls by inventory code (only codes observed in the current session)
        Map<String, Agg> byCode = new LinkedHashMap<>();
        for (ApiCatalog.Entry e : catalog.snapshotEntries()) {
            byCode.put(e.code, new Agg(e));
        }
        Map<Long, ApiCall> byUid = new LinkedHashMap<>();
        Map<Long, List<ApiCall>> cascadeChildren = new LinkedHashMap<>();
        for (ActionGroup g : groups) {
            for (ApiCall c : g.getCalls()) {
                byUid.put(c.callUid, c);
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

        XlsxWriter wb = new XlsxWriter();
        writeInventorySheet(wb, byCode);
        writeByUiSheet(wb, groups);
        writeActionSheet(wb, groups, cascadeChildren);
        writeGapSheet(wb, catalog);
        if (matcher != null && matcher.isLoaded()) {
            writeExcelCompareSheet(wb, matcher);
        }
        writeSummarySheet(wb, byCode, groups, catalog, matcher);
        return wb;
    }

    // ------------------------------------------------------------------ sheet 1

    private static void writeInventorySheet(XlsxWriter wb, Map<String, Agg> byCode) {
        XlsxWriter.Sheet s = wb.addSheet("API Inventory");
        s.column("STT", 6).column("Method", 9).column("Endpoint", 48)
            .column("Mã API", 8).column("operationId", 26).column("Tên API (VN)", 34).column("Loại", 16)
            .column("Host", 22).column("URL mẫu", 50).column("Tham số", 34).column("Content-Type", 22)
            .column("HTTP status đã thấy", 16).column("Số lần gọi", 9).column("Thật / Giữ", 14)
            .column("Đường dẫn UI (dò lại trên giao diện)", 60).column("Các bước tái hiện", 60)
            .column("Trang chứa", 40).column("Gọi sau action", 24).column("NOTE", 50).column("Số nhánh UI", 9);
        s.wrapByDefault();
        int stt = 0;
        for (Agg a : byCode.values()) {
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
            String realHeld = held == 0 ? "Thật" : (real == 0 ? "Chỉ GIỮ (" + String.join(",", heldModes) + ")"
                : "Thật + GIỮ");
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
            row.add(e.category.labelVi);
            row.add(e.host);
            row.add(first.capture.fullUrl);
            row.add(String.join(", ", params));
            row.add(first.capture.requestContentType);
            row.add(statuses.isEmpty() ? (held > 0 ? "GIỮ" : "-") : joinInts(statuses));
            row.add(hits);
            row.add(XlsxWriter.cell(realHeld, held > 0 ? XlsxWriter.Style.WARN : XlsxWriter.Style.WRAP));
            row.add(String.join("\n", limit(uiPaths, 6)));
            row.add(formatSteps(first.getActionTrail()));
            row.add(firstNonEmpty(e.getSamplePageUrl(), pageOf(first.groupPath)));
            row.add(String.join(", ", causedBy));
            row.add(String.join("\n", limit(notes, 6)));
            row.add(uiPaths.size());
            s.row(row);
        }
    }

    // ------------------------------------------------------------------ sheet 2

    private static void writeByUiSheet(XlsxWriter wb, List<ActionGroup> groups) {
        XlsxWriter.Sheet s = wb.addSheet("Theo thao tác UI");
        s.column("Nhóm", 7).column("Đường dẫn UI", 60).column("Loại thao tác", 14).column("Nhãn", 24)
            .column("Thứ tự", 7).column("Mã API", 8).column("Tên API", 40).column("Method", 9)
            .column("Path thực tế", 50).column("HTTP", 12).column("Gọi sau action", 24).column("Hits", 6)
            .column("NOTE", 44).column("Các bước tái hiện", 60);
        s.wrapByDefault();
        for (ActionGroup g : groups) {
            List<ApiCall> calls = new ArrayList<>(g.getCalls());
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
                row.add(firstRow ? formatSteps(c.getActionTrail()) : "");
                s.row(row);
                firstRow = false;
            }
        }
    }

    // ------------------------------------------------------------------ sheet 3

    private static void writeActionSheet(XlsxWriter wb, List<ActionGroup> groups, Map<Long, List<ApiCall>> children) {
        XlsxWriter.Sheet s = wb.addSheet("Action (ghi-xóa)");
        s.column("Mã API", 8).column("Tên API", 40).column("Loại", 16).column("Method", 9).column("Path", 50)
            .column("Trạng thái lúc crawl", 22).column("API hệ quả (đẩy kèm, đúng thứ tự)", 60)
            .column("Tham số body", 36).column("Đường dẫn UI", 60).column("Hướng dẫn đẩy Logger++", 56);
        s.wrapByDefault();
        for (ActionGroup g : groups) {
            for (ApiCall c : g.getCalls()) {
                if (!c.isStateChanging()) {
                    continue;
                }
                List<String> cascade = new ArrayList<>();
                for (ApiCall child : children.getOrDefault(c.callUid, List.of())) {
                    cascade.add(child.getOrderInGroup() + ". " + child.getApiCode() + " " + child.capture.method + " "
                        + child.displayPath() + " [" + child.capture.statusLabel() + "]");
                }
                String guide = c.isHeld()
                    ? "Chưa gửi server lúc crawl. Tab 'Đẩy Logger++' > Actions > 'Nạp Action + chuỗi API hệ quả', "
                        + "duyệt rồi Đẩy để lấy HTTP status thật (kiểm tra cột Kết quả = OK 2xx)."
                    : "Đã gửi thật lúc crawl (HTTP " + c.capture.statusCode + "). Đẩy lại sẽ thực hiện action thêm 1 lần.";
                s.row(
                    XlsxWriter.cell(c.getApiCode(), c.isHeld() ? XlsxWriter.Style.WARN : XlsxWriter.Style.INFO),
                    c.getOperationId() + " - " + c.getApiNameVi(),
                    c.getCategory().labelVi,
                    c.capture.method,
                    XlsxWriter.cell(c.displayPath(), XlsxWriter.Style.MONO),
                    XlsxWriter.cell(c.capture.statusLabel(), statusStyle(c)),
                    String.join("\n", cascade),
                    c.capture.paramSignature(),
                    g.actionPath,
                    guide);
            }
        }
    }

    // ------------------------------------------------------------------ sheet 4

    private static void writeGapSheet(XlsxWriter wb, ApiCatalog catalog) {
        XlsxWriter.Sheet s = wb.addSheet("API JS chưa gọi");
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
        XlsxWriter.Sheet s = wb.addSheet("Đối chiếu Excel gốc");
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
                                          ApiCatalog catalog, ExcelSpecMatcher matcher) {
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
        s.row("API duy nhất (theo Method + Endpoint template)", byCode.size(),
            "Sheet 'API Inventory'. Có thể nạp lại file này làm Excel chuẩn cho lần crawl sau (cột STT/Method/Endpoint).");
        s.row("Nhóm thao tác UI", groups.size(), "Sheet 'Theo thao tác UI'");
        s.row("Tổng lời gọi đã ghi nhận", totalCalls, "");
        s.row("API ghi/xóa/action", actionApis, "Sheet 'Action (ghi-xóa)'");
        s.row(XlsxWriter.cell("Lời gọi action bị GIỮ lúc crawl (chưa gửi server)", XlsxWriter.Style.WARN), heldCalls,
            "Đẩy qua Logger++ (Actions > Nạp Action + chuỗi API hệ quả) để lấy HTTP status thật");
        s.row(XlsxWriter.cell("API chỉ trả lỗi (>= 400)", XlsxWriter.Style.DANGER), errApis, "Kiểm tra quyền/phiên/tham số");
        s.row("Endpoint trong JS chưa từng được gọi", catalog.unobservedHints().size(), "Sheet 'API JS chưa gọi' (coverage gap)");
        for (Map.Entry<String, Integer> e : byCategory.entrySet()) {
            s.row("  Loại: " + e.getKey(), e.getValue(), "");
        }
        if (matcher != null && matcher.isLoaded()) {
            ExcelSpecMatcher.CoverageStats cs = matcher.getCoverageStats();
            s.row("Excel gốc: đã khớp / tổng", cs.matched + " / " + cs.total, "Sheet 'Đối chiếu Excel gốc'");
        }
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
