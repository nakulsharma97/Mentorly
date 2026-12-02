package com.mentorly.payment;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingRepository;
import com.mentorly.booking.BookingStatus;
import com.mentorly.common.IdempotencyKeySupport;
import com.mentorly.common.exception.UnauthorizedException;
import com.mentorly.notification.NotificationService;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates payment operations using the PaymentGateway strategy pattern.
 * Supports Razorpay and Stripe gateways.
 */
@Service
@RequiredArgsConstructor
public class PaymentService {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository paymentRepository;
    private final BookingRepository bookingRepository;
    private final PaymentIdempotencyKeyRepository idempotencyKeyRepository;
    private final NotificationService notificationService;
    private final MeterRegistry meterRegistry;
    private final List<PaymentGateway> gateways;
    private final PlatformTransactionManager transactionManager;

    /** Attempts for the gateway call only; the order reference is reused between them. */
    private static final int GATEWAY_MAX_ATTEMPTS = 3;
    private static final long GATEWAY_RETRY_DELAY_MILLIS = 100L;

    /**
     * Create a payment order/intent using the specified gateway.
     *
     * <p>Retries are scoped to the gateway call itself (see {@link #createGatewayOrder}): the
     * order reference is generated before that call, so every attempt reuses it and a retry
     * cannot leave a second orphaned order behind. Failures after the gateway has answered
     * (persistence, notifications) are never retried, because retrying them would create a
     * new gateway order for an intent that may already exist.
     */
    public Payment createPaymentOrder(User currentUser, String idempotencyKey, Long bookingId,
            BigDecimal amount, String gatewaySlug) {
        validateLearnerRole(currentUser);
        IdempotencyKeySupport.validate(idempotencyKey);

        String endpoint = "payments.intent";
        String requestHash = String.join("|",
                String.valueOf(bookingId), String.valueOf(amount), gatewaySlug);

        // Check for idempotency replay
        PaymentIdempotencyKey existingKey = checkIdempotency(currentUser.getId(), endpoint, idempotencyKey,
                requestHash);
        if (existingKey != null && existingKey.getPayment() != null) {
            incrementCounter("payment.intent.replay");
            return existingKey.getPayment();
        }

        validatePaymentIntent(currentUser, bookingId, amount);
        PaymentIdempotencyKey racedKey = checkIdempotency(currentUser.getId(), endpoint, idempotencyKey,
                requestHash);
        if (racedKey != null && racedKey.getPayment() != null) {
            incrementCounter("payment.intent.replay");
            return racedKey.getPayment();
        }

        PaymentGateway gateway = resolveGateway(gatewaySlug);
        String orderId = "ORDER_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase();

        Map<String, Object> gatewayResponse = createGatewayOrder(gateway, orderId, amount, gatewaySlug);
        return persistPaymentIntent(currentUser, existingKey, endpoint, idempotencyKey, requestHash,
                bookingId, amount, gatewaySlug, orderId, gatewayResponse);
    }

