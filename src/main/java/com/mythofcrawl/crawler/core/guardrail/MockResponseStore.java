package com.mythofcrawl.crawler.core.guardrail;

import com.mythofcrawl.crawler.core.naming.ApiCatalog;
import com.mythofcrawl.crawler.core.naming.ApiNamer;
import com.mythofcrawl.crawler.model.MiniJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Mẫu trả lời giả" (fake-response templates), pure Java (Law 7).
 *
 * <p>When an action is held at Proxy, the browser receives a virtual 200. A generic echo is often not enough
 * for the web app to continue (it may need {@code orderId}, {@code paymentUrl}, a step token...). A template
 * recorded per endpoint ({@code METHOD /api/orders/{orderId}/pay}) is returned instead, so the app follows the
 * same path as with a real server and the next 5-6 APIs still get called and captured.
 * Templates come from a real response seen once (e.g. on a test account) or are typed by the tester.
 */
public final class MockResponseStore {

    public static final class Mock {
        public final String method;
        public final String template;
        public final int status;
        public final String contentType;
        public final String body;
        public final String source;
        public final long createdAtMs;

        public Mock(String method, String template, int status, String contentType, String body, String source) {
            this.method = method == null || method.isBlank() ? "*" : method.trim().toUpperCase(Locale.ROOT);
            this.template = template == null ? "/" : template.trim();
            this.status = status <= 0 ? 200 : status;
            this.contentType = contentType == null || contentType.isBlank() ? "application/json; charset=utf-8" : contentType.trim();
            this.body = body == null ? "" : body;
            this.source = source == null ? "" : source;
            this.createdAtMs = System.currentTimeMillis();
        }

        public String key() {
            return keyOf(method, template);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("method", method);
            m.put("template", template);
            m.put("status", status);
            m.put("contentType", contentType);
            m.put("body", body);
            m.put("source", source);
            return m;
        }
    }

    private final Map<String, Mock> mocks = new LinkedHashMap<>();

    public static String keyOf(String method, String pathOrTemplate) {
        String m = method == null || method.isBlank() ? "*" : method.trim().toUpperCase(Locale.ROOT);
        return m + " " + ApiCatalog.structuralKey(ApiNamer.semanticTemplate(pathOrTemplate));
    }

    public synchronized void put(Mock mock) {
        if (mock != null) {
            mocks.put(mock.key(), mock);
        }
    }

    public synchronized boolean remove(String method, String pathOrTemplate) {
        return mocks.remove(keyOf(method, pathOrTemplate)) != null;
    }

    /** Template for a concrete held request path (exact method first, then any-method template). */
    public synchronized Mock find(String method, String requestPath) {
        Mock m = mocks.get(keyOf(method, requestPath));
        if (m == null) {
            m = mocks.get(keyOf("*", requestPath));
        }
        return m;
    }

    public synchronized List<Mock> snapshot() {
        return new ArrayList<>(mocks.values());
    }

    public synchronized int size() {
        return mocks.size();
    }

    public synchronized String toJson() {
        List<Object> list = new ArrayList<>();
        for (Mock m : mocks.values()) {
            list.add(m.toMap());
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mocks", list);
        return MiniJson.stringify(root);
    }

    public synchronized void loadFromJson(String json) {
        if (json == null || json.isBlank()) {
            return;
        }
        try {
            Object raw = MiniJson.parseObject(json).get("mocks");
            if (raw instanceof List<?>) {
                mocks.clear();
                for (Object o : (List<?>) raw) {
                    if (o instanceof Map<?, ?>) {
                        Map<?, ?> m = (Map<?, ?>) o;
                        Object st = m.get("status");
                        int status = st instanceof Number ? ((Number) st).intValue() : 200;
                        put(new Mock(str(m.get("method")), str(m.get("template")), status,
                            str(m.get("contentType")), str(m.get("body")), str(m.get("source"))));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
