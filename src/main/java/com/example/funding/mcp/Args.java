package com.example.funding.mcp;

import com.example.funding.domain.AppException;
import com.example.funding.domain.Money;
import com.example.funding.domain.RequestStatus;
import java.math.BigInteger;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Strict tool-argument validation (SPEC §2 "Validation", SEC-4). Mirrors the published input
 * schemas: unknown keys, wrong JSON types and out-of-range values are VALIDATION_ERROR.
 * The SDK's own schema validation is disabled so that auth and role checks always run first
 * and errors use one format (see SPEC §11).
 */
final class Args {

    static final String ID_PATTERN = "^[A-Za-z0-9_-]{1,64}$";
    static final String REFERENCE_PATTERN = "^[A-Za-z0-9._:-]{1,64}$";
    static final String AMOUNT_PATTERN = "^[0-9]{1,7}(\\.[0-9]{1,2})?$";
    static final int MAX_TEXT = 500;
    static final int MAX_QUERY = 100;
    static final int MAX_LIMIT = 200;
    static final int DEFAULT_LIMIT = 50;

    private static final Pattern ID = Pattern.compile(ID_PATTERN);
    private static final Pattern REFERENCE = Pattern.compile(REFERENCE_PATTERN);

    private final Map<String, Object> raw;

    private Args(Map<String, Object> raw) {
        this.raw = raw;
    }

    static Args of(Map<String, Object> arguments, Set<String> allowed) {
        Map<String, Object> raw = arguments == null ? Map.of() : arguments;
        Set<String> unknown = new TreeSet<>(raw.keySet());
        unknown.removeAll(allowed);
        if (!unknown.isEmpty()) {
            throw AppException.validation("unknown argument(s): " + String.join(", ", unknown));
        }
        return new Args(raw);
    }

    String requiredId(String name) {
        return id(name, requiredString(name));
    }

    String optionalId(String name) {
        String value = optionalString(name);
        return value == null ? null : id(name, value);
    }

    private static String id(String name, String value) {
        if (!ID.matcher(value).matches()) {
            throw AppException.validation(name + " must match " + ID_PATTERN);
        }
        return value;
    }

    String requiredReference(String name) {
        String value = requiredString(name);
        if (!REFERENCE.matcher(value).matches()) {
            throw AppException.validation(name + " must match " + REFERENCE_PATTERN);
        }
        return value;
    }

    long requiredAmountCents(String name) {
        return Money.parseCents(requiredString(name));
    }

    /** Required single-line text, trimmed, 1..max code points (A-2). */
    String requiredText(String name, int max) {
        String value = text(name, requiredString(name), max);
        if (value.isEmpty()) {
            throw AppException.validation(name + " must not be blank");
        }
        return value;
    }

    /** Optional single-line text, trimmed; blank becomes absent (null). */
    String optionalText(String name, int max) {
        String value = optionalString(name);
        if (value == null) {
            return null;
        }
        value = text(name, value, max);
        return value.isEmpty() ? null : value;
    }

    private static String text(String name, String value, int max) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029') {
                throw AppException.validation(name + " must be single-line text without control characters");
            }
        }
        String trimmed = value.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > max) {
            throw AppException.validation(name + " must be at most " + max + " characters");
        }
        return trimmed;
    }

    RequestStatus optionalStatus(String name) {
        String value = optionalString(name);
        if (value == null) {
            return null;
        }
        for (RequestStatus s : RequestStatus.values()) {
            if (s.name().equals(value)) {
                return s;
            }
        }
        throw AppException.validation(name + " must be one of PENDING, APPROVED, REJECTED, PAID");
    }

    int limit() {
        return integer("limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
    }

    int offset() {
        return integer("offset", 0, 0, Integer.MAX_VALUE);
    }

    private int integer(String name, int defaultValue, int min, int max) {
        if (!raw.containsKey(name)) {
            return defaultValue;
        }
        Object value = raw.get(name);
        long n;
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            n = ((Number) value).longValue();
        } else if (value instanceof BigInteger) {
            throw AppException.validation(name + " is out of range");
        } else {
            throw AppException.validation(name + " must be an integer");
        }
        if (n < min || n > max) {
            throw AppException.validation(name + " must be between " + min + " and " + max);
        }
        return (int) n;
    }

    private String requiredString(String name) {
        String value = optionalString(name);
        if (value == null) {
            throw AppException.validation(name + " is required");
        }
        return value;
    }

    private String optionalString(String name) {
        if (!raw.containsKey(name)) {
            return null;
        }
        Object value = raw.get(name);
        if (!(value instanceof String s)) {
            throw AppException.validation(name + " must be a JSON string");
        }
        return s;
    }
}
