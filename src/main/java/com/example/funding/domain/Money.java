package com.example.funding.domain;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/**
 * USD amounts as integer cents (BR-2). Parsing never rounds and never uses floating point:
 * strings must match {@code ^\d{1,7}(\.\d{1,2})?$} and be greater than zero (A-4).
 */
public final class Money {

    public static final long MAX_CENTS = 999_999_999L; // 9,999,999.99

    private static final Pattern AMOUNT = Pattern.compile("^[0-9]{1,7}(\\.[0-9]{1,2})?$");

    private Money() {
    }

    /** Parses a client amount string into cents; throws VALIDATION_ERROR if it is not exact and positive. */
    public static long parseCents(String text) {
        if (text == null || !AMOUNT.matcher(text).matches()) {
            throw AppException.validation(
                    "amount must be a decimal string with up to 7 integer digits and 2 decimals, e.g. \"300.00\"");
        }
        long cents = new BigDecimal(text).movePointRight(2).longValueExact();
        if (cents <= 0) {
            throw AppException.validation("amount must be greater than 0.00");
        }
        return cents;
    }

    /** Formats cents as a 2-decimal string, e.g. 30000 -> "300.00". */
    public static String format(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }
}
