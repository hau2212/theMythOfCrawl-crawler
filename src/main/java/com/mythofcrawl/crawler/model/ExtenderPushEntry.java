package com.mythofcrawl.crawler.model;

/**
 * One item staged for pushing (or already pushed) through Burp Extender -> Logger++ -> Elasticsearch.
 * Preserves full UI action group metadata ("toppage > contact > button 'Send'") for 1-to-1 name
 * correlation without altering any HTTP packet bytes on the wire.
 */
public final class ExtenderPushEntry {

    public enum Status {
        QUEUED("Chờ đẩy"),
        SENDING("Đang đẩy..."),
        SENT("Đã đẩy"),
        FAILED("Lỗi gửi"),
        CANCELLED("Đã hủy");

        public final String label;

        Status(String label) {
            this.label = label;
        }
    }

    public final int seq;
    public final long callUid;
    public final long sessionEpoch;
    public final int groupId;
    public final int callIndex;
    public final String groupPath;
    public final String excelStt;
    public final String method;
    public final String endpoint;
    public final String paramsSummary;
    public final int originalStatus;
    public final String notesSummary;
    public final CapturedApiEntry capture;
    public final String apiCode;
    public final String operationId;
    public final String apiNameVi;
    public final String categoryLabel;
    public final boolean held;
    public final String holdMode;
    public final String causedByLabel;
    public final boolean stateChanging;
    /** Crawl account that captured this API ("A / account-a"). */
    public final String identityLabel;
    /** "HTML" / "JS" / "CSS" / "MAP" for page & code files, "" for APIs. */
    public final String fileKind;
    /** One-line UI action name ("Mở trang ... > Bấm nút ..."). */
    public final String actionName;

    private boolean selected = true;
    private volatile Status status = Status.QUEUED;
    private volatile int pushedHttpStatus = 0;
    private volatile String pushedAtText = "-";
    private volatile String errorText = "";
    private volatile String refreshedHeaders = "";

    public ExtenderPushEntry(int seq, ApiCall call) {
        this.seq = seq;
        this.callUid = call.callUid;
        this.sessionEpoch = call.sessionEpoch;
        this.groupId = call.groupId;
        this.callIndex = call.index;
        this.groupPath = call.displayName();
        this.excelStt = call.excelStt;
        this.capture = call.capture;
        this.method = call.capture.method;
        this.endpoint = call.displayPath();
        this.paramsSummary = call.capture.paramCount() + " (" + call.capture.paramSignature() + ")";
        this.originalStatus = call.capture.statusCode;
        this.notesSummary = call.notesSummary();
        this.apiCode = call.getApiCode();
        this.operationId = call.getOperationId();
        this.apiNameVi = call.getApiNameVi();
        this.categoryLabel = call.getCategory().labelVi;
        this.held = call.isHeld();
        this.holdMode = call.capture.holdMode;
        this.causedByLabel = call.getCausedByLabel();
        this.stateChanging = call.isStateChanging();
        this.identityLabel = call.capture.getIdentityLabel();
        this.fileKind = call.capture.getResourceKind();
        this.actionName = call.capture.isStaticFile() ? "" : call.getActionName();
    }

    public String getRefreshedHeaders() {
        return refreshedHeaders;
    }

    public void setRefreshedHeaders(String refreshedHeaders) {
        this.refreshedHeaders = refreshedHeaders != null ? refreshedHeaders : "";
    }

    /** "HTTP gốc" display: real status, or "GIỮ" for actions held at proxy during crawl. */
    public String originalStatusLabel() {
        return held ? "GIỮ LẠI" : String.valueOf(originalStatus);
    }

    /**
     * Push verdict the tester checks before trusting the row in Logger++/Elastic:
     * OK 2xx, redirect, lost session (401/403), client/server error, or no response.
     */
    public String verdict() {
        if (status != Status.SENT) {
            return status == Status.FAILED ? "Lỗi gửi" : "-";
        }
        int st = pushedHttpStatus;
        String base;
        if (st <= 0) {
            base = "Không có phản hồi";
        } else if (st < 300) {
            base = "OK " + st;
        } else if (st < 400) {
            base = "Chuyển hướng " + st;
        } else if (st == 401 || st == 403) {
            base = "Mất phiên/quyền " + st;
        } else if (st < 500) {
            base = "Lỗi client " + st;
        } else {
            base = "Lỗi server " + st;
        }
        if (!held && originalStatus > 0 && st > 0 && st != originalStatus) {
            base += " (gốc " + originalStatus + ")";
        }
        return base;
    }

    /** True when the pushed status is 2xx (what the tester expects for a clean Logger++ row). */
    public boolean isVerdictOk() {
        return status == Status.SENT && pushedHttpStatus >= 200 && pushedHttpStatus < 300;
    }

    public synchronized boolean isSelected() {
        return selected;
    }

    public synchronized void setSelected(boolean selected) {
        this.selected = selected;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public int getPushedHttpStatus() {
        return pushedHttpStatus;
    }

    public void setPushedHttpStatus(int pushedHttpStatus) {
        this.pushedHttpStatus = pushedHttpStatus;
    }

    public String getPushedAtText() {
        return pushedAtText;
    }

    public void setPushedAtText(String pushedAtText) {
        this.pushedAtText = pushedAtText != null ? pushedAtText : "-";
    }

    public String getErrorText() {
        return errorText;
    }

    public void setErrorText(String errorText) {
        this.errorText = errorText != null ? errorText : "";
    }

    /** Metadata attached strictly as Burp Annotations (Comment), zero change to HTTP wire bytes. */
    public String buildBurpComment() {
        StringBuilder sb = new StringBuilder();
        sb.append("[theMythOfCrawl] ").append(groupPath);
        if (!apiCode.isEmpty()) {
            sb.append(" | ").append(apiCode).append(' ').append(operationId).append(" | ").append(apiNameVi);
        }
        if (!actionName.isEmpty()) {
            sb.append(" | Thao tác: ").append(actionName);
        }
        if (!identityLabel.isEmpty()) {
            sb.append(" | Tài khoản: ").append(identityLabel);
        }
        if (!fileKind.isEmpty() && !"HTML".equals(fileKind)) {
            sb.append(" | File ").append(fileKind);
        }
        if (held) {
            sb.append(" | Bị giữ lại lúc crawl (").append(CapturedApiEntry.friendlyHoldMode(holdMode)).append(")");
        }
        if (!causedByLabel.isEmpty()) {
            sb.append(" | chạy theo sau ").append(causedByLabel);
        }
        if (!excelStt.isEmpty()) {
            sb.append(" | STT:").append(excelStt);
        }
        if (!notesSummary.isEmpty()) {
            sb.append(" | NOTE:").append(notesSummary);
        }
        return sb.toString();
    }
}
