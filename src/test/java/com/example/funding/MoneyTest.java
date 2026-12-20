package com.example.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.funding.domain.AppException;
import com.example.funding.domain.ErrorCode;
import com.example.funding.domain.Money;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** BR-2, A-4: exact cents, positive, never rounded. */
class MoneyTest {

    @ParameterizedTest
    @CsvSource({"300,30000", "300.00,30000", "300.5,30050", "0.01,1", "9999999.99,999999999", "007.10,710"})
    void parsesExactCents(String text, long cents) {
        assertEquals(cents, Money.parseCents(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "-5", "10.001", "abc", "1e3", "", " 5", "5 ", "$5", "1,000", "10000000",
        ".5", "5.", "+5", "５"})
    void rejectsInvalidAmounts(String text) {
        AppException e = assertThrows(AppException.class, () -> Money.parseCents(text));
        assertEquals(ErrorCode.VALIDATION_ERROR, e.code());
    }

    @Test
    void formatsTwoDecimals() {
        assertEquals("0.00", Money.format(0));
        assertEquals("0.01", Money.format(1));
        assertEquals("9700.00", Money.format(970_000));
        assertEquals("9999999.99", Money.format(999_999_999));
    }
}
