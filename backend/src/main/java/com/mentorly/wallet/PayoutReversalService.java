package com.mentorly.wallet;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;

import java.math.BigDecimal;

/**
 * Applies a failed-payout reversal exactly once.
 *
 * <p>The user lock is taken before reading the balance so the reversal is
 * serialized with every other wallet write for that user.</p>
 */
@Service
@RequiredArgsConstructor
public class PayoutReversalService {

    private final WalletLedgerEntryRepository ledgerRepository;
    private final UserRepository userRepository;

    @Transactional
    public void reverseFailedPayout(Long ledgerEntryId, String reason) {
        WalletLedgerEntry unlockedEntry = ledgerRepository.findById(ledgerEntryId).orElse(null);
        if (unlockedEntry == null || unlockedEntry.getUser() == null) {
            return;
        }

        User user = userRepository.findByIdWithLock(unlockedEntry.getUser().getId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        WalletLedgerEntry entry = ledgerRepository.findByIdWithLock(ledgerEntryId).orElse(null);
        // FAILED is terminal. COMPLETED is deliberately NOT terminal here: a
        // gateway can reverse an already-settled transfer (Stripe sends
        // transfer.reversed after transfer.created), and refusing that reversal
        // would keep the mentor's money on the platform. The PAYOUT_REVERSAL
        // existence check below still guarantees exactly one compensating entry.
        if (entry == null || entry.getType() != WalletTransactionType.WITHDRAWAL
                || entry.getPayoutStatus() == PayoutStatus.FAILED) {
            return;
        }

        boolean alreadyReversed = ledgerRepository
                .existsByReferenceTypeAndReferenceId("PAYOUT_REVERSAL", ledgerEntryId);
        entry.setPayoutStatus(PayoutStatus.FAILED);
        ledgerRepository.save(entry);
        if (alreadyReversed) {
            return;
        }

        BigDecimal currentBalance = ledgerRepository
                .findFirstByUserIdOrderByCreatedAtDescIdDesc(user.getId())
                .map(WalletLedgerEntry::getBalanceAfter)
                .orElse(BigDecimal.ZERO);

        WalletLedgerEntry reversal = new WalletLedgerEntry();
        reversal.setUser(user);
        reversal.setType(WalletTransactionType.REFUND);
        reversal.setAmount(entry.getAmount().abs());
        reversal.setBalanceAfter(currentBalance.add(entry.getAmount().abs()));
        reversal.setCurrency(entry.getCurrency());
        reversal.setDescription(com.mentorly.common.LedgerText.description(
                reason == null || reason.isBlank() ? "Reversal for failed payout" : reason));
        reversal.setReferenceType("PAYOUT_REVERSAL");
        reversal.setReferenceId(ledgerEntryId);
        ledgerRepository.save(reversal);
    }
}