    @Transactional
    Payment persistPaymentIntent(User currentUser, PaymentIdempotencyKey existingKey, String endpoint,
            String idempotencyKey, String requestHash, Long bookingId, BigDecimal amount,
            String gatewaySlug, String orderId, Map<String, Object> gatewayResponse) {
        Booking booking = bookingRepository.findByIdWithLock(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found"));
        if (!currentUser.getRole().equals(UserRole.ADMIN)
                && !booking.getLearner().getId().equals(currentUser.getId())) {
            throw new IllegalArgumentException("You can only pay for your own booking");
        }
        requirePayableBooking(booking);
        Payment linkedPayment = booking.getPayment();
        if (linkedPayment != null && isSettled(linkedPayment.getStatus())) {
            throw new IllegalArgumentException("This booking has already been paid");
        }
        // Build and save the payment
        Payment payment = Payment.builder()
                .orderId(orderId)
                .paymentId(null) // Will be set on callback
                .signature(null) // Will be set on callback
                .learnerId(booking.getLearner().getId())
                .mentorId(booking.getSession().getMentor().getId())
                .sessionId(booking.getSession().getId())
                .amount(amount)
                .currency("INR")
                .status(PaymentStatus.INITIATED)
                .gateway(gatewaySlug)
                .gatewayOrderId(gatewayResponse.get("id") != null ? gatewayResponse.get("id").toString() : null)
                .createdAt(OffsetDateTime.now())
                .build();

        Payment saved = paymentRepository.save(payment);

        // Link payment to booking. The booking's denormalised payment_status is
        // mirrored as well, so the join/review gates see INITIATED while the
        // gateway capture is still in flight instead of the PENDING default.
        booking.setPayment(saved);
        booking.setPaymentStatus(saved.getStatus());
        bookingRepository.save(booking);

        // Save idempotency key. If a concurrent request with the same key won the
        // race, discard this duplicate intent and return the winner's payment.
        Payment idempotentPayment = saveIdempotencyKey(currentUser, endpoint, idempotencyKey,
                requestHash, saved, existingKey);
        if (idempotentPayment.getId() != null && !idempotentPayment.getId().equals(saved.getId())) {
            booking.setPayment(idempotentPayment);
            booking.setPaymentStatus(idempotentPayment.getStatus());
            bookingRepository.save(booking);
            paymentRepository.delete(saved);
            incrementCounter("payment.intent.replay");
            LOG.info("Idempotency key race resolved to existing payment: id={}",
                    idempotentPayment.getId());
            return idempotentPayment;
        }

        // Store gateway response as a transient field or return alongside
        saved.setGatewayResponse(gatewayResponse);

        incrementCounter("payment.intent.created");
        notifyPaymentUpdate(booking, "Payment initiated",
                "Payment intent created for booking #" + booking.getId());

        LOG.info("Payment order created: id={}, orderId={}, gateway={}, amount={}",
                saved.getId(), orderId, gatewaySlug, amount);

        return saved;
    }

    /**
     * Calls the gateway, retrying only this call. The order reference is created once by the
     * caller, so a retry reuses the same reference instead of orphaning a new order, and the
     * failure is re-thrown once the attempts are exhausted.
     */
    private Map<String, Object> createGatewayOrder(PaymentGateway gateway, String orderId,
            BigDecimal amount, String gatewaySlug) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= GATEWAY_MAX_ATTEMPTS; attempt++) {
            try {
                return gateway.createOrder(orderId, amount, "INR");
            } catch (RuntimeException ex) {
                lastFailure = ex;
                LOG.warn("Gateway order creation failed (attempt {}/{}): gateway={}, orderId={}",
                        attempt, GATEWAY_MAX_ATTEMPTS, gatewaySlug, orderId, ex);
                if (attempt < GATEWAY_MAX_ATTEMPTS) {
                    sleepBeforeRetry(attempt);
                }
            }
        }
        throw lastFailure;
    }

    private void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep((long) GATEWAY_RETRY_DELAY_MILLIS * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying the gateway call", e);
        }
    }

    /**
     * A payment intent may only be created while the booking can still be paid.
     *
     * <p>PENDING (requested, mentor has not decided yet) and ACCEPTED (mentor
     * agreed) are payable. CANCELLED / REJECTED / COMPLETED / REVIEW_REQUIRED
     * bookings, and ones already in progress, must never take money — before this
     * check a learner could pay for a cancelled session, and the resulting orphan
     * payment also confused the escrow logic.
     */
    private static void requirePayableBooking(Booking booking) {
        BookingStatus status = booking.getBookingStatus();
        if (status != BookingStatus.PENDING && status != BookingStatus.ACCEPTED) {
            throw new IllegalArgumentException(
                    "This booking can no longer be paid (status: " + status + ")");
        }
    }

    private static boolean isSettled(PaymentStatus status) {
        return status == PaymentStatus.ESCROWED || status == PaymentStatus.RELEASED
                || status == PaymentStatus.COMPLETED;
    }

    @Transactional
    Booking validatePaymentIntent(User currentUser, Long bookingId, BigDecimal amount) {
        Booking booking = bookingRepository.findByIdWithLock(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found"));
        if (!currentUser.getRole().equals(UserRole.ADMIN)
                && !booking.getLearner().getId().equals(currentUser.getId())) {
            throw new IllegalArgumentException("You can only pay for your own booking");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }
        BigDecimal sessionPrice = booking.getSession().getPriceAmount();
        if (sessionPrice == null || sessionPrice.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("This session has no price to pay for");
        }
        if (amount.compareTo(sessionPrice) != 0) {
            throw new IllegalArgumentException("Payment amount does not match the session price");
        }
        requirePayableBooking(booking);
        Payment linkedPayment = booking.getPayment();
        if (linkedPayment != null && isSettled(linkedPayment.getStatus())) {
            throw new IllegalArgumentException("This booking has already been paid");
        }
        return booking;
    }

    /**
     * Verify and complete a payment after gateway callback.
     * Retries up to 3 times with exponential backoff if signature verification
     * or gateway lookup fails transiently.
     */
    @Retryable(retryFor = Exception.class, noRetryFor = { IllegalArgumentException.class,
            IllegalStateException.class }, backoff = @Backoff(delay = 500, multiplier = 2.0, maxDelay = 5000))
    @Transactional
    public Payment verifyAndCompletePayment(Long paymentId, String paymentGatewayId, String signature,
            Map<String, String> extraParams) {
        // Pessimistic lock: both /verify and webhook may arrive simultaneously
        // for the same payment. The lock serializes them so only one can proceed
        // past the status check, preventing duplicate escrow release.
        Payment payment = paymentRepository.findByIdWithLock(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));

        // Idempotent: if already in a terminal state, skip reprocessing
        if (PaymentStatus.isTerminal(payment.getStatus())) {
            LOG.info("Payment already in terminal state: id={}, status={}", paymentId, payment.getStatus());
            return payment;
        }

        PaymentGateway gateway = resolveGateway(payment.getGateway());

        // Thread the expected amount through extraParams so adapters can verify
        // the payment amount matches, preventing acceptance of a succeeded
        // PaymentIntent for a different amount.
        Map<String, String> verificationParams = extraParams != null ? new java.util.HashMap<>(extraParams)
                : new java.util.HashMap<>();
        verificationParams.put("expectedAmountMinor",
                String.valueOf(com.mentorly.common.Money.toMinorUnits(payment.getAmount())));

        // Use the real gateway order ID for signature verification.
        // For Razorpay: HMAC = HMAC(order_id + "|" + payment_id, key_secret)
        // where order_id is the REAL Razorpay order ID (order_xxx), NOT the
        // internal ORDER_xxxx synthetic id. Falls back to internal orderId
        // for legacy rows created before V77 migration.
        String orderIdForVerification = payment.getGatewayOrderId();

        if (orderIdForVerification == null || orderIdForVerification.isBlank()) {
            orderIdForVerification = payment.getOrderId();
            LOG.warn("Gateway order ID missing for payment {}, falling back to internal orderId",
                    paymentId);
        }
        

        boolean verified = gateway.verifyPayment(paymentGatewayId, orderIdForVerification, signature,
                verificationParams);

        if (!verified) {
            if (PaymentStatus.isTerminal(payment.getStatus())) {
                return payment;
            }
            payment.setStatus(PaymentStatus.FAILED);
            Payment saved = paymentRepository.save(payment);
            mirrorPaymentStatusToBooking(saved);

            LOG.warn("Payment verification failed: id={}, orderId={}, paymentGatewayId={}",
                    paymentId, payment.getOrderId(), paymentGatewayId);

            incrementCounter("payment.verification.failed");
            return saved;
        }

        payment.setPaymentId(paymentGatewayId);
        payment.setSignature(signature);
        payment.setStatus(PaymentStatus.ESCROWED);
        Payment saved = paymentRepository.save(payment);
        mirrorPaymentStatusToBooking(saved);

        incrementCounter("payment.verification.success");
        LOG.info("Payment verified and completed: id={}, orderId={}, paymentGatewayId={}",
                paymentId, payment.getOrderId(), paymentGatewayId);

        return saved;
    }

    /**
     * Process a refund for the given payment.
     * Retries up to 3 times with exponential backoff if the refund API call fails
     * transiently.
     */
    @Retryable(retryFor = Exception.class, noRetryFor = { IllegalArgumentException.class, IllegalStateException.class,
            UnauthorizedException.class }, backoff = @Backoff(delay = 1000, multiplier = 2.0, maxDelay = 10000))
    @Transactional
    public Payment refundPayment(Long paymentId, BigDecimal amount, String reason, User currentUser) {
        if (currentUser == null || currentUser.getRole() != UserRole.ADMIN) {
            throw new UnauthorizedException("Only admins can refund payments");
        }
        Payment payment = paymentRepository.findByIdWithLock(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));

        if (payment.getStatus() != PaymentStatus.ESCROWED) {
            throw new IllegalArgumentException("Only escrowed payments can be refunded. Current status: "
                    + payment.getStatus());
        }

        // Wallet-gateway escrow is internal money whose refund is a wallet
        // credit issued by the booking/admin flows — this standalone endpoint
        // must not silently flip the status without crediting the learner.
        if ("wallet".equalsIgnoreCase(payment.getGateway())) {
            throw new IllegalArgumentException(
                    "Wallet escrow refunds are processed through the booking cancellation flow");
        }

        if (amount == null || amount.compareTo(payment.getAmount()) != 0) {
            throw new IllegalArgumentException(
                    "Only a full refund equal to the original payment amount is allowed: " + payment.getAmount());
        }

        refundThroughGateway(payment, amount, reason);

        payment.setStatus(PaymentStatus.REFUNDED);
        Payment saved = paymentRepository.save(payment);
        mirrorPaymentStatusToBooking(saved);

        incrementCounter("payment.refund.processed");
        LOG.info("Payment refunded: id={}, amount={}, reason={}",
                paymentId, amount, reason);

        return saved;
    }

    /**
     * Gateway-first, idempotent refund used by booking-cancellation and admin
     * flows. The external gateway is called BEFORE the database status is
     * flipped, so the DB is never marked {@code REFUNDED} for a refund that did
     * not actually happen. The payment row is loaded with a pessimistic lock so
     * concurrent refund attempts serialize — only one ever reaches the gateway
     * (duplicate-refund prevention).
     *
     * <p>
     * Wallet-gateway escrow is internal money held inside the platform, so
     * there is no external charge to reverse; the caller performs the wallet
     * credit and this method only flips the status. The same applies to
     * {@code INITIATED} intents that were never captured — nothing was charged,
     * so no gateway refund is issued.
     *
     * @param paymentId internal payment id
     * @param amount    amount to refund
     * @param reason    human-readable refund reason
     * @return the refunded payment
     */
    @Transactional
    public Payment refundForCancellation(Long paymentId, BigDecimal amount, String reason) {
        Payment payment = paymentRepository.findByIdWithLock(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));

        // Duplicate-refund guard — idempotent for retries and for flows that
        // reach the refund twice (e.g. booking cancel + status update).
        if (payment.getStatus() == PaymentStatus.REFUNDED) {
            LOG.info("Refund skipped — payment {} already refunded", paymentId);
            return payment;
        }
        if (payment.getStatus() != PaymentStatus.ESCROWED
                && payment.getStatus() != PaymentStatus.INITIATED) {
            throw new IllegalArgumentException(
                    "Only escrowed or initiated payments can be refunded. Current status: "
                            + payment.getStatus());
        }

        // Refund amount must not exceed the original payment amount.
        if (amount.compareTo(payment.getAmount()) > 0) {
            throw new IllegalArgumentException(
                    "Refund amount cannot exceed original payment amount: " + payment.getAmount());
        }
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Refund amount cannot be negative");
        }

        // A zero refund (inside the cancellation window with a 0% rate, or a
        // fully-retained late cancellation) still closes the payment, but there is
        // nothing to send to the gateway.
        if (amount.signum() > 0) {
            refundThroughGateway(payment, amount, reason);
        }

        payment.setRefundedAmount(amount);
        payment.setStatus(PaymentStatus.REFUNDED);
        Payment saved = paymentRepository.save(payment);
        mirrorPaymentStatusToBooking(saved);
        incrementCounter("payment.refund.processed");
        return saved;
    }

    /**
     * Closes a payment intent that was never captured (booking cancelled before
     * the learner finished checkout). No money moved, so no gateway refund is
     * issued; the row is marked REFUNDED with {@code refundedAmount = 0} so the
     * intent cannot be paid later.
     */
    public Payment closeUncapturedPayment(Long paymentId, String reason) {
        Payment payment = paymentRepository.findByIdWithLock(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        if (payment.getStatus() == PaymentStatus.REFUNDED) {
            return payment;
        }
        if (payment.getStatus() != PaymentStatus.INITIATED
                && payment.getStatus() != PaymentStatus.PENDING) {
            throw new IllegalArgumentException(
                    "Only an uncaptured payment can be closed. Current status: " + payment.getStatus());
        }
        payment.setStatus(PaymentStatus.REFUNDED);
        payment.setRefundedAmount(BigDecimal.ZERO);
        Payment saved = paymentRepository.save(payment);
        mirrorPaymentStatusToBooking(saved);
        incrementCounter("payment.refund.skipped.uncaptured");
        LOG.info("Uncaptured payment closed: id={}, reason={}", paymentId, reason);
        return saved;
    }

    /**
     * Issues the refund at the external gateway (if one exists for this
     * payment). Wallet-gateway escrow and never-captured {@code INITIATED}
     * intents have no external charge, so they are skipped — the money either
     * stays inside the platform wallet (credited by the caller) or was never
     * moved. A gateway failure propagates, rolling back the surrounding
     * transaction so the DB status stays unchanged.
     */
    private void refundThroughGateway(Payment payment, BigDecimal amount, String reason) {
        boolean walletEscrow = "wallet".equalsIgnoreCase(payment.getGateway());
        if (walletEscrow || payment.getStatus() != PaymentStatus.ESCROWED) {
            LOG.info("Internal refund (wallet escrow or uncaptured intent): id={}, gateway={}, status={}",
                    payment.getId(), payment.getGateway(), payment.getStatus());
            return;
        }
        if (payment.getPaymentId() == null || payment.getPaymentId().isBlank()) {
            throw new IllegalStateException(
                    "Cannot refund payment " + payment.getId() + ": missing gateway payment id");
        }
        PaymentGateway gateway = resolveGateway(payment.getGateway());
        String refundId = gateway.processRefund(payment.getPaymentId(), amount, reason);
        LOG.info("Payment refunded via gateway: id={}, refundId={}, amount={}, reason={}",
                payment.getId(), refundId, amount, reason);
    }

    /**
     * Enforces that the given user may perform a sensitive payment action
     * (refund / verify). Allowed actors are the learner who paid for it and
     * admins. Anyone else is rejected, mirroring the existing authorization
     * contract on {@code GET /api/v1/payments/{id}/status}. Throws
     * {@link UnauthorizedException} (HTTP 403) when access is denied, which
     * prevents IDOR and privilege escalation on payment records.
     */
    public void assertPaymentAccess(Payment payment, User currentUser) {
        assertPaymentAccess(payment, currentUser, false);
    }

    /**
     * Enforces that the given user may view the payment. Allowed actors are
     * the learner who paid, the mentor who received it (mirroring
     * {@link #getPaymentHistory}), and admins. Throws
     * {@link UnauthorizedException} (HTTP 403) when access is denied.
     */
    public void assertPaymentViewAccess(Payment payment, User currentUser) {
        assertPaymentAccess(payment, currentUser, true);
    }

    private void assertPaymentAccess(Payment payment, User currentUser, boolean allowMentorOfRecord) {
        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        if (currentUser.getRole() == UserRole.ADMIN) {
            return;
        }
        if (payment.getLearnerId() != null && payment.getLearnerId().equals(currentUser.getId())) {
            return;
        }
        if (allowMentorOfRecord
                && payment.getMentorId() != null && payment.getMentorId().equals(currentUser.getId())) {
            return;
        }
        throw new UnauthorizedException("You do not have access to this payment");
    }

    /**
     * Returns a payment by ID, but only for users authorized to view it
     * (the learner who paid, the mentor who received it, or an admin).
     * Rejects IDOR attempts.
     */
    public Payment getPayment(Long paymentId, User currentUser) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        assertPaymentViewAccess(payment, currentUser);
        return payment;
    }

    /**
     * Get payment history for a user (paginated).
     */
    public Page<Payment> getPaymentHistory(User currentUser, Pageable pageable) {
        if (currentUser.getRole() == UserRole.ADMIN) {
            return paymentRepository.findByFilters(null, null, null, pageable);
        }
        return paymentRepository.findByLearnerIdOrMentorId(currentUser.getId(), currentUser.getId(), pageable);
    }

    /**
     * Get payment history for a user (unbounded list — kept for internal callers).
     */
    public List<Payment> getPaymentHistory(User currentUser) {
        if (currentUser.getRole() == UserRole.ADMIN) {
            return paymentRepository.findByFilters(null, null, null, PageRequest.of(0, 1000)).getContent();
        }
        return paymentRepository.findByLearnerIdOrMentorId(currentUser.getId(), currentUser.getId());
    }

    /**
     * Find payment by ID.
     */
    public Optional<Payment> findById(Long paymentId) {
        return paymentRepository.findById(paymentId);
    }

    /**
     * Update payment status. Admin-only: this is a privileged state mutation
     * that no learner or mentor may invoke — prevents privilege escalation
     * (e.g. flipping a payment to ESCROWED/RELEASED without a real gateway
     * transition).
     */
    @Transactional
    public Payment updatePaymentStatus(Long paymentId, PaymentStatus newStatus, User currentUser) {
        if (currentUser == null || currentUser.getRole() != UserRole.ADMIN) {
            throw new UnauthorizedException("Only admins can update payment status");
        }
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        PaymentStatus previous = payment.getStatus();
        payment.setStatus(newStatus);
        Payment saved = paymentRepository.save(payment);
        mirrorPaymentStatusToBooking(saved);
        incrementCounter("payment.status.transition", "from", previous.name(), "to", newStatus.name());
        return saved;
    }

    // --- Private helpers ---

    /**
     * Mirrors {@code payments.status} onto the booking that links this payment.
     *
     * <p>{@code bookings.payment_status} is a denormalised copy, but
     * {@code Booking#isApprovedForJoin()} and the live-session join gate read it,
     * and the bookings list reports it. Payment transitions that happen outside a
     * booking transition (gateway verify/capture, refund, admin override) must
     * therefore push the new status onto the booking, otherwise a paid booking
     * keeps advertising the PENDING default. A payment with no booking (e.g. a
     * standalone top-up) is a no-op.
     */
    private void mirrorPaymentStatusToBooking(Payment payment) {
        if (payment == null || payment.getId() == null) {
            return;
        }
        bookingRepository.findFirstByPaymentId(payment.getId()).ifPresent(booking -> {
            booking.setPaymentStatus(payment.getStatus());
            bookingRepository.save(booking);
        });
    }

    public PaymentGateway resolveGateway(String gatewaySlug) {
        return gateways.stream()
                .filter(g -> g.getGatewaySlug().equalsIgnoreCase(gatewaySlug))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported payment gateway: " + gatewaySlug));
    }

    private void validateLearnerRole(User currentUser) {
        if (currentUser.getRole() != UserRole.LEARNER && currentUser.getRole() != UserRole.ADMIN) {
            incrementCounter("payment.authz.denied", "action", "create_intent");
            throw new IllegalArgumentException("Only learners can create payment intents");
        }
    }

    private PaymentIdempotencyKey checkIdempotency(Long userId, String endpoint, String idempotencyKey,
            String requestHash) {
        var existingKey = idempotencyKeyRepository.findByUserIdAndEndpointAndIdempotencyKey(
                userId, endpoint, idempotencyKey);
        if (existingKey.isPresent()) {
            PaymentIdempotencyKey key = existingKey.get();
            if (!key.getRequestHash().equals(requestHash)) {
                throw new IllegalArgumentException("Idempotency key reuse with different payload");
            }
            return key;
        }
        return null;
    }

    /**
     * Persists the idempotency key and returns the payment the caller should
     * return. The insert runs in its own transaction because a unique-constraint
     * violation marks the surrounding transaction rollback-only; catching it there
     * would leave the booking/payment changes unusable.
     *
     * @return {@code payment} on success, or the winner's payment when a concurrent
     *         request already stored this key
     */
    private Payment saveIdempotencyKey(User user, String endpoint, String idempotencyKey,
            String requestHash, Payment payment, PaymentIdempotencyKey existingKey) {
        PaymentIdempotencyKey key = existingKey != null ? existingKey : new PaymentIdempotencyKey();
        key.setUser(user);
        key.setEndpoint(endpoint);
        key.setIdempotencyKey(idempotencyKey);
        key.setRequestHash(requestHash);
        key.setPayment(payment);
        try {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            requiresNew.executeWithoutResult(status -> idempotencyKeyRepository.saveAndFlush(key));
            return payment;
        } catch (DataIntegrityViolationException ex) {
            LOG.warn("Idempotency key race condition: userId={}, endpoint={}", user.getId(), endpoint);
            return idempotencyKeyRepository
                    .findByUserIdAndEndpointAndIdempotencyKey(user.getId(), endpoint, idempotencyKey)
                    .map(PaymentIdempotencyKey::getPayment)
                    .orElse(payment);
        }
    }

    private void notifyPaymentUpdate(Booking booking, String title, String body) {
        notificationService.notifyUser(booking.getLearner().getId(), "PAYMENT_UPDATE", title, body, booking.getId());
        notificationService.notifyUser(booking.getSession().getMentor().getId(), "PAYMENT_UPDATE", title, body,
                booking.getId());
    }

    private void incrementCounter(String name, String... tags) {
        try {
            meterRegistry.counter(name, tags).increment();
        } catch (RuntimeException ignored) {
            // No-op in tests where metrics are mocked.
        }
    }
}
