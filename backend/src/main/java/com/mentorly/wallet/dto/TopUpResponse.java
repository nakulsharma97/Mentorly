package com.mentorly.wallet.dto;

import com.mentorly.wallet.WalletTopUp;
import com.mentorly.wallet.WalletTopUpStatus;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * Public shape of a wallet top-up.
 *
 * <p>The entity used to be returned directly, which serialized the owning
 * {@code User} row (email, phone, verification columns) and the raw gateway
 * ids. The browser only needs the order it must reference, the amount, the
 * status and the curated {@link com.mentorly.payment.dto.PaymentResponse.Checkout}
 * handoff for the payment widget.
 */
public record TopUpResponse(
        Long id,
        String orderId,
        String gateway,
        BigDecimal amount,
        String currency,
        WalletTopUpStatus status,
        boolean walletCredited,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        com.mentorly.payment.dto.PaymentResponse.Checkout checkout) {

    public static TopUpResponse from(WalletTopUp topUp) {
        if (topUp == null) {
            return null;
        }
        return new TopUpResponse(
                topUp.getId(),
                topUp.getOrderId(),
                topUp.getGateway(),
                topUp.getAmount(),
                topUp.getCurrency(),
                topUp.getStatus(),
                topUp.isWalletCredited(),
                topUp.getCreatedAt(),
                topUp.getUpdatedAt(),
                topUp.getCheckout());
    }
}
