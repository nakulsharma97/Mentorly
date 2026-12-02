package com.mentorly.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Money helpers.
 *
 * <p>Gateways take amounts in the smallest currency unit, so code converts with
 * {@code movePointRight(2).longValueExact()}. That throws
 * {@link ArithmeticException} (a 500) for an amount with more than two decimals.
 * All conversions go through {@link #toMinorUnits(BigDecimal)} so a bad amount
 * is a clear client error instead.
 */
public final class Money {

    private Money() {
    }

    /** Converts a rupee amount to paise/cents, rejecting sub-unit precision. */
    public static long toMinorUnits(BigDecimal amount) {
        if (amount == null) {
            throw new IllegalArgumentException("Amount is required");
        }
        try {
            return amount.setScale(2, RoundingMode.UNNECESSARY)
                    .movePointRight(2)
                    .longValueExact();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("Amount must have at most 2 decimal places", ex);
        }
    }
}
