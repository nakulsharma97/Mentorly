package com.mentorly.wallet;

import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;

/**
 * Owns the database transaction that reserves a withdrawal.
 */
@Service
@RequiredArgsConstructor
public class WalletWithdrawalTransactionService {

    private final WalletLedgerEntryRepository ledgerRepository;
    private final UserRepository userRepository;
    private final WalletWithdrawalIdempotencyKeyRepository idempotencyKeyRepository;

    @Transactional
    public WithdrawalPreparation prepare(User currentUser, WalletService.WithdrawRequest request,
            String idempotencyKey) {
        User lockedUser = userRepository.findByIdWithLock(currentUser.getId())
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        validate(request);
        String requestHash = computeRequestHash(request);
        WalletWithdrawalIdempotencyKey existingKey =
                idempotencyKeyRepository.findByUserIdAndIdempotencyKey(lockedUser.getId(), idempotencyKey)
                        .orElse(null);
        if (existingKey != null && existingKey.getLedgerEntry() != null) {
            if (!requestHash.equals(existingKey.getRequestHash())) {
                throw new IllegalArgumentException("Idempotency key reuse with different payload");
            }
            return new WithdrawalPreparation(existingKey.getLedgerEntry(), true);
        }

        BigDecimal currentBalance = ledgerRepository
                .findFirstByUserIdOrderByCreatedAtDescIdDesc(lockedUser.getId())
                .map(WalletLedgerEntry::getBalanceAfter)
                .orElse(BigDecimal.ZERO);
        if (request.amount().compareTo(currentBalance) > 0) {
            throw new IllegalArgumentException("Insufficient wallet balance for withdrawal");
        }

        List<WalletLedgerEntry> recentWithdrawals =
                ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(lockedUser.getId());
        boolean hasDuplicatePending = recentWithdrawals.stream()
                .limit(5)
                .anyMatch(e -> e.getType() == WalletTransactionType.WITHDRAWAL
                        && e.getPayoutStatus() == PayoutStatus.PENDING
                        && e.getAmount().abs().compareTo(request.amount()) == 0
                        && e.getCreatedAt() != null
                        && OffsetDateTime.now().minusMinutes(5).isBefore(e.getCreatedAt()));
        if (hasDuplicatePending) {
            throw new IllegalArgumentException(
                    "A withdrawal of this amount is already being processed. Please wait.");
        }

        WalletLedgerEntry entry = new WalletLedgerEntry();
        entry.setUser(lockedUser);
        entry.setType(WalletTransactionType.WITHDRAWAL);
        entry.setAmount(request.amount().negate());
        entry.setBalanceAfter(currentBalance.subtract(request.amount()));
        entry.setCurrency("INR");
        entry.setDescription(request.description() != null && !request.description().isBlank()
                ? request.description() : "Wallet withdrawal to bank account");
        entry.setReferenceType("WITHDRAWAL");
        entry.setPayoutStatus(PayoutStatus.PENDING);
        entry = ledgerRepository.save(entry);

        WalletWithdrawalIdempotencyKey key = new WalletWithdrawalIdempotencyKey();
        key.setUser(lockedUser);
        key.setIdempotencyKey(idempotencyKey);
        key.setRequestHash(requestHash);
        key.setLedgerEntry(entry);
        try {
            idempotencyKeyRepository.save(key);
        } catch (DataIntegrityViolationException ex) {
            throw new IllegalStateException("Withdrawal idempotency key could not be reserved", ex);
        }
        return new WithdrawalPreparation(entry, false);
    }

    @Transactional
    public WalletLedgerEntry markProcessing(WalletLedgerEntry entry) {
        entry.setPayoutStatus(PayoutStatus.PROCESSING);
        return ledgerRepository.save(entry);
    }

    private static void validate(WalletService.WithdrawRequest request) {
        if (request.amount() == null || request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Withdrawal amount must be greater than zero");
        }
        if (request.amount().compareTo(WalletService.MINIMUM_WITHDRAWAL) < 0) {
            throw new IllegalArgumentException("Minimum withdrawal amount is ₹10.00");
        }
    }

    private static String computeRequestHash(WalletService.WithdrawRequest request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    (request.amount().toPlainString() + "|" + request.description() + "|"
                            + request.paymentMethod()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash withdrawal request", e);
        }
    }

    public record WithdrawalPreparation(WalletLedgerEntry entry, boolean replay) {
    }
}
