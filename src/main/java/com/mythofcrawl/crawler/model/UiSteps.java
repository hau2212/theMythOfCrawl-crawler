package com.mythofcrawl.crawler.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns recorded UI provenance into instructions a tester can follow by reading the screen.
 *
 * <ul>
 *   <li>{@link #humanLocation(String)}: {@code / > catalog > product > section "Fruit Overlays" > button "Check stock"}
 *       becomes {@code Trang /catalog/product › khu vực "Fruit Overlays" › nút "Check stock"}.</li>
 *   <li>{@link #reproduce(ApiCall)}: the MINIMAL steps for one API (open the exact page URL, open the dialog if
 *       the control lives in one, type the filled fields, click the control in its area), instead of the whole
 *       click history of the crawl session.</li>
 * </ul>
 */
public final class UiSteps {

    private UiSteps() {
    }

    /** One parsed segment of an action path. */
    private static final class Seg {
        final String kind;   // "" for a route segment
        final String label;  // text inside quotes, or the route segment itself

        Seg(String kind, String label) {
            this.kind = kind;
            this.label = label;
        }
    }

    private static List<Seg> parse(String actionPath) {
        List<Seg> out = new ArrayList<>();
        for (String raw : PathNamer.splitHierarchyPath(actionPath)) {
            String seg = raw.trim();
            int q = firstQuote(seg);
            if (q > 0) {
                String kind = seg.substring(0, q).trim();
                String label = seg.substring(q + 1).replaceAll("[\"'”“’]+$", "").trim();
                out.add(new Seg(kind, label));
            } else {
                out.add(new Seg("", seg));
            }
        }
        return out;
    }

    private static int firstQuote(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'' || c == '”' || c == '“' || c == '’') {
                return i;
            }
        }
        return -1;
    }

    /** Vietnamese noun for an element kind ("button" -> "nút"). */
    static String noun(String kind) {
        String k = kind == null ? "" : kind.toLowerCase(Locale.ROOT).trim();
        switch (k) {
            case "button": case "nút": return "nút";
            case "link": return "link";
            case "tab": return "tab";
            case "menu-item": case "menu": return "mục menu";
            case "select": case "danh sách": return "ô chọn";
            case "toggle": case "công tắc": return "công tắc";
            case "search": case "ô tìm kiếm": return "ô tìm kiếm";
            case "input": case "ô nhập": return "ô nhập";
            case "form": return "form";
            case "section": return "khu vực";
            case "popup": case "modal": case "dialog": return "hộp thoại";
            case "iframe": return "khung iframe";
            case "row": return "dòng";
            default: return k.isEmpty() ? "phần tử" : k;
        }
    }

    private static boolean isContainer(String kind) {
        String k = kind.toLowerCase(Locale.ROOT);
        return k.equals("section") || k.equals("popup") || k.equals("modal") || k.equals("dialog")
            || k.equals("form") || k.equals("iframe") || k.equals("row");
    }

    /** "khu vực "Blog"", or just "hộp thoại" when the label only repeats the noun. */
    private static String named(Seg s) {
        String n = noun(s.kind);
        String l = s.label == null ? "" : s.label.trim();
        return l.isEmpty() || l.equalsIgnoreCase(n) ? n : n + " \"" + l + "\"";
    }

    private static boolean isPopup(String kind) {
        String k = kind.toLowerCase(Locale.ROOT);
        return k.equals("popup") || k.equals("modal") || k.equals("dialog");
    }

    /** "Trang /catalog/product › khu vực "Fruit Overlays" › nút "Check stock"" */
    public static String humanLocation(String actionPath) {
        List<Seg> segs = parse(actionPath);
        StringBuilder route = new StringBuilder();
        List<String> parts = new ArrayList<>();
        boolean pageLoad = false;
        for (int i = 0; i < segs.size(); i++) {
            Seg s = segs.get(i);
            if (s.kind.isEmpty()) {
                if (i == 0 && ("/".equals(s.label) || s.label.isEmpty())) {
                    continue;
                }
                if ("page load".equalsIgnoreCase(s.label)) {
                    pageLoad = true;
                    continue;
                }
                route.append('/').append(s.label);
                continue;
            }
            if ("page load".equalsIgnoreCase(s.kind)) {
                pageLoad = true;
                continue;
            }
            parts.add(named(s));
        }
        String page = "Trang " + (route.length() == 0 ? "/" : route.toString());
        if (parts.isEmpty()) {
            return page + (pageLoad ? " (khi mở trang)" : "");
        }
        return page + " › " + String.join(" › ", parts);
    }

    /**
     * Minimal, readable reproduction steps for one API call.
     */
    public static String reproduce(ApiCall call) {
        if (call == null) {
            return "";
        }
        List<ActionStep> trail = call.getActionTrail();
        ActionStep target = null;
        int targetIdx = -1;
        for (int i = trail.size() - 1; i >= 0; i--) {
            ActionStep st = trail.get(i);
            if (call.groupPath.equals(st.actionPath)) {
                target = st;
                targetIdx = i;
                break;
            }
        }
        List<Seg> segs = parse(call.groupPath);
        String pageUrl = target != null && !target.pageUrl.isEmpty() ? target.pageUrl : "";
        if (pageUrl.isEmpty()) {
            for (int i = trail.size() - 1; i >= 0; i--) {
                if (!trail.get(i).pageUrl.isEmpty()) {
                    pageUrl = trail.get(i).pageUrl;
                    break;
                }
            }
        }
        if (pageUrl.isEmpty() && call.capture != null) {
            pageUrl = call.capture.fullUrl;
        }

        List<String> steps = new ArrayList<>();
        steps.add("Mở trang " + pageUrl);

        Seg element = null;
        List<Seg> areas = new ArrayList<>();
        for (Seg s : segs) {
            if (s.kind.isEmpty() || "page load".equalsIgnoreCase(s.kind)) {
                continue;
            }
            if (isContainer(s.kind)) {
                areas.add(s);
            } else {
                element = s;
            }
        }
        boolean pageLoad = element == null;
        if (pageLoad) {
            steps.add("Không cần bấm gì: API được gọi ngay khi trang tải xong");
        } else {
            // If the control lives in a dialog, the step right before it on the same page opened that dialog
            boolean inPopup = areas.stream().anyMatch(a -> isPopup(a.kind));
            if (inPopup && target != null && targetIdx > 0) {
                ActionStep prev = trail.get(targetIdx - 1);
                if (prev.pageUrl.equals(target.pageUrl) && !prev.label.isEmpty()
                    && !"page load".equalsIgnoreCase(prev.kind)) {
                    steps.add("Bấm " + noun(prev.kind) + " \"" + prev.label + "\" để mở hộp thoại");
                }
            }
            if (target != null) {
                for (Map<String, String> f : target.filledFields) {
                    String label = f.getOrDefault("label", "").trim();
                    String value = f.getOrDefault("value", "");
                    if (label.isEmpty()) {
                        label = f.getOrDefault("selector", "ô nhập");
                    }
                    steps.add("Nhập \"" + label + "\" = " + (value.isEmpty() ? "(để trống)" : value));
                }
            }
            String where = "";
            if (!areas.isEmpty()) {
                List<String> w = new ArrayList<>();
                for (Seg a : areas) {
                    w.add(named(a));
                }
                where = " (ở " + String.join(" › ", w) + ")";
            }
            String k = element.kind.toLowerCase(Locale.ROOT);
            String label = element.label;
            if (k.equals("select") || k.equals("danh sách")) {
                int br = label.lastIndexOf('[');
                String opt = br >= 0 && label.endsWith("]") ? label.substring(br + 1, label.length() - 1) : "";
                String box = br >= 0 ? label.substring(0, br).trim() : label;
                steps.add("Ở ô chọn \"" + box + "\" chọn \"" + (opt.isEmpty() ? "một giá trị khác" : opt) + "\"" + where);
            } else if (k.equals("search") || k.equals("ô tìm kiếm")) {
                String v = target != null && !target.inputValue.isEmpty() ? target.inputValue : "từ khóa";
                steps.add("Gõ \"" + v + "\" vào ô tìm kiếm \"" + label + "\" rồi nhấn Enter" + where);
            } else if (k.equals("tab")) {
                steps.add("Chọn tab \"" + label + "\"" + where);
            } else if (k.equals("toggle") || k.equals("công tắc")) {
                steps.add("Bật/tắt công tắc \"" + label + "\"" + where);
            } else if (k.equals("form")) {
                steps.add("Gửi form \"" + label + "\"" + where);
            } else {
                steps.add("Bấm " + noun(element.kind) + " \"" + label + "\"" + where);
            }
        }
        if (call.capture != null) {
            steps.add("Kết quả: trình duyệt gọi " + call.capture.method + " " + call.capture.requestPathWithQuery);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(i + 1).append(". ").append(steps.get(i));
        }
        return sb.toString();
    }
}
