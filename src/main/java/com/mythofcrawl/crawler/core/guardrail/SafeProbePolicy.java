package com.mythofcrawl.crawler.core.guardrail;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java (Law 7) safety filter for "Gọi thử API GET có trong code": decides whether an endpoint found in
 * JS may be requested with GET by the crawler. Many legacy apps change data through GET
 * ({@code GET /Staff/XoaTin?id=5} = delete a news item), so any English or Vietnamese (no diacritics) verb that
 * suggests a write, a session change or a credential is refused. False positives (skipping a safe read) are
 * acceptable; false negatives are not.
 */
public final class SafeProbePolicy {

    private static final Set<String> EN = new HashSet<>(List.of(
        "delete", "del", "remove", "rm", "destroy", "drop", "purge", "clear", "reset", "truncate", "wipe",
        "logout", "signout", "logoff", "exit", "revoke", "disable", "enable", "deactivate", "activate",
        "approve", "reject", "cancel", "lock", "unlock", "ban", "block", "unblock", "kick", "suspend", "terminate",
        "kill", "stop", "start", "restart", "shutdown", "reboot", "send", "submit", "post", "publish", "unpublish",
        "update", "upd", "edit", "save", "store", "insert", "add", "create", "new", "import", "upload", "set",
        "change", "chang", "modify", "write", "put", "patch", "pay", "checkout", "transfer", "order", "buy", "book",
        "register", "signup", "subscribe", "unsubscribe", "invite", "assign", "unassign", "grant", "move", "copy",
        "clone", "sync", "run", "exec", "execute", "trigger", "refund", "withdraw", "deposit", "confirm", "verify",
        "password", "passwd", "pwd", "token", "otp", "mail", "email", "sms", "notify", "approve", "attach", "detach",
        "toggle", "vote", "like", "follow", "unfollow", "flag", "archive", "restore", "merge",
        "generate", "regenerate", "rotate", "install", "uninstall", "deploy", "backup", "migrate", "seed", "admin"));

    private static final Set<String> VI = new HashSet<>(List.of(
        "xoa", "huy", "khoa", "mokhoa", "duyet", "pheduyet", "tuchoi", "luu", "them", "sua", "capnhat", "chinhsua",
        "dangky", "huydangky", "dangxuat", "thoat", "gui", "nop", "doimatkhau", "matkhau", "datlai", "khoiphuc",
        "phanquyen", "capquyen", "diemdanh", "thanhtoan", "chuyen", "chuyenkhoan", "dat", "datlich", "taomoi", "tao",
        "nhap", "xuat", "import", "duyetbai", "kichhoat", "vohieu", "chan", "bochan", "ghi", "ghidiem", "nhapdiem",
        "chamdiem", "tinhdiem", "xacnhan", "dongbo", "phathanh", "dang", "go", "gobo"));

    private SafeProbePolicy() {
    }

    /** Lower-case tokens split on separators and camelCase boundaries ("HuyDangKyCTXH" -> huy, dang, ky, ctxh). */
    static List<String> tokens(String path) {
        List<String> out = new ArrayList<>();
        if (path == null) {
            return out;
        }
        String p = path;
        int q = p.indexOf('?');
        if (q >= 0) {
            p = p.substring(0, q);
        }
        String spaced = p.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        for (String t : spaced.split("[^A-Za-z0-9]+")) {
            if (!t.isEmpty()) {
                out.add(t.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** True when GET-requesting this path is considered safe (read-only looking, no placeholders left). */
    public static boolean isSafeToProbe(String path) {
        return reasonUnsafe(path).isEmpty();
    }

    /** "" when safe, otherwise the word that made it unsafe. */
    public static String reasonUnsafe(String path) {
        if (path == null || path.isBlank()) {
            return "trống";
        }
        if (path.contains("{") || path.contains("}") || path.contains(":")) {
            return "còn tham số chưa có giá trị";
        }
        List<String> t = tokens(path);
        for (int i = 0; i < t.size(); i++) {
            String a = t.get(i);
            if (EN.contains(a) || VI.contains(a)) {
                return a;
            }
            if (i + 1 < t.size()) {
                String ab = a + t.get(i + 1);
                if (VI.contains(ab) || EN.contains(ab)) {
                    return ab;
                }
                if (i + 2 < t.size() && VI.contains(ab + t.get(i + 2))) {
                    return ab + t.get(i + 2);
                }
            }
            // prefixes such as deleteUser, xoaTin written as one lower-case word
            for (String w : new String[]{"delete", "remove", "update", "insert", "logout", "signout", "upload",
                "xoa", "luu", "huy", "dangxuat", "doimatkhau", "capnhat"}) {
                if (a.startsWith(w) && a.length() > w.length() + 1) {
                    return w;
                }
            }
        }
        return "";
    }
}
