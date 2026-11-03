package com.mentorly.wallet;

import com.mentorly.payout.RazorpayRouteService;
import com.mentorly.payout.StripeConnectService;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * Service implementing wallet business logic.
 */
@Service
@RequiredArgsConstructor
public class WalletService {

    public static final String MINIMUM_WITHDRAWAL_AMOUNT = "10.00";
    public static final BigDecimal MINIMUM_WITHDRAWAL = new BigDecimal(MINIMUM_WITHDRAWAL_AMOUNT);

    private final WalletLedgerEntryRepository ledgerRepository;
    private final UserRepository userRepository;
    @Lazy
    private final StripeConnectService stripeConnectService;
    @Lazy
    private final RazorpayRouteService razorpayRouteService;
    private final WalletWithdrawalTransactionService withdrawalTransactionService;
    private final PayoutReversalService payoutReversalService;

    public List<WalletLedgerEntry> history(User user) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(user.getId());
    }

    public WalletBalance balance(User user) {
        BigDecimal balance = ledgerRepository.findFirstByUserIdOrderByCreatedAtDescIdDesc(user.getId())
                .map(WalletLedgerEntry::getBalanceAfter)
                .orElse(BigDecimal.ZERO);
        return new WalletBalance(balance, "INR");
    }

    @Transactional
    public WalletLedgerEntry addEntry(User currentUser, WalletEntryRequest request) {
        return addEntryForUser(currentUser.getId(), request);
    }

    @Transactional
    public WalletLedgerEntry addEntryForUser(Long userId, WalletEntryRequest request) {
        User user = userRepository.findByIdWithLock(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        BigDecimal currentBalance = balance(user).balance();
        BigDecimal signedAmount = switch (request.type()) {
            case CREDIT, EARNING, REFUND -> request.amount().abs();
            case DEBIT, WITHDRAWAL -> request.amount().signum() >= 0 ? request.amount().negate() : request.amount();
        };
        BigDecimal nextBalance = currentBalance.add(signedAmount);

        if (nextBalance.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Insufficient wallet balance");
        }

        WalletLedgerEntry entry = new WalletLedgerEntry();
        entry.setUser(user);
        entry.setType(request.type());
        entry.setAmount(signedAmount);
        entry.setBalanceAfter(nextBalance);
        entry.setCurrency(request.currency() == null || request.currency().isBlank() ? "INR" : request.currency());
        entry.setDescription(request.description());
        entry.setReferenceType(request.referenceType());
        entry.setReferenceId(request.referenceId());
        return ledgerRepository.save(entry);
    }

    /**
     * Withdraw funds from the user's wallet balance.
     * Reserves the debit and idempotency key before calling a gateway. The
     * gateway call runs without a database transaction or wallet lock.
     */
    public WalletLedgerEntry withdraw(User currentUser, WithdrawRequest request, String idempotencyKey) {
        WalletWithdrawalTransactionService.WithdrawalPreparation preparation =
                withdrawalTransactionService.prepare(currentUser, request, idempotencyKey);
        if (preparation.replay()) {
            return preparation.entry();
        }
        WalletLedgerEntry entry = preparation.entry();

        // Attempt real payout — try Razorpay Route first, then Stripe Connect
        try {
            String selectedGateway = request.paymentMethod() != null && !request.paymentMethod().isBlank()
                    ? request.paymentMethod() : "razorpay";
            if ("razorpay".equalsIgnoreCase(selectedGateway)) {
                entry = razorpayRouteService.processPayout(currentUser, request.amount(), entry);
            } else if ("stripe".equalsIgnoreCase(selectedGateway)) {
                entry = stripeConnectService.transferToMentor(currentUser, request.amount(), entry);
            } else {
                throw new IllegalArgumentException("Unsupported payout method: " + selectedGateway);
            }
        } catch (Exception e) {
            if (isDefiniteFailure(e)) {
                payoutReversalService.reverseFailedPayout(entry.getId(),
                        "Reversal for failed payout (ledger entry: " + entry.getId() + ")");
            }
            throw new IllegalStateException("Payout transfer failed: " + e.getMessage(), e);
        }
        return entry;
    }

    private static boolean isDefiniteFailure(Exception error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof java.net.SocketTimeoutException
                    || current instanceof java.net.http.HttpTimeoutException
                    || current instanceof java.util.concurrent.TimeoutException) {
                return false;
            }
            current = current.getCause();
        }
        String message = error.getMessage();
        return message == null || (!message.toLowerCase(java.util.Locale.ROOT).contains("timeout")
                && !message.toLowerCase(java.util.Locale.ROOT).contains("connection reset"));
    }

/**
 * Immutable data carrier for withdraw request.
 */
    public record WithdrawRequest(
            BigDecimal amount,
            String description,
            String paymentMethod) {
    }

/**
 * Immutable data carrier for wallet balance.
 */
    public record WalletBalance(BigDecimal balance, String currency) {
    }

/**
 * Immutable data carrier for wallet entry request.
 */
    public record WalletEntryRequest(
            WalletTransactionType type,
            BigDecimal amount,
            String currency,
            String description,
            String referenceType,
            Long referenceId) {
    }
}
