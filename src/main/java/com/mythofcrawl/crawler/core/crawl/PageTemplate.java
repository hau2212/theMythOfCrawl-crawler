package com.mythofcrawl.crawler.core.crawl;

import com.mythofcrawl.crawler.core.naming.ApiNamer;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java (Law 7) "kiểu trang" key used to sample a few pages per page template instead of visiting
 * every product / news article / record page.
 *
 * <ul>
 *   <li>IDs, UUIDs, codes, dates and long slugs in the path collapse to {@code {}}:
 *       {@code /tin-tuc/top-10-truong-cao-dang-tot-nhat-hcm.html} and {@code /tin-tuc/khai-giang-khoa-moi-2026.html}
 *       share one template.</li>
 *   <li>Query values collapse to their parameter NAME ({@code ?productId=1} == {@code ?productId=9}), EXCEPT
 *       function-selecting parameters ({@code ?action=}, {@code ?tab=}, {@code ?view=}, {@code ?mod=}... and the
 *       tester's split params), whose value is a different screen and is kept.</li>
 * </ul>
 */
public final class PageTemplate {

    private static final Set<String> FUNCTION_PARAMS = new HashSet<>(List.of(
        "action", "act", "cmd", "command", "op", "operation", "mod", "module", "tab", "view", "ctrl", "controller",
        "route", "r", "do", "task", "func", "function", "section", "mode", "screen", "handler", "c", "a", "m"));

    private PageTemplate() {
    }

    public static String key(String rawUrl) {
        return key(rawUrl, Collections.emptyList());
    }

    public static String key(String rawUrl, Collection<String> extraFunctionParams) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        URI u;
        try {
            u = URI.create(rawUrl.trim());
        } catch (Exception ex) {
            return rawUrl.trim().toLowerCase(Locale.ROOT);
        }
        String host = u.getHost() != null ? u.getHost().toLowerCase(Locale.ROOT) : "";
        String path = u.getRawPath() != null && !u.getRawPath().isEmpty() ? u.getRawPath() : "/";
        String frag = u.getRawFragment();
        String query = u.getRawQuery();
        if (frag != null && (frag.startsWith("/") || frag.startsWith("!/"))) {
            String hp = frag.startsWith("!/") ? frag.substring(1) : frag;
            int q = hp.indexOf('?');
            if (q >= 0) {
                query = (query == null ? "" : query + "&") + hp.substring(q + 1);
                hp = hp.substring(0, q);
            }
            path = path + "#" + hp;
        }
        StringBuilder sb = new StringBuilder(host);
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            sb.append('/').append(isVariableSegment(seg) ? "{}" : seg.toLowerCase(Locale.ROOT));
        }
        if (query != null && !query.isEmpty()) {
            Set<String> fn = new HashSet<>(FUNCTION_PARAMS);
            if (extraFunctionParams != null) {
                for (String p : extraFunctionParams) {
                    if (p != null && !p.isBlank()) {
                        fn.add(p.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            List<String> parts = new ArrayList<>();
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(Locale.ROOT);
                String value = eq >= 0 ? pair.substring(eq + 1) : "";
                if (fn.contains(name) && !value.isEmpty() && !ApiNamer.isDynamicSegment(value)) {
                    parts.add(name + "=" + value.toLowerCase(Locale.ROOT));
                } else {
                    parts.add(name);
                }
            }
            Collections.sort(parts);
            sb.append('?').append(String.join("&", new java.util.LinkedHashSet<>(parts)));
        }
        return sb.toString();
    }

    /** ID-like value or a long content slug (articles, products) rather than a fixed screen name. */
    public static boolean isVariableSegment(String seg) {
        if (seg == null || seg.isEmpty()) {
            return false;
        }
        if (ApiNamer.isDynamicSegment(seg)) {
            return true;
        }
        String base = seg.replaceFirst("(?i)\\.(html?|aspx?|php|jsp)$", "");
        int seps = 0;
        boolean digit = false;
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c == '-' || c == '_') {
                seps++;
            } else if (Character.isDigit(c)) {
                digit = true;
            }
        }
        return seps >= 3 || base.length() >= 30 || (seps >= 2 && digit);
    }
}
