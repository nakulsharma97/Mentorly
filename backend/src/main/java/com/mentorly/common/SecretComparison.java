package com.mentorly.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Constant-time comparison for signatures and other secret material.
 *
 * <p>{@link String#equals(Object)} stops at the first differing character, so the time it takes
 * leaks how much of a guessed signature was correct. Signature comparisons must not do that.
 */
public final class SecretComparison {

    private SecretComparison() {
    }

    /**
     * Compares two secrets without a data-dependent early exit.
     *
     * @param expected the value computed locally (for example the HMAC we derived)
     * @param actual   the value supplied by the caller or the gateway
     * @return {@code true} only when both values are non-null and byte-for-byte identical;
     *         {@code false} for either value missing
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
