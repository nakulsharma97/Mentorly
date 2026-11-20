package com.mentorly.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SecretComparisonTest {

    @Test
    void identicalSecretsMatch() {
        assertTrue(SecretComparison.constantTimeEquals("d2f5e8a1", "d2f5e8a1"));
    }

    @Test
    void differentSecretsWithTheSameLengthDoNotMatch() {
        assertFalse(SecretComparison.constantTimeEquals("d2f5e8a1", "d2f5e8a2"));
    }

    @Test
    void differentLengthsDoNotMatch() {
        assertFalse(SecretComparison.constantTimeEquals("d2f5e8a1", "d2f5e8a1ff"));
    }

    @Test
    void nullOnEitherSideNeverMatches() {
        assertFalse(SecretComparison.constantTimeEquals(null, "d2f5e8a1"));
        assertFalse(SecretComparison.constantTimeEquals("d2f5e8a1", null));
        assertFalse(SecretComparison.constantTimeEquals(null, null));
    }

    @Test
    void comparisonIsCaseSensitive() {
        assertFalse(SecretComparison.constantTimeEquals("D2F5E8A1", "d2f5e8a1"));
    }
}
