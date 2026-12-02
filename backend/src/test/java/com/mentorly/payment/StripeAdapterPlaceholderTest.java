package com.mentorly.payment;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Stripe must fail fast like Razorpay: a production/staging deployment with a
 * blank or placeholder secret must abort startup instead of accepting payments
 * that silently cannot be captured.
 */
class StripeAdapterPlaceholderTest {

    private StripeAdapter adapter(String secretKey, String webhookSecret,
            String connectWebhookSecret, boolean failOnPlaceholder) {
        StripeAdapter adapter = new StripeAdapter();
        ReflectionTestUtils.setField(adapter, "secretKey", secretKey);
        ReflectionTestUtils.setField(adapter, "webhookSecret", webhookSecret);
        ReflectionTestUtils.setField(adapter, "connectWebhookSecret", connectWebhookSecret);
        ReflectionTestUtils.setField(adapter, "failOnPlaceholder", failOnPlaceholder);
        return adapter;
    }

    @Test
    void placeholderSecretsAbortStartup() {
        StripeAdapter adapter = adapter("sk_test_xxxxxxxxxxxx", "whsec_test_secret",
                "whsec_test_connect_secret", true);

        assertThrows(IllegalStateException.class, adapter::validateKeys);
    }

    @Test
    void blankSecretsAbortStartup() {
        StripeAdapter adapter = adapter("", " ", "",
                true);

        assertThrows(IllegalStateException.class, adapter::validateKeys);
    }

    @Test
    void realKeysStartNormally() {
        StripeAdapter adapter = adapter("sk_test_real_key", "whsec_real_secret",
                "whsec_real_connect_secret", true);

        assertDoesNotThrow(adapter::validateKeys);
    }

    @Test
    void placeholdersOnlyWarnWhenFailFastIsDisabled() {
        StripeAdapter adapter = adapter("sk_test_xxxxxxxxxxxx", "whsec_test_secret",
                "whsec_test_connect_secret", false);

        assertDoesNotThrow(adapter::validateKeys);
    }
}
