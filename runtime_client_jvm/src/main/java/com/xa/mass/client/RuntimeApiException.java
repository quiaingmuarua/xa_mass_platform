package com.xa.mass.client;

import java.util.Map;

/** An HTTP, delivery or invalid-response failure. Response content is excluded from the message. */
public final class RuntimeApiException extends RuntimeException {
    private final int status;
    private final Integer code;
    private final String requestId;
    private final String taskId;
    private final boolean outcomeUnconfirmed;
    private final Map<String, Object> details;

    RuntimeApiException(String message, int status, boolean outcomeUnconfirmed,
                        Map<String, Object> details, String responseRequestId) {
        super(message);
        this.status = status;
        Object rawCode = details.get("code");
        this.code = rawCode instanceof Long value && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE
                ? value.intValue() : null;
        this.requestId = details.get("requestId") instanceof String value ? value : responseRequestId;
        this.taskId = details.get("taskId") instanceof String value ? value : null;
        this.outcomeUnconfirmed = outcomeUnconfirmed;
        this.details = details;
    }

    /** HTTP status, or zero when the client could not obtain a complete HTTP response. */
    public int status() { return status; }
    public Integer code() { return code; }
    public String requestId() { return requestId; }
    public String taskId() { return taskId; }
    /** A mutation may already have committed. Reconcile using its original identities. */
    public boolean outcomeUnconfirmed() { return outcomeUnconfirmed; }
    /** Parsed error fields, including known progress on a partial import. Treat as application data. */
    public Map<String, Object> details() { return details; }
}
