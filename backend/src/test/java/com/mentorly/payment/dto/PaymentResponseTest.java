package com.mentorly.payment.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checkout needs the gateway order id, the amount in minor units, the currency
 * and the Stripe client secret — nothing else from the gateway response may
 * reach the browser.
 */
class PaymentResponseTest {

    private static Payment payment(String gateway, Map<String, Object> gatewayResponse) {
        return Payment.builder()
                .id(7L)
                .sessionId(42L)
                .orderId("ORDER_INTERNAL_7")
                .learnerId(1L)
                .mentorId(2L)
                .amount(new BigDecimal("100.00"))
                .currency("INR")
                .status(PaymentStatus.INITIATED)
                .gateway(gateway)
                .gatewayResponse(gatewayResponse)
                .build();
    }

    @Test
    void razorpayHandsOffTheOrderIdAmountAndCurrency() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("id", "order_ABC123");
        raw.put("amount", 10000);
        raw.put("currency", "INR");

        PaymentResponse response = PaymentResponse.from(payment("razorpay", raw));

        assertEquals("order_ABC123", response.checkout().gatewayOrderId());
        assertEquals(10000L, response.checkout().amountMinorUnits());
        assertEquals("INR", response.checkout().currency());
        assertNull(response.checkout().clientSecret());
    }

    @Test
    void stripeHandsOffTheClientSecret() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("id", "pi_123");
        raw.put("client_secret", "pi_123_secret_456");
        raw.put("amount", 10000);

        PaymentResponse response = PaymentResponse.from(payment("stripe", raw));

        assertEquals("pi_123", response.checkout().gatewayOrderId());
        assertEquals("pi_123_secret_456", response.checkout().clientSecret());
    }

    @Test
    void amountFallsBackToTheStoredAmountWhenTheGatewaySaysNothing() {
        PaymentResponse response = PaymentResponse.from(payment("razorpay", null));

        assertNull(response.checkout());
        // No gateway handoff, but the stored payment is still fully described.
        assertEquals(new BigDecimal("100.00"), response.amount());
        assertEquals("INR", response.currency());
    }

    @Test
    void aVerifiedPaymentHasNoCheckoutHandoffEvenIfTheMapIsEmpty() {
        Payment verified = payment("razorpay", Map.of());
        verified.setStatus(PaymentStatus.ESCROWED);
        verified.setGatewayOrderId(null);

        assertNull(PaymentResponse.from(verified).checkout());
    }

    @Test
    void theSerializedPayloadCarriesNoGatewayInternals() throws Exception {
        Map<String, Object> raw = new HashMap<>();
        raw.put("id", "order_ABC123");
        raw.put("amount", 10000);
        raw.put("notes", Map.of("internal", "secret"));

        Payment source = payment("razorpay", raw);
        source.setPaymentId("pay_XYZ");
        source.setSignature("hmac-secret");

        String json = new ObjectMapper().findAndRegisterModules()
                .writeValueAsString(PaymentResponse.from(source));

        assertFalse(json.contains("gatewayResponse"), json);
        assertFalse(json.contains("pay_XYZ"), json);
        assertFalse(json.contains("hmac-secret"), json);
        assertFalse(json.contains("internal"), json);
        assertTrue(json.contains("order_ABC123"), json);
        assertTrue(json.contains("\"status\":\"INITIATED\""), json);
    }
}
