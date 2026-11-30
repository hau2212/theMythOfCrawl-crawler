package com.mythofcrawl.crawler.model;

/**
 * One "Thử quyền chéo" (cross-account access test) result: an API captured by account A, replayed with
 * account B's identity and session, and what B received.
 */
public final class CrossRoleResult {

    public enum Verdict {
        BLOCKED_OK("Bị chặn (đúng)"),
        SAME_AS_SOURCE("B gọi được giống A - NGHI LỖI PHÂN QUYỀN"),
        ALLOWED_DIFFERENT("B gọi được nhưng nội dung khác - kiểm tra tay"),
        NOT_FOUND("Không tồn tại với B (404)"),
        ERROR("Lỗi server / khác"),
        SKIPPED("Bỏ qua (API ghi/xóa chưa được cho phép)"),
        FAILED("Gửi thất bại");

        public final String label;

        Verdict(String label) {
            this.label = label;
        }
    }

    public final long callUid;
    public final String apiCode;
    public final String apiName;
    public final String method;
    public final String path;
    public final String sourceIdentity;
    public final String targetIdentity;
    public final int sourceStatus;
    public final int sourceLength;
    public final int targetStatus;
    public final int targetLength;
    public final Verdict verdict;
    public final long atMs;

    public CrossRoleResult(long callUid, String apiCode, String apiName, String method, String path,
                           String sourceIdentity, String targetIdentity, int sourceStatus, int sourceLength,
                           int targetStatus, int targetLength, Verdict verdict) {
        this.callUid = callUid;
        this.apiCode = apiCode != null ? apiCode : "";
        this.apiName = apiName != null ? apiName : "";
        this.method = method != null ? method : "";
        this.path = path != null ? path : "";
        this.sourceIdentity = sourceIdentity != null ? sourceIdentity : "";
        this.targetIdentity = targetIdentity != null ? targetIdentity : "";
        this.sourceStatus = sourceStatus;
        this.sourceLength = sourceLength;
        this.targetStatus = targetStatus;
        this.targetLength = targetLength;
        this.verdict = verdict != null ? verdict : Verdict.FAILED;
        this.atMs = System.currentTimeMillis();
    }

    /**
     * Verdict rule: 401/403 or redirect = blocked; 404 = not found; 2xx with a body length within 10% of the
     * source (or identical) = same data visible to B (suspected broken access control); other 2xx = check by hand.
     */
    public static Verdict judge(int sourceStatus, int sourceLength, int targetStatus, int targetLength) {
        if (targetStatus <= 0) {
            return Verdict.FAILED;
        }
        if (targetStatus == 401 || targetStatus == 403 || (targetStatus >= 300 && targetStatus < 400)) {
            return Verdict.BLOCKED_OK;
        }
        if (targetStatus == 404) {
            return Verdict.NOT_FOUND;
        }
        if (targetStatus >= 200 && targetStatus < 300) {
            if (sourceStatus >= 200 && sourceStatus < 300) {
                int max = Math.max(1, Math.max(sourceLength, targetLength));
                if (Math.abs(sourceLength - targetLength) * 10 <= max) {
                    return Verdict.SAME_AS_SOURCE;
                }
            }
            return Verdict.ALLOWED_DIFFERENT;
        }
        return Verdict.ERROR;
    }
}
