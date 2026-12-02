package com.mentorly.payment.dto;

import com.mentorly.common.Money;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentStatus;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * A payment as returned to the browser.
 *
 * <p>The entity used to be serialized directly, shipping the raw gateway response
 * map (order payload, notes, gateway internals), the gateway payment id and the
 * internal order reference on every payment call. This DTO keeps only what the
 * client acts on — the payment's own state and a {@link Checkout} handoff that
 * carries exactly the values the payment widgets need.
 */
public record PaymentResponse(
        Long id,
        Long sessionId,
        BigDecimal amount,
        String currency,
        PaymentStatus status,
        String gateway,
        String orderId,
        BigDecimal refundedAmount,
        OffsetDateTime createdAt,
        Checkout checkout) {

    /**
     * What the Razorpay/Stripe widget needs to open: the gateway order (or
     * payment-intent) id, the amount in minor units, the currency, and the Stripe
     * client secret. Null when the payment has no live gateway handoff (already
     * verified, refunded, wallet escrow, …).
     */
    public record Checkout(
            String gatewayOrderId,
            Long amountMinorUnits,
            String currency,
            String clientSecret) {
    }

    public static PaymentResponse from(Payment payment) {
        if (payment == null) {
            return null;
        }
        Map<String, Object> raw = payment.getGatewayResponse();
        String gatewayOrderId = firstNonBlank(
                asString(raw, "id"),
                payment.getGatewayOrderId());

        Long amountMinorUnits = asLong(raw, "amount");
        if (amountMinorUnits == null && payment.getAmount() != null) {
            amountMinorUnits = Money.toMinorUnits(payment.getAmount());
        }

        String checkoutCurrency = firstNonBlank(asString(raw, "currency"), payment.getCurrency());
        String clientSecret = asString(raw, "client_secret");

        Checkout checkout = (gatewayOrderId == null && clientSecret == null)
                ? null
                : new Checkout(gatewayOrderId, amountMinorUnits, checkoutCurrency, clientSecret);

        return new PaymentResponse(
                payment.getId(),
                payment.getSessionId(),
                payment.getAmount(),
                payment.getCurrency(),
                payment.getStatus(),
                payment.getGateway(),
                payment.getOrderId(),
                payment.getRefundedAmount(),
                payment.getCreatedAt(),
                checkout);
    }

    private static String asString(Map<String, Object> raw, String key) {
        if (raw == null) {
            return null;
        }
        Object value = raw.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static Long asLong(Map<String, Object> raw, String key) {
        if (raw == null) {
            return null;
        }
        Object value = raw.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second != null && !second.isBlank() ? second : null;
    }
}
