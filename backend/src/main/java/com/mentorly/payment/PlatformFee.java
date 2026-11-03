package com.mentorly.payment;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Single place for the platform-fee arithmetic used by every payout path
 * (booking escrow release and admin release).
 *
 * <p>The percentage itself comes from the
 * {@code app.booking.platform-fee-percent} property (default {@value #DEFAULT_PERCENT_TEXT}),
 * so the old hardcoded {@code 0.10} no longer appears in the money code.
 */
public final class PlatformFee {

    /** Default percentage, kept identical to the previous hardcoded 10%. */
    public static final String DEFAULT_PERCENT_TEXT = "10";

    public static final BigDecimal DEFAULT_PERCENT = new BigDecimal(DEFAULT_PERCENT_TEXT);

    private PlatformFee() {
    }

    /**
     * Fee charged on a gross amount, rounded to paise.
     */
    public static BigDecimal fee(BigDecimal gross, BigDecimal percent) {
        BigDecimal safeGross = gross == null ? BigDecimal.ZERO : gross;
        BigDecimal safePercent = percent == null ? DEFAULT_PERCENT : percent;
        return safeGross.multiply(safePercent)
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    /**
     * Amount the mentor receives after the platform fee.
     */
    public static BigDecimal net(BigDecimal gross, BigDecimal percent) {
        BigDecimal safeGross = gross == null ? BigDecimal.ZERO : gross;
        return safeGross.subtract(fee(safeGross, percent)).setScale(2, RoundingMode.HALF_UP);
    }
}
