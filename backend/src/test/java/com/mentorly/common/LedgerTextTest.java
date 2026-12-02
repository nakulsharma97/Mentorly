package com.mentorly.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Ledger descriptions are built from user text; a too-long value must be
 * shortened instead of failing the surrounding booking/payout transaction.
 */
class LedgerTextTest {

    @Test
    void keepsShortTextUnchanged() {
        assertEquals("Session booking: Java", LedgerText.description("Session booking: Java"));
    }

    @Test
    void trimsSurroundingWhitespace() {
        assertEquals("Session booking: Java", LedgerText.description("  Session booking: Java  "));
    }

    @Test
    void truncatesToTheColumnWidth() {
        String longTitle = "x".repeat(600);
        String result = LedgerText.description("Session payout: " + longTitle);

        assertEquals(LedgerText.MAX_DESCRIPTION_LENGTH, result.length());
        assertEquals(500, LedgerText.MAX_DESCRIPTION_LENGTH);
    }

    @Test
    void aFullLengthTitleFitsInTheDescription() {
        // "Session payout: " (16) + 150-char title + " (after 10% platform fee)" (27)
        String title = "t".repeat(150);
        String description = "Session payout: " + title + " (after 10% platform fee)";

        assertEquals(description.length(), LedgerText.description(description).length());
    }

    @Test
    void nullBecomesEmpty() {
        assertEquals("", LedgerText.description(null));
    }

    @Test
    void neverSplitsASurrogatePair() {
        String text = "a".repeat(499) + "\uD83D\uDE00"; // emoji occupies two chars
        String result = LedgerText.truncate(text, 500);

        assertEquals(499, result.length());
    }
}
