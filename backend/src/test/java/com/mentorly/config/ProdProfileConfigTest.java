package com.mentorly.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Guards the payment-key experiments that must never be silently downgraded in
 * production. A mis-nested key is invisible to every other test because the
 * adapter falls back to the safe default of the base profile.
 */
class ProdProfileConfigTest {

    private StandardEnvironment prodEnvironment() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("prod", new ClassPathResource("application-prod.yml"))
                .forEach(source -> env.getPropertySources().addLast(source));
        return env;
    }

    @Test
    void prodRefusesToBootWithPlaceholderStripeKeys() throws Exception {
        StandardEnvironment env = prodEnvironment();

        // StripeAdapter reads exactly this key; the guarantee is what stops a
        // deploy with STRIPE_SECRET_KEY unset from serving a skeleton key.
        assertEquals(Boolean.TRUE,
                env.getProperty("app.payment.stripe.fail-on-placeholder", Boolean.class),
                "prod must fail fast when Stripe keys are placeholders");

        // The guard used to live here, under rate-limit, where nothing reads it.
        assertNull(env.getProperty("app.rate-limit.payment.stripe.fail-on-placeholder"));
    }

    @Test
    void prodKeepsTheRazorpayPlaceholderGuard() throws Exception {
        StandardEnvironment env = prodEnvironment();

        assertEquals(Boolean.TRUE,
                env.getProperty("app.payment.razorpay.fail-on-placeholder", Boolean.class));
    }
}
