package com.example.funding.domain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A business-level failure with a stable {@link ErrorCode}. Every rejected call ends in one of
 * these; the write transaction that was open is rolled back before it reaches the client (BR-7).
 */
public final class AppException extends RuntimeException {

    private final ErrorCode code;
    private final Map<String, Object> details;

    public AppException(ErrorCode code, String message) {
        this(code, message, Map.of());
    }

    public AppException(ErrorCode code, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    public ErrorCode code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public static AppException validation(String message) {
        return new AppException(ErrorCode.VALIDATION_ERROR, message);
    }

    public static AppException notFound(String what, String id) {
        return new AppException(ErrorCode.NOT_FOUND, what + " not found: " + id);
    }

    public static AppException invalidState(String message, RequestStatus current) {
        return new AppException(ErrorCode.INVALID_STATE, message, Map.of("currentStatus", current.name()));
    }
}
