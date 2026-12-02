package com.mentorly.wallet.dto;

import com.mentorly.wallet.PayoutStatus;
import com.mentorly.wallet.WalletLedgerEntry;
import com.mentorly.wallet.WalletTransactionType;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * Ledger row as returned to the browser.
 *
 * <p>The entity embeds the owning {@code User}; serializing it leaked the full
 * profile (email, phone, verification state) with every wallet request. Field
 * names match what the wallet page already reads.
 */
public record WalletLedgerEntryDto(
        Long id,
        WalletTransactionType type,
        BigDecimal amount,
        BigDecimal balanceAfter,
        String currency,
        String description,
        String referenceType,
        Long referenceId,
        PayoutStatus payoutStatus,
        OffsetDateTime createdAt) {

    public static WalletLedgerEntryDto from(WalletLedgerEntry entry) {
        return new WalletLedgerEntryDto(
                entry.getId(),
                entry.getType(),
                entry.getAmount(),
                entry.getBalanceAfter(),
                entry.getCurrency(),
                entry.getDescription(),
                entry.getReferenceType(),
                entry.getReferenceId(),
                entry.getPayoutStatus(),
                entry.getCreatedAt());
    }
}
