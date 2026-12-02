package com.mentorly.wallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The top-up modal needs a gateway order id (Razorpay) or a client secret
 * (Stripe). The raw gateway response map is not serialized, so the entity must
 * expose a curated {@code checkout} object — without it the wallet top-up
 * checkout could never open for either gateway.
 */
class WalletTopUpCheckoutTest {

    private static WalletTopUp topUp(Map<String, Object> gatewayResponse) {
        return WalletTopUp.builder()
                .id(3L)
                .orderId("TOPUP_INTERNAL_3")
                .gateway("razorpay")
                .amount(new BigDecimal("500.00"))
                .currency("INR")
                .gatewayResponse(gatewayResponse)
                .build();
    }

    @Test
    void razorpayTopUpExposesTheOrderIdAndAmount() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("id", "order_TOPUP123");
        raw.put("amount", 50000);

        var checkout = topUp(raw).getCheckout();

        assertEquals("order_TOPUP123", checkout.gatewayOrderId());
        assertEquals(50000L, checkout.amountMinorUnits());
        assertEquals("INR", checkout.currency());
        assertNull(checkout.clientSecret());
    }

    @Test
    void stripeTopUpExposesTheClientSecret() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("id", "pi_TOPUP");
        raw.put("client_secret", "pi_TOPUP_secret");

        var checkout = topUp(raw).getCheckout();

        assertEquals("pi_TOPUP", checkout.gatewayOrderId());
        assertEquals("pi_TOPUP_secret", checkout.clientSecret());
        // Falls back to the stored amount in minor units when the gateway omits it.
        assertEquals(50000L, checkout.amountMinorUnits());
    }

    @Test
    void noGatewayHandoffMeansNoCheckout() {
        assertNull(topUp(null).getCheckout());
        assertNull(topUp(Map.of()).getCheckout());
    }

    @Test
    void theSerializedTopUpCarriesCheckoutButNotTheRawGatewayMap() throws Exception {
        Map<String, Object> raw = new HashMap<>();
        raw.put("id", "order_TOPUP123");
        raw.put("amount", 50000);
        raw.put("notes", Map.of("secret", "internal"));

        String json = new ObjectMapper().findAndRegisterModules()
                .writeValueAsString(topUp(raw));

        assertFalse(json.contains("gatewayResponse"), json);
        assertFalse(json.contains("internal"), json);
        assertTrue(json.contains("\"checkout\""), json);
        assertTrue(json.contains("order_TOPUP123"), json);
    }
}
