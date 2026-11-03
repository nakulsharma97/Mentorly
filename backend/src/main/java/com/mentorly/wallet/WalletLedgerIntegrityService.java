package com.mentorly.wallet;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only wallet ledger reconciliation.
 *
 * <p>Equivalent SQL for the chain check is:
 * {@code balance_after <> LAG(balance_after, 1, 0) OVER
 * (PARTITION BY user_id ORDER BY created_at, id) + amount}.</p>
 */
@Service
@RequiredArgsConstructor
public class WalletLedgerIntegrityService {

    private final WalletLedgerEntryRepository ledgerRepository;

    @Transactional(readOnly = true)
    public LedgerIntegrityReport reconcileUser(Long userId) {
        List<WalletLedgerEntry> entries = ledgerRepository.findByUserIdOrderByCreatedAtAscIdAsc(userId);
        List<Violation> violations = new ArrayList<>();
        BigDecimal previous = BigDecimal.ZERO;
        BigDecimal total = BigDecimal.ZERO;

        for (WalletLedgerEntry entry : entries) {
            BigDecimal expected = previous.add(entry.getAmount());
            total = total.add(entry.getAmount());
            if (entry.getBalanceAfter().compareTo(expected) != 0) {
                violations.add(new Violation(entry.getId(), "CHAIN_MISMATCH",
                        expected, entry.getBalanceAfter()));
            }
            previous = entry.getBalanceAfter();
        }

        if (!entries.isEmpty() && entries.get(entries.size() - 1).getBalanceAfter().compareTo(total) != 0) {
            WalletLedgerEntry last = entries.get(entries.size() - 1);
            violations.add(new Violation(last.getId(), "TOTAL_MISMATCH", total, last.getBalanceAfter()));
        }
        return new LedgerIntegrityReport(userId, entries.size(), violations);
    }

    public record LedgerIntegrityReport(Long userId, int entryCount, List<Violation> violations) {
        public boolean valid() {
            return violations.isEmpty();
        }
    }

    public record Violation(Long entryId, String type, BigDecimal expected, BigDecimal actual) {
    }
}
