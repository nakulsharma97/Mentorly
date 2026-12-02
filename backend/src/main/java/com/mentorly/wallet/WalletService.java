package com.mentorly.wallet;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.payout.RazorpayRouteService;
import com.mentorly.payout.StripeConnectService;
import com.mentorly.common.LedgerText;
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

    /** Paged ledger history, newest first (created_at ties broken by id). */
    public org.springframework.data.domain.Page<WalletLedgerEntry> historyPage(
            User user, org.springframework.data.domain.Pageable pageable) {
        return ledgerRepository.findByUserId(user.getId(), pageable);
    }

    /**
     * Money the user may withdraw.
     *
     * <p>Only earnings (minus withdrawals already taken) are withdrawable; card
     * top-ups are spendable on sessions but never cashable, which is what stops a
     * learner from topping up and immediately cashing out. A refunded payout
     * returns as a REFUND entry, so it is counted back in.
     */
    public BigDecimal withdrawableBalance(User user) {
        BigDecimal total = ledgerRepository.sumAmountByUserIdAndTypeIn(
                user.getId(),
                List.of(WalletTransactionType.EARNING, WalletTransactionType.WITHDRAWAL,
                        WalletTransactionType.REFUND));
        if (total == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal balance = balance(user).balance();
        // Never promise more than the account actually holds.
        return total.min(balance).max(BigDecimal.ZERO);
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
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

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
        // Single choke point for every wallet write: a long session title or note
        // must never make a ledger insert fail.
        entry.setDescription(LedgerText.description(request.description()));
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
        if (request.description() != null && request.description().length() > 255) {
            throw new IllegalArgumentException("Withdrawal description must be at most 255 characters");
        }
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
        try {
            withdrawalTransactionService.markProcessing(entry);
        } catch (RuntimeException e) {
            // The gateway may already have accepted the transfer. Keep the
            // committed reservation PENDING so reconciliation can resolve it.
            throw new IllegalStateException(
                    "Payout accepted but its local status could not be saved", e);
        }
        return entry;
    }

    /**
     * Classifies a gateway failure so the caller knows whether the money can be
     * safely returned.
     *
     * <p><strong>Definite</strong> (reversal is safe): a gateway reply with a
     * 4xx status other than 408/429, or a local validation/configuration error
     * thrown before any HTTP request ({@link IllegalArgumentException}, or an
     * {@link IllegalStateException} with no cause, e.g. "payouts are not
     * enabled"). No transfer was created in either case.</p>
     *
     * <p><strong>Ambiguous</strong> (never auto-reverse): timeouts, connection
     * and I/O failures, rate limits, gateway 5xx responses, and anything that
     * cannot be classified. The gateway may have accepted the transfer, so
     * reversing would credit the wallet for money that already left; the
     * reservation stays PENDING for a webhook or reconciliation to settle.</p>
     */
    static boolean isDefiniteFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof java.net.SocketTimeoutException
                    || current instanceof java.net.http.HttpTimeoutException
                    || current instanceof java.util.concurrent.TimeoutException
                    || current instanceof java.net.ConnectException
                    || current instanceof java.net.UnknownHostException
                    || current instanceof java.io.IOException
                    || current instanceof com.stripe.exception.ApiConnectionException
                    || current instanceof com.stripe.exception.RateLimitException) {
                return false;
            }
            if (current instanceof com.stripe.exception.ApiException stripeError) {
                return isDefiniteHttpStatus(stripeError.getStatusCode());
            }
            if (current instanceof com.razorpay.RazorpayException razorpayError) {
                return isDefiniteHttpStatus(razorpayError.getStatusCode());
            }
            if (current instanceof IllegalArgumentException) {
                return true;
            }
            if (current instanceof IllegalStateException && current.getCause() == null) {
                return true;
            }
        }
        // Unknown failure: assume the gateway might have moved money.
        return false;
    }

    private static boolean isDefiniteHttpStatus(Integer statusCode) {
        if (statusCode == null || statusCode == 408 || statusCode == 429) {
            return false;
        }
        return statusCode >= 400 && statusCode < 500;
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
