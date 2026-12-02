package com.mentorly.common;

/**
 * Text helpers for the wallet ledger.
 *
 * <p>Ledger descriptions are built from user-supplied text (session titles,
 * withdrawal notes). The column is narrower than a session title plus its
 * prefix, so an untruncated description made accepting a booking or releasing
 * escrow fail with a database error. Every ledger write goes through
 * {@link #description(String)}, which keeps the text inside the column.
 */
public final class LedgerText {

    /** Must match {@code wallet_ledger_entries.description} (widened in V83). */
    public static final int MAX_DESCRIPTION_LENGTH = 500;

    private LedgerText() {
    }

    /**
     * Truncates {@code text} to at most {@code max} characters, never splitting
     * a surrogate pair (which would store an invalid character).
     */
    public static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (max <= 0) {
            return "";
        }
        if (trimmed.length() <= max) {
            return trimmed;
        }
        int end = max;
        if (end > 0 && Character.isHighSurrogate(trimmed.charAt(end - 1))) {
            end--;
        }
        return trimmed.substring(0, end);
    }

    /** Truncates a ledger description to the column width. */
    public static String description(String text) {
        return truncate(text, MAX_DESCRIPTION_LENGTH);
    }
}
