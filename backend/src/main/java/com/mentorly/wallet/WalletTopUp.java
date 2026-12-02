package com.mentorly.wallet;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mentorly.user.User;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * Tracks a real-money wallet top-up via Stripe PaymentIntent.
 * <p>
 * This is intentionally separate from {@link com.mentorly.payment.Payment}
 * to keep booking payments and wallet top-ups in distinct tables — the
 * booking payment table has non-nullable mentor/session columns that don't
 * apply here, and many queries filter on the payments table for booking
 * lifecycle logic.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "wallet_top_ups")
public class WalletTopUp {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Never serialized: the endpoint already knows the caller, and the full user profile must not leak. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "order_id", nullable = false, unique = true)
    private String orderId;

    @Builder.Default
    @Column(nullable = false)
    private String gateway = "stripe";

    @Column(name = "gateway_payment_id")
    private String gatewayPaymentId;

    @Column(name = "gateway_order_id")
    private String gatewayOrderId;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Builder.Default
    @Column(nullable = false)
    private String currency = "INR";

    @Enumerated(EnumType.STRING)
    @Builder.Default
    @Column(nullable = false)
    private WalletTopUpStatus status = WalletTopUpStatus.INITIATED;

    @Builder.Default
    @Column(name = "wallet_credited", nullable = false)
    private boolean walletCredited = false;

    @Builder.Default
    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();

    @Builder.Default
    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt = OffsetDateTime.now();

    // Transient — carries Stripe client_secret to the frontend
    @JsonIgnore
    @jakarta.persistence.Transient
    private Map<String, Object> gatewayResponse;

    public void setGatewayResponse(Map<String, Object> gatewayResponse) {
        this.gatewayResponse = gatewayResponse;
    }

    public Map<String, Object> getGatewayResponse() {
        return gatewayResponse;
    }

    /**
     * Curated gateway handoff for the checkout widget.
     *
     * <p>The raw gateway response map is never serialized; the browser gets only
     * the gateway order/payment-intent id, the amount in minor units, the
     * currency and (Stripe) the client secret — the same shape as
     * {@link com.mentorly.payment.dto.PaymentResponse.Checkout}. Without this the
     * wallet top-up modal had no order id and no client secret, so both gateways
     * could not open a checkout.
     */
    @com.fasterxml.jackson.annotation.JsonProperty("checkout")
    public com.mentorly.payment.dto.PaymentResponse.Checkout getCheckout() {
        Map<String, Object> raw = gatewayResponse;
        String orderId = raw == null || raw.get("id") == null ? null : String.valueOf(raw.get("id"));
        if (orderId == null || orderId.isBlank()) {
            orderId = gatewayOrderId;
        }
        String clientSecret = raw == null || raw.get("client_secret") == null
                ? null
                : String.valueOf(raw.get("client_secret"));

        Long amountMinorUnits = null;
        Object rawAmount = raw == null ? null : raw.get("amount");
        if (rawAmount instanceof Number number) {
            amountMinorUnits = number.longValue();
        }
        if (amountMinorUnits == null && amount != null) {
            amountMinorUnits = com.mentorly.common.Money.toMinorUnits(amount);
        }

        if (orderId == null && clientSecret == null) {
            return null;
        }
        return new com.mentorly.payment.dto.PaymentResponse.Checkout(
                orderId,
                amountMinorUnits,
                currency == null || currency.isBlank() ? "INR" : currency,
                clientSecret);
    }
}
