package com.mentorly.booking;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.common.ApiClientException;
import com.mentorly.common.LedgerText;
import com.mentorly.common.IdempotencyKeySupport;
import com.mentorly.certification.CertificationService;
import com.mentorly.notification.NotificationService;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentRepository;
import com.mentorly.payment.PaymentService;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.payment.PlatformFee;
import com.mentorly.session.SessionStatus;
import com.mentorly.session.SessionType;
import com.mentorly.session.SkillSession;
import com.mentorly.session.SessionRepository;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import com.mentorly.wallet.WalletService;
import com.mentorly.wallet.WalletTransactionType;
import com.mentorly.waitlist.SessionWaitlistRepository;
import com.mentorly.waitlist.WaitlistStatus;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Service implementing booking lifecycle business logic.
 */
@Service
@RequiredArgsConstructor
public class BookingLifecycleService {

    private static final Logger LOG = LoggerFactory.getLogger(BookingLifecycleService.class);

    /**
     * Percentage of the payment refunded when a booking is cancelled.
     *
     * <p>A named constant (not a time-based policy): opening question for the
     * product owner is whether cancellations inside some window before the
     * session should refund less than 100%. Behaviour here is unchanged — a
     * cancellation always refunds the full amount.
     */
    public static final int FULL_REFUND_PERCENT = 100;

    private final BookingRepository bookingRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentService paymentService;
    private final CancellationPolicy cancellationPolicy;
    private final CertificationService certificationService;
    private final SessionWaitlistRepository sessionWaitlistRepository;
    private final NotificationService notificationService;
    private final EmailNotificationService emailNotificationService;
    private final WalletService walletService;
    private final SessionRepository sessionRepository;
    private final BookingIdempotencyKeyRepository bookingIdempotencyKeyRepository;
    private final MeterRegistry meterRegistry;

    /** Platform fee deducted from mentor payouts (was hardcoded as 10%). */
    @org.springframework.beans.factory.annotation.Value("${app.booking.platform-fee-percent:10}")
    private BigDecimal platformFeePercent = PlatformFee.DEFAULT_PERCENT;

    @Transactional
    public Booking confirmBooking(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);
        requireMentor(currentUser, booking);
        requireCurrentState(booking, List.of(BookingStatus.PENDING, BookingStatus.ACCEPTED),
                "Booking can only be confirmed while pending");

        booking.setBookingStatus(BookingStatus.CONFIRMED);
        Booking saved = bookingRepository.save(booking);
        sendEmail(saved, "Booking confirmed",
                "Your booking for %s has been confirmed by the mentor. Session starts at %s."
                        .formatted(sessionTitle(saved), sessionStart(saved)));
        return saved;
    }

    @Transactional
    public Booking startBooking(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);
        requireStarter(currentUser, booking);
        requireCurrentState(booking, List.of(BookingStatus.CONFIRMED, BookingStatus.ACCEPTED),
                "Booking can only move to in progress after it has been confirmed");

        OffsetDateTime startTime = booking.getSession().getStartTime();
        if (startTime != null && OffsetDateTime.now().isBefore(startTime)) {
            throw new IllegalArgumentException("Booking cannot start before the session start time");
        }

        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        Booking saved = bookingRepository.save(booking);
        sendEmail(saved, "Booking in progress",
                "Your session %s is now in progress. Please join using the session link."
                        .formatted(sessionTitle(saved)));
        return saved;
    }

    /**
     * Completes a booking. Only an admin (dispute resolution) may complete it
     * unilaterally, and that path releases escrow. A learner or a mentor may
     * never complete a booking on their own: their call is treated as their own
     * completion confirmation and money is released only once BOTH parties have
     * confirmed (see {@link #confirmSessionCompletion}).
     *
     * <p>This closes the hole where, while {@code completionReviewStatus} was
     * {@code AWAITING_CONFIRMATION} (booking still {@code IN_PROGRESS}), one
     * participant could call {@code POST /bookings/{id}/complete} and get paid
     * before the other could confirm or dispute.
     */
    @Transactional
    public Booking completeBooking(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);

        if (currentUser != null && currentUser.getRole() == UserRole.ADMIN) {
            // Admin dispute resolution may complete a booking that has been
            // escalated to REVIEW_REQUIRED, not only one still IN_PROGRESS.
            requireCurrentState(booking, List.of(BookingStatus.IN_PROGRESS, BookingStatus.REVIEW_REQUIRED),
                    "Booking can only be completed once it is in progress or awaiting review");
            return markCompletedAndRelease(booking, CompletionReviewStatus.RESOLVED);
        }

        requireParticipant(currentUser, booking,
                "Only the learner or mentor can complete a booking");
        return confirmSessionCompletionInternal(booking, currentUser);
    }

    /**
     * Marks a booking COMPLETED, ends a live session, awards certifications,
     * notifies both parties and (for the admin path) releases escrow.
     */
    private Booking markCompletedAndRelease(Booking booking, CompletionReviewStatus reviewStatus) {
        // A gateway checkout that was started but never captured leaves no money in
        // escrow: completing now would pay the mentor from nothing. Block it until
        // the payment reaches ESCROWED (the join gate blocks the same state).
        BigDecimal priceAmount = booking.getSession() == null
                ? null : booking.getSession().getPriceAmount();
        Payment linkedPayment = booking.getPayment();
        if (priceAmount != null && priceAmount.compareTo(BigDecimal.ZERO) > 0
                && linkedPayment != null && linkedPayment.getStatus() == PaymentStatus.INITIATED) {
            throw new IllegalStateException(
                    "This booking cannot be completed until the payment has been captured");
        }

        booking.setBookingStatus(BookingStatus.COMPLETED);
        booking.setCompletionReviewStatus(reviewStatus);
        Booking saved = bookingRepository.save(booking);

        // Transition LIVE → ENDED on the session when booking is completed directly.
        com.mentorly.session.SkillSession session = saved.getSession();
        if (session.getLiveSessionStatus() == com.mentorly.session.LiveSessionStatus.LIVE) {
            session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.ENDED);
            sessionRepository.save(session);
        }

        certificationService.evaluateAndAward(saved.getLearner());
        certificationService.evaluateAndAward(saved.getSession().getMentor());
        notificationService.notifyUser(
                saved.getLearner().getId(),
                "BOOKING_COMPLETED",
                "Session completed",
                "Your session \"" + sessionTitle(saved) + "\" has been completed. You can now leave a review.",
                saved.getId());
        notificationService.notifyUser(
                saved.getSession().getMentor().getId(),
                "BOOKING_COMPLETED",
                "Session completed",
                "Your session \"" + sessionTitle(saved) + "\" with "
                        + saved.getLearner().getFullName() + " has been completed.",
                saved.getId());
        sendEmail(saved, "Booking completed",
                "Your booking for %s has been marked completed. You can now leave a review."
                        .formatted(sessionTitle(saved)));

        releaseEscrowForCompletedBooking(saved);
        return saved;
    }

    /**
     * The ONE cancel + refund path, used by both {@code POST /bookings/{id}/cancel}
     * and {@code PATCH /bookings/{id}/status -> CANCELLED}.
     *
     * <p>Refunds are issued here (never by the callers) so the two endpoints
     * cannot drift apart again: wallet escrow is credited back to the learner's
     * wallet exactly once, external-gateway payments are refunded through the
     * gateway, never-captured intents are simply closed, and free/no-payment
     * bookings refund nothing.
     */
    @Transactional
    public Booking cancelBooking(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);
        requireParticipant(currentUser, booking, "Only the learner or mentor can cancel a booking");
        requireCurrentState(booking, List.of(BookingStatus.PENDING, BookingStatus.CONFIRMED, BookingStatus.ACCEPTED),
                "Booking can only be cancelled before it is in progress");

        int refundPercent = refundEscrowForCancelledBooking(booking, currentUser);

        booking.setBookingStatus(BookingStatus.CANCELLED);
        Booking saved = bookingRepository.save(booking);
        // Response-only field: tells the client exactly what the policy returned.
        saved.setCancellationRefundPercent(refundPercent);
        notifyWaitlist(saved);

        // Send in-app notification to the affected party
        String title = sessionTitle(saved);
        User mentor = saved.getSession().getMentor();
        User learner = saved.getLearner();

        // Notify the other party: if mentor cancelled, notify learner; if learner cancelled, notify mentor
        boolean cancelledByMentor = currentUser != null && currentUser.getId().equals(mentor.getId());
        Long notifyUserId = cancelledByMentor ? learner.getId() : mentor.getId();
        String notifyMessage = cancelledByMentor
                ? "Your session \"" + title + "\" was cancelled by " + mentor.getFullName()
                : learner.getFullName() + " cancelled the session \"" + title + "\"";

        notificationService.notifyUser(notifyUserId, "BOOKING_CANCELLED",
                "Session Cancelled", notifyMessage, saved.getId());

        sendEmail(saved, "Booking cancelled",
                "Your booking for %s has been cancelled. %s"
                        .formatted(title, cancellationRefundSentence(refundPercent)));
        return saved;
    }

    /**
     * Cancels PENDING bookings whose session has already started.
     *
     * <p>Without this a learner's request sits forever on a session nobody can
     * attend (and createBooking/acceptBooking now refuse it), and an uncaptured
     * gateway intent would stay open. Any payment still in INITIATED is closed as
     * FAILED — no money was ever captured.
     */
    @Transactional
    public int cancelStalePendingBookings() {
        List<Booking> stale = bookingRepository.findByBookingStatusInAndSessionStartTimeLessThanEqual(
                List.of(BookingStatus.PENDING), OffsetDateTime.now());

        int cancelled = 0;
        for (Booking booking : stale) {
            if (booking.getBookingStatus() != BookingStatus.PENDING) {
                continue;
            }
            Payment payment = booking.getPayment();
            if (payment != null && (payment.getStatus() == PaymentStatus.INITIATED
                    || payment.getStatus() == PaymentStatus.PENDING)) {
                payment.setStatus(PaymentStatus.FAILED);
                paymentRepository.save(payment);
                mirrorPaymentStatus(booking, payment);
            }
            booking.setBookingStatus(BookingStatus.CANCELLED);
            bookingRepository.save(booking);
            notificationService.notifyUser(
                    booking.getLearner().getId(),
                    "BOOKING_EXPIRED",
                    "Booking expired",
                    LedgerText.truncate("Your request for \"" + sessionTitle(booking)
                            + "\" expired because the session has already started.",
                            LedgerText.MAX_DESCRIPTION_LENGTH),
                    booking.getId());
            cancelled++;
        }
        return cancelled;
    }

    @Transactional
    public int promoteDueBookings() {
        List<Booking> dueBookings = bookingRepository.findByBookingStatusInAndSessionStartTimeLessThanEqual(
                List.of(BookingStatus.CONFIRMED, BookingStatus.ACCEPTED),
                OffsetDateTime.now());

        int promoted = 0;
        for (Booking booking : dueBookings) {
            if (booking.getBookingStatus() != BookingStatus.CONFIRMED
                    && booking.getBookingStatus() != BookingStatus.ACCEPTED) {
                continue;
            }

            booking.setBookingStatus(BookingStatus.IN_PROGRESS);
            bookingRepository.save(booking);
            sendEmail(booking, "Booking in progress",
                    "Your session %s is now in progress. Please join using the session link."
                            .formatted(sessionTitle(booking)));
            promoted++;
        }

        return promoted;
    }

    @Transactional
    public Booking createBooking(User learner, String idempotencyKey, BookingRequest req) {
        if (learner.getRole() != UserRole.LEARNER && learner.getRole() != UserRole.ADMIN) {
            throw new IllegalArgumentException("Only learners can create bookings");
        }

        IdempotencyKeySupport.validate(idempotencyKey);

        String endpoint = "bookings.create";
        String requestHash = String.valueOf(req.sessionId());
        var existingKey = bookingIdempotencyKeyRepository.findByUserIdAndEndpointAndIdempotencyKey(
                learner.getId(), endpoint, idempotencyKey);
        if (existingKey.isPresent()) {
            BookingIdempotencyKey key = existingKey.get();
            if (!key.getRequestHash().equals(requestHash)) {
                throw new IllegalArgumentException("Idempotency key reuse with different payload");
            }
            if (key.getBooking() != null) {
                return key.getBooking();
            }
        }

        var session = sessionRepository.findByIdWithLock(req.sessionId())
                .orElseThrow(() -> new ResourceNotFoundException("Session not found"));

        // Marketplace gate — learners may only book sessions hosted by mentors
        // whose verification is currently APPROVED.
        if (session.getMentor() == null || !session.getMentor().isApprovedMentor()) {
            throw new IllegalArgumentException("This mentor is currently unavailable.");
        }
        // Suspended/deleted mentors keep their APPROVED flag (admins may restore
        // them), so account state is checked separately: no new bookings.
        if (!session.getMentor().isEnabled() || session.getMentor().getDeletedAt() != null) {
            throw new IllegalArgumentException("This mentor is currently unavailable.");
        }

        // A cancelled or completed session instance is permanently finished —
        // it can never be booked again (by anyone, ever).
        if (session.getStatus() == SessionStatus.CANCELLED
                || session.getStatus() == SessionStatus.COMPLETED) {
            throw new IllegalArgumentException("This session is no longer available.");
        }
        // A session that already started (or ended) cannot be booked. Discovery
        // filters this, but the id can be replayed directly.
        if (session.getStartTime() != null
                && !session.getStartTime().isAfter(OffsetDateTime.now())) {
            throw new IllegalArgumentException("This session is no longer available.");
        }

        // PRIVATE sessions may only be booked by the single learner they were
        // created for. Never trust the frontend — the target is enforced here.
        if (session.getSessionType() == SessionType.PRIVATE
                && (session.getTargetLearner() == null
                        || !session.getTargetLearner().getId().equals(learner.getId()))) {
            throw new IllegalArgumentException("This session is no longer available.");
        }

        boolean alreadyBooked = bookingRepository.existsBySessionIdAndLearnerIdAndBookingStatusIn(
                session.getId(),
                learner.getId(),
                List.of(BookingStatus.PENDING, BookingStatus.CONFIRMED, BookingStatus.IN_PROGRESS,
                        BookingStatus.ACCEPTED,
                        BookingStatus.RESCHEDULE_REQUESTED,
                        BookingStatus.COMPLETED));
        if (alreadyBooked) {
            throw new IllegalArgumentException("You already have a booking for this session");
        }

        long activeBookingCount = bookingRepository.countActiveBySessionIdWithLock(
                session.getId(),
                List.of(BookingStatus.PENDING, BookingStatus.CONFIRMED, BookingStatus.IN_PROGRESS,
                        BookingStatus.ACCEPTED,
                        BookingStatus.RESCHEDULE_REQUESTED,
                        BookingStatus.COMPLETED));
        int maxParticipants = session.getMaxParticipants() == null || session.getMaxParticipants() < 1
                ? 1
                : session.getMaxParticipants();
        if (activeBookingCount >= maxParticipants) {
            // 1:1 sessions — once ANY learner holds the slot, it's gone for
            // everyone else. The second racer gets the standard marketplace
            // message instead of an internal "session full" detail.
            if (maxParticipants <= 1) {
                throw new IllegalArgumentException("This session is no longer available.");
            }
            throw new IllegalArgumentException("Session is full. Join waitlist.");
        }

        Booking booking = new Booking();
        booking.setSession(session);
        booking.setLearner(learner);
        booking.setBookingStatus(BookingStatus.PENDING);

        Booking savedBooking;
        try {
            savedBooking = bookingRepository.save(booking);
        } catch (DataIntegrityViolationException ex) {
            LOG.warn("booking_create_transient_conflict learnerId={} sessionId={} msg={}",
                    learner.getId(), session.getId(), ex.getMessage());
            throw new ApiClientException(
                    HttpStatus.CONFLICT,
                    "BOOKING_TEMPORARY_CONFLICT",
                    "Temporary booking conflict. Please retry.",
                    true);
        }

        sessionWaitlistRepository
                .findBySessionIdAndLearnerIdAndStatus(session.getId(), learner.getId(),
                        WaitlistStatus.ACTIVE)
                .ifPresent(waitlistItem -> {
                    waitlistItem.setStatus(WaitlistStatus.JOINED);
                    sessionWaitlistRepository.save(waitlistItem);
                });

        notificationService.notifyUser(
                session.getMentor().getId(),
                "BOOKING_CREATED",
                "New booking request",
                learner.getFullName() + " requested your session: " + session.getTitle(),
                savedBooking.getId());
        emailNotificationService.sendBookingCreated(session.getMentor(), learner, session);

        try {
            BookingIdempotencyKey key = existingKey.orElseGet(BookingIdempotencyKey::new);
            key.setUser(learner);
            key.setEndpoint(endpoint);
            key.setIdempotencyKey(idempotencyKey);
            key.setRequestHash(requestHash);
            key.setBooking(savedBooking);
            bookingIdempotencyKeyRepository.save(key);
        } catch (DataIntegrityViolationException ex) {
            Booking replayed = bookingIdempotencyKeyRepository
                    .findByUserIdAndEndpointAndIdempotencyKey(learner.getId(), endpoint,
                            idempotencyKey)
                    .map(BookingIdempotencyKey::getBooking)
                    .orElse(savedBooking);
            return replayed;
        }

        return savedBooking;
    }

    /**
     * Loads a booking under a pessimistic write lock so concurrent state
     * transitions on the same booking serialize instead of overwriting each
     * other (lost updates / double actions).
     *
     * <p>Lock acquisition order for every money-moving transition is
     * <b>booking → payment → wallet (user)</b>: the booking lock is taken here,
     * the payment lock inside {@link PaymentService#refundForCancellation} /
     * {@link #releaseEscrowForCompletedBooking}, and the wallet/user lock inside
     * {@link WalletService#addEntryForUser}. Nothing takes the payment or user
     * lock before the booking lock, so two concurrent transfers cannot form a
     * cycle (e.g. booking A waiting for user U while booking B holds U and waits
     * for A). No transaction ever takes these locks in a different order.
     */
    /**
     * Copies the linked payment's status onto {@link Booking#getPaymentStatus()}.
     *
     * <p>That column duplicates {@code payments.status}, but it is not decorative:
     * {@link Booking#isApprovedForJoin()} and the live-session join gate read it,
     * and {@code GET /api/v1/bookings} reports it. Nothing ever wrote it after the
     * {@code PENDING} default, so an accepted booking with money in escrow still
     * said PENDING to every reader and could never satisfy the join gate. Every
     * money transition in this class now mirrors the payment here, so the two can
     * no longer drift apart.
     */
    private void mirrorPaymentStatus(Booking booking, Payment payment) {
        if (booking == null || payment == null || payment.getStatus() == null) {
            return;
        }
        booking.setPaymentStatus(payment.getStatus());
        bookingRepository.save(booking);
    }

    private Booking loadBookingWithLock(Long bookingId) {
        return bookingRepository.findByIdWithLock(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found"));
    }

    private void requireMentor(User currentUser, Booking booking) {
        if (currentUser == null || currentUser.getRole() != UserRole.MENTOR
                || !booking.getSession().getMentor().getId().equals(currentUser.getId())) {
            throw new IllegalArgumentException("Only the mentor can confirm a booking");
        }
    }

    private void requireParticipant(User currentUser, Booking booking, String message) {
        boolean isLearner = currentUser != null && currentUser.getRole() == UserRole.LEARNER
                && booking.getLearner().getId().equals(currentUser.getId());
        boolean isMentor = currentUser != null && currentUser.getRole() == UserRole.MENTOR
                && booking.getSession().getMentor().getId().equals(currentUser.getId());
        if (!isLearner && !isMentor) {
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * Enforces that only the session mentor, the assigned learner, or an admin
     * may start a booking. Prevents any authenticated user from flipping an
     * unrelated booking to {@code IN_PROGRESS} (privilege escalation / IDOR).
     */
    private void requireStarter(User currentUser, Booking booking) {
        boolean isAdmin = currentUser != null && currentUser.getRole() == UserRole.ADMIN;
        if (!isAdmin) {
            requireParticipant(currentUser, booking,
                    "Only the session mentor, assigned learner, or an admin can start a booking");
        }
    }

    private void requireCurrentState(Booking booking, List<BookingStatus> allowedStates, String message) {
        if (!allowedStates.contains(booking.getBookingStatus())) {
            throw new IllegalArgumentException(message + " Current status: " + booking.getBookingStatus());
        }
    }

    private void notifyWaitlist(Booking booking) {
        sessionWaitlistRepository.findFirstBySessionIdAndStatusOrderByCreatedAtAsc(
                booking.getSession().getId(),
                WaitlistStatus.ACTIVE).ifPresent(waitlisted -> {
                    waitlisted.setStatus(WaitlistStatus.NOTIFIED);
                    sessionWaitlistRepository.save(waitlisted);
                });
    }

    private void sendEmail(Booking booking, String subject, String body) {
        emailNotificationService.sendNotificationEmail(booking.getLearner(), subject, body);
        emailNotificationService.sendNotificationEmail(booking.getSession().getMentor(), subject, body);
    }

    private static String sessionTitle(Booking booking) {
        SkillSession session = booking.getSession();
        return session == null || session.getTitle() == null ? "your session" : session.getTitle();
    }

    private static String sessionStart(Booking booking) {
        SkillSession session = booking.getSession();
        return session == null || session.getStartTime() == null ? "soon" : session.getStartTime().toString();
    }

    // ════════════════════════════════════════════════
    //  Status update handler (moved from BookingController)
    // ════════════════════════════════════════════════

    @Transactional
    public Booking handleStatusUpdate(Long id, User currentUser, BookingStatus targetStatus,
            EmailNotificationService emailService) {
        return switch (targetStatus) {
            case ACCEPTED -> {
                Booking booking = acceptBooking(id, currentUser);
                holdEscrowForAcceptedBooking(booking);
                emailService.sendBookingAccepted(
                        booking.getLearner(),
                        booking.getSession().getMentor(),
                        booking.getSession());
                yield booking;
            }
            case CONFIRMED -> confirmBooking(id, currentUser);
            case IN_PROGRESS -> throw new IllegalArgumentException(
                    "IN_PROGRESS can only be set by the system scheduler");
            case COMPLETED -> {
                // A learner/mentor call is a completion confirmation, not a
                // completion; only an admin (or both confirmations) completes
                // the booking and releases escrow inside completeBooking.
                Booking booking = completeBooking(id, currentUser);
                if (booking.getBookingStatus() == BookingStatus.COMPLETED) {
                    emailService.sendBookingCompleted(
                            booking.getLearner(),
                            booking.getSession().getMentor(),
                            booking.getSession());
                }
                yield booking;
            }
            // cancelBooking() issues the refund AND sends the single cancellation
            // email (which states the refund percentage). Sending another one here
            // mailed every learner and mentor the cancellation twice.
            case CANCELLED -> cancelBooking(id, currentUser);
            case RESCHEDULE_REQUESTED -> throw new IllegalArgumentException(
                    "Use POST /bookings/{id}/reschedule to request a reschedule");
            default -> throw new IllegalArgumentException(
                    "Use the dedicated booking lifecycle endpoints for state transitions");
        };
    }

    @Transactional
    public Booking acceptBooking(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);
        SkillSession session = booking.getSession();
        if (session == null || session.getMentor() == null) {
            throw new IllegalArgumentException("Booking session mentor is missing");
        }

        boolean isAdmin = currentUser != null && currentUser.getRole() == UserRole.ADMIN;
        boolean isMentor = currentUser != null
                && currentUser.getRole() == UserRole.MENTOR
                && session.getMentor().getId().equals(currentUser.getId());
        if (!isAdmin && !isMentor) {
            throw new IllegalArgumentException("Only the session mentor can accept a booking");
        }

        if (booking.getBookingStatus() != BookingStatus.PENDING) {
            throw new IllegalArgumentException("Only pending bookings can be accepted");
        }
        // A stale PENDING request must not be accepted after the session started.
        if (session.getStartTime() != null && !session.getStartTime().isAfter(OffsetDateTime.now())) {
            throw new IllegalArgumentException(
                    "This session has already started and can no longer be accepted");
        }

        booking.setBookingStatus(BookingStatus.ACCEPTED);
        Booking saved = bookingRepository.save(booking);
        notificationService.notifyUser(
                booking.getLearner().getId(),
                "BOOKING_ACCEPTED",
                "Booking accepted",
                session.getMentor().getFullName() + " accepted your booking for \""
                        + session.getTitle() + "\".",
                saved.getId());
        return saved;
    }

    /**
     * Holds the escrow for an accepted booking.
     *
     * <p>Idempotent under the same locks as the release path: the booking row is
     * already locked by {@link #acceptBooking}, and an existing payment row is
     * re-read with a pessimistic lock so a concurrent gateway verification or a
     * retry cannot produce a second payment (or a second wallet debit).
     */
    @Transactional
    public void holdEscrowForAcceptedBooking(Booking booking) {
        User learner = booking.getLearner();
        SkillSession session = booking.getSession();
        BigDecimal priceAmount = session.getPriceAmount();
        if (priceAmount == null || priceAmount.compareTo(BigDecimal.ZERO) <= 0) {
            // Free (₹0) sessions have nothing to escrow — the booking is
            // accepted as-is and completed through the normal lifecycle.
            LOG.info("Skipping wallet escrow for free session booking={} (price=0)", booking.getId());
            return;
        }

        // A payment already exists for this booking — either a gateway intent in
        // flight (INITIATED: nothing charged yet, the gateway captures the funds
        // when the learner completes checkout) or a payment already escrowed via
        // the gateway. In both cases the escrow is (or will be) held by the
        // gateway, so the wallet path must be skipped entirely. Checking the
        // wallet balance first (as this method used to) wrongly blocked
        // acceptance for gateway payers whose wallet was never funded, and
        // debiting the wallet while a gateway intent was in flight could
        // double-charge learners who also complete the gateway checkout.
        // Only money that is actually HELD counts as escrow. Treating any payment
        // row as "already held" (the old behaviour) let a mentor accept a booking
        // whose payment was INITIATED/FAILED/REFUNDED and then complete it with no
        // funds to release.
        Payment existingPayment = booking.getPayment();
        if (existingPayment != null) {
            Payment locked = existingPayment.getId() == null
                    ? existingPayment
                    : paymentRepository.findByIdWithLock(existingPayment.getId()).orElse(existingPayment);
            PaymentStatus status = locked.getStatus();
            if (status == PaymentStatus.ESCROWED || status == PaymentStatus.RELEASED
                    || status == PaymentStatus.COMPLETED) {
                LOG.info("Escrow already held for booking {} (payment status={}) — skipping",
                        booking.getId(), status);
                return;
            }
            if (status == PaymentStatus.INITIATED) {
                // Checkout started but the money is not captured yet. Acceptance is
                // allowed; the booking may not start/complete until the payment is
                // ESCROWED (join/completion guards) and no wallet debit may be taken
                // on top of an in-flight gateway charge.
                LOG.info("Booking {} accepted with an INITIATED payment — awaiting capture",
                        booking.getId());
                return;
            }
            // FAILED / REFUNDED / PENDING: nothing is held. Unlink the dead payment
            // and fall through to the wallet path so acceptance either holds real
            // funds or fails loudly.
            LOG.info("Payment {} for booking {} is {} — falling back to wallet escrow",
                    locked.getId(), booking.getId(), status);
            booking.setPayment(null);
        }

        // ── Wallet-escrow path (no payment created yet) ──
        // The learner is paying from their Mentorly wallet: require a
        // sufficient balance and hold the funds in escrow.
        BigDecimal currentBalance = walletService.balance(learner).balance();
        if (currentBalance.compareTo(priceAmount) < 0) {
            throw new IllegalArgumentException("Insufficient wallet balance to accept this booking");
        }

        walletService.addEntryForUser(learner.getId(), new WalletService.WalletEntryRequest(
                WalletTransactionType.DEBIT,
                priceAmount,
                "INR",
                "Session booking: " + session.getTitle(),
                "BOOKING",
                booking.getId()));

        Payment payment = Payment.builder()
                .orderId("WALLET_" + java.util.UUID.randomUUID().toString().replace("-", ""))
                .learnerId(booking.getLearner().getId())
                .mentorId(booking.getSession().getMentor().getId())
                .sessionId(booking.getSession().getId())
                .amount(priceAmount)
                .currency("INR")
                .gateway("wallet")
                .status(PaymentStatus.ESCROWED)
                .createdAt(OffsetDateTime.now())
                .build();

        payment = paymentRepository.save(payment);
        booking.setPayment(payment);
        mirrorPaymentStatus(booking, payment);
    }

    // ══════════════════════════════════════════════════════════════
    //  Dual-confirmation session completion flow
    // ══════════════════════════════════════════════════════════════

    /**
     * Record the mentor's join signal — lightweight timestamp, not heartbeat tracking.
     * Also transitions the session from SCHEDULED → LIVE if this is the first
     * participant to request the join link.
     */
    @Transactional
    public Booking recordMentorJoin(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);
        if (currentUser.getRole() != UserRole.MENTOR
                || !booking.getSession().getMentor().getId().equals(currentUser.getId())) {
            throw new IllegalArgumentException("Only the session mentor can confirm joining");
        }
        if (booking.getMentorJoinLinkRequestedAt() == null) {
            booking.setMentorJoinLinkRequestedAt(OffsetDateTime.now());
        }

        // Transition SCHEDULED → LIVE when the mentor first requests the join link.
        com.mentorly.session.SkillSession session = booking.getSession();
        if (session.getLiveSessionStatus() == com.mentorly.session.LiveSessionStatus.SCHEDULED) {
            session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.LIVE);
            sessionRepository.save(session);
        }

        return bookingRepository.save(booking);
    }

    /**
     * Called when a session's scheduled end time passes. Transitions IN_PROGRESS
     * bookings to the dual-confirmation flow by setting
     * completion_review_status = AWAITING_CONFIRMATION and notifying both parties.
     */
    @Transactional
    public int initiateCompletionConfirmations() {
        List<Booking> inProgressBookings = bookingRepository
                .findByBookingStatusIn(List.of(BookingStatus.IN_PROGRESS));

        OffsetDateTime now = OffsetDateTime.now();
        int initiated = 0;

        for (Booking booking : inProgressBookings) {
            OffsetDateTime endTime = booking.getSession().getEndTime();
            if (endTime == null || now.isBefore(endTime)) {
                continue; // Session hasn't ended yet
            }
            if (booking.getCompletionReviewStatus() != CompletionReviewStatus.NOT_APPLICABLE) {
                continue; // Already in a review flow
            }

            booking.setCompletionReviewStatus(CompletionReviewStatus.AWAITING_CONFIRMATION);
            bookingRepository.save(booking);

            // Transition LIVE → ENDED on the session when its scheduled end time passes.
            com.mentorly.session.SkillSession session = booking.getSession();
            if (session.getLiveSessionStatus() == com.mentorly.session.LiveSessionStatus.LIVE) {
                session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.ENDED);
                sessionRepository.save(session);
            }

            // Notify both parties to confirm
            String sessionName = sessionTitle(booking);
            notificationService.notifyUser(
                    booking.getLearner().getId(),
                    "SESSION_CONFIRMATION_NEEDED",
                    "Did this session happen?",
                    "Your session \"" + sessionName + "\" has ended. Please confirm whether it took place.",
                    booking.getId());
            notificationService.notifyUser(
                    booking.getSession().getMentor().getId(),
                    "SESSION_CONFIRMATION_NEEDED",
                    "Did this session happen?",
                    "Your session \"" + sessionName + "\" has ended. Please confirm whether it took place.",
                    booking.getId());

            initiated++;
        }
        return initiated;
    }

    /**
     * Learner or mentor confirms the session happened. When both confirm,
     * the booking transitions to COMPLETED and escrow is released.
     */
    @Transactional
    public Booking confirmSessionCompletion(Long bookingId, User currentUser) {
        Booking booking = loadBookingWithLock(bookingId);
        requireParticipant(currentUser, booking,
                "Only the learner or mentor can confirm session completion");
        return confirmSessionCompletionInternal(booking, currentUser);
    }

    /**
     * Shared body of the confirmation flow. Callers must already have loaded
     * the booking with a pessimistic write lock and checked participation.
     */
    private Booking confirmSessionCompletionInternal(Booking booking, User currentUser) {
        if (booking.getCompletionReviewStatus() != CompletionReviewStatus.AWAITING_CONFIRMATION
                && booking.getCompletionReviewStatus() != CompletionReviewStatus.REVIEW_REQUIRED) {
                throw new IllegalArgumentException(
                        "This booking is not awaiting confirmation. Current status: "
                                + booking.getCompletionReviewStatus());
        }

        boolean isLearner = currentUser.getId().equals(booking.getLearner().getId());
        OffsetDateTime now = OffsetDateTime.now();

        if (isLearner) {
            if (booking.getLearnerConfirmationStatus() == ConfirmationStatus.CONFIRMED) {
                throw new IllegalArgumentException("You have already confirmed this session");
            }
            booking.setLearnerConfirmationStatus(ConfirmationStatus.CONFIRMED);
            booking.setLearnerConfirmedAt(now);
        } else {
            if (booking.getMentorConfirmationStatus() == ConfirmationStatus.CONFIRMED) {
                throw new IllegalArgumentException("You have already confirmed this session");
            }
            booking.setMentorConfirmationStatus(ConfirmationStatus.CONFIRMED);
            booking.setMentorConfirmedAt(now);
        }

        // Check if BOTH have now confirmed
        if (booking.getLearnerConfirmationStatus() == ConfirmationStatus.CONFIRMED
                && booking.getMentorConfirmationStatus() == ConfirmationStatus.CONFIRMED) {
            // Both confirmed — complete the booking and release escrow.
            // markCompletedAndRelease notifies both parties and releases the
            // escrow exactly once, under the booking + payment locks.
            return markCompletedAndRelease(booking, CompletionReviewStatus.RESOLVED);
        } else {
            // Only one side confirmed — notify the other party
            Long pendingUserId = isLearner
                    ? booking.getSession().getMentor().getId()
                    : booking.getLearner().getId();
            notificationService.notifyUser(
                    pendingUserId,
                    "SESSION_CONFIRMATION_NEEDED",
                    "Confirmation received",
                    isLearner ? "The learner has confirmed this session. Please confirm as well."
                            : "The mentor has confirmed this session. Please confirm as well.",
                    booking.getId());
        }

        return bookingRepository.save(booking);
    }

    /**
     * Learner or mentor disputes the session. Sets the dispute reason and
     * transitions to DISPUTED for admin review.
     */
    @Transactional
    public Booking disputeSessionCompletion(Long bookingId, User currentUser, String reason) {
        Booking booking = loadBookingWithLock(bookingId);
        requireParticipant(currentUser, booking,
                "Only the learner or mentor can dispute a session");

        if (booking.getCompletionReviewStatus() != CompletionReviewStatus.AWAITING_CONFIRMATION
                && booking.getCompletionReviewStatus() != CompletionReviewStatus.REVIEW_REQUIRED) {
                throw new IllegalArgumentException(
                        "This booking is not in a state that can be disputed. Current status: "
                                + booking.getCompletionReviewStatus());
        }

        if (reason == null || reason.isBlank() || reason.trim().length() < 10) {
                throw new IllegalArgumentException(
                        "A dispute reason is required (minimum 10 characters)");
        }

        boolean isLearner = currentUser.getId().equals(booking.getLearner().getId());

        if (isLearner) {
                booking.setLearnerConfirmationStatus(ConfirmationStatus.DISPUTED);
                booking.setLearnerDisputeReason(reason.trim());
        } else {
                booking.setMentorConfirmationStatus(ConfirmationStatus.DISPUTED);
                booking.setMentorDisputeReason(reason.trim());
        }

        booking.setCompletionReviewStatus(CompletionReviewStatus.DISPUTED);
        booking.setBookingStatus(BookingStatus.REVIEW_REQUIRED);

        // Notify admin of the dispute (reuse existing admin notification pattern)
        notificationService.notifyAdmins(
                "SESSION_DISPUTE",
                "Session dispute filed",
                currentUser.getFullName() + " disputed session \"" + sessionTitle(booking)
                        + "\" (booking #" + booking.getId() + "). Reason: " + reason.trim(),
                booking.getId());

        return bookingRepository.save(booking);
    }

    /**
     * Timeout check for AWAITING_CONFIRMATION bookings. If the configurable
     * timeout (default 24 hours) has elapsed since the session end and only
     * one or zero sides have confirmed, escalate to REVIEW_REQUIRED.
     */
    @Transactional
    public int checkAwaitingConfirmations(long timeoutHours) {
        List<Booking> awaitingBookings = bookingRepository
                .findByCompletionReviewStatus(CompletionReviewStatus.AWAITING_CONFIRMATION);

        OffsetDateTime cutoff = OffsetDateTime.now().minusHours(timeoutHours);
        int escalated = 0;

        for (Booking booking : awaitingBookings) {
            OffsetDateTime endTime = booking.getSession().getEndTime();
            if (endTime == null || endTime.isAfter(cutoff)) {
                continue; // Not enough time has passed
            }

            boolean learnerConfirmed = booking.getLearnerConfirmationStatus() == ConfirmationStatus.CONFIRMED;
            boolean mentorConfirmed = booking.getMentorConfirmationStatus() == ConfirmationStatus.CONFIRMED;

            if (!learnerConfirmed || !mentorConfirmed) {
                booking.setCompletionReviewStatus(CompletionReviewStatus.REVIEW_REQUIRED);
                bookingRepository.save(booking);

                notificationService.notifyAdmins(
                        "SESSION_REVIEW_NEEDED",
                        "Session completion requires review",
                        "Booking #" + booking.getId() + " (\"" + sessionTitle(booking)
                                + "\") has not been mutually confirmed after " + timeoutHours + " hours.",
                        booking.getId());

                escalated++;
            }
        }
        return escalated;
    }

    // ══════════════════════════════════════════════════════════════
    //  Reschedule flow
    // ══════════════════════════════════════════════════════════════

    /**
     * Learner or mentor requests a reschedule. Transitions the booking to
     * RESCHEDULE_REQUESTED and the session to RESCHEDULED. Only allowed for
     * bookings that haven't started yet (PENDING, ACCEPTED, CONFIRMED).
     */
    @Transactional
    public Booking requestReschedule(Long bookingId, User currentUser,
            java.time.OffsetDateTime newStartTime, java.time.OffsetDateTime newEndTime, String reason) {
        Booking booking = loadBookingWithLock(bookingId);
        requireParticipant(currentUser, booking,
                "Only the learner or mentor can request a reschedule");

        if (booking.getBookingStatus() != BookingStatus.PENDING
                && booking.getBookingStatus() != BookingStatus.ACCEPTED
                && booking.getBookingStatus() != BookingStatus.CONFIRMED) {
            throw new IllegalArgumentException(
                    "Can only reschedule bookings that have not started. Current status: "
                            + booking.getBookingStatus());
        }

        if (newStartTime == null || newEndTime == null) {
            throw new IllegalArgumentException("New start and end times are required");
        }
        if (!newEndTime.isAfter(newStartTime)) {
            throw new IllegalArgumentException("New end time must be after new start time");
        }
        if (newStartTime.isBefore(java.time.OffsetDateTime.now())) {
            throw new IllegalArgumentException("New start time must be in the future");
        }

        // The per-session reschedule window is a real rule, not just a display
        // value: inside it the mentor no longer has time to prepare.
        Integer rescheduleWindowHours = booking.getSession().getRescheduleWindowHours();
        if (rescheduleWindowHours != null && booking.getSession().getStartTime() != null) {
            java.time.OffsetDateTime windowStart = booking.getSession().getStartTime()
                    .minusHours(rescheduleWindowHours);
            if (java.time.OffsetDateTime.now().isAfter(windowStart)) {
                throw new IllegalArgumentException(
                        "Reschedules must be requested at least " + rescheduleWindowHours
                                + " hours before the session starts");
            }
        }

        booking.setBookingStatus(BookingStatus.RESCHEDULE_REQUESTED);

        // Transition the session to RESCHEDULED if currently SCHEDULED or LIVE.
        com.mentorly.session.SkillSession session = booking.getSession();
        if (session.getLiveSessionStatus() == com.mentorly.session.LiveSessionStatus.SCHEDULED
                || session.getLiveSessionStatus() == com.mentorly.session.LiveSessionStatus.LIVE) {
            session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.RESCHEDULED);
            sessionRepository.save(session);
        }

        Booking saved = bookingRepository.save(booking);

        // Notify the other party
        boolean requestedByMentor = currentUser.getId().equals(session.getMentor().getId());
        Long notifyUserId = requestedByMentor
                ? booking.getLearner().getId()
                : session.getMentor().getId();
        String notifierName = requestedByMentor ? session.getMentor().getFullName() : booking.getLearner().getFullName();
        notificationService.notifyUser(
                notifyUserId,
                "SESSION_RESCHEDULED",
                "Reschedule requested",
                notifierName + " requested to reschedule \"" + sessionTitle(booking)
                        + "\" to " + newStartTime + " – " + newEndTime
                        + (reason != null && !reason.isBlank() ? ". Reason: " + reason : "."),
                saved.getId());

        return saved;
    }

    /**
     * Releases escrowed money to the mentor, exactly once.
     *
     * <p>The payment row is re-read with a pessimistic lock and its status is
     * re-checked UNDER that lock before the mentor is credited, so two callers
     * (a retry, a webhook, or two concurrent completions) cannot both pay out.
     *
     * <p>Lock order stays booking → payment → wallet: the caller already holds
     * the booking lock, this method takes the payment lock, and the wallet/user
     * lock is taken last inside {@link WalletService#addEntryForUser}.
     */
    @Transactional
    public void releaseEscrowForCompletedBooking(Booking booking) {
        BigDecimal priceAmount = booking.getSession() == null
                ? null : booking.getSession().getPriceAmount();
        boolean paidSession = priceAmount != null && priceAmount.compareTo(BigDecimal.ZERO) > 0;

        Payment existing = booking.getPayment();
        if (existing == null || existing.getId() == null) {
            if (paidSession) {
                flagMissingEscrow(booking, null);
            }
            return;
        }

        Payment payment = paymentRepository.findByIdWithLock(existing.getId()).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.ESCROWED) {
            // Already released/completed is fine (idempotent retry). Anything else on a
            // paid session means the mentor is completing without money held — never
            // pay out silently, flag it for an admin instead.
            boolean alreadySettled = payment != null
                    && (payment.getStatus() == PaymentStatus.RELEASED
                            || payment.getStatus() == PaymentStatus.COMPLETED);
            if (paidSession && !alreadySettled) {
                flagMissingEscrow(booking, payment);
            }
            return;
        }

        BigDecimal feePercent = platformFeePercent == null
                ? PlatformFee.DEFAULT_PERCENT
                : platformFeePercent;
        BigDecimal payout = PlatformFee.net(payment.getAmount(), feePercent);

        User mentor = booking.getSession().getMentor();
        SkillSession session = booking.getSession();
        walletService.addEntryForUser(mentor.getId(),
                new WalletService.WalletEntryRequest(
                        WalletTransactionType.EARNING,
                        payout,
                        "INR",
                        "Session payout: " + session.getTitle()
                                + " (after " + feePercent.stripTrailingZeros().toPlainString()
                                + "% platform fee)",
                        "BOOKING",
                        booking.getId()));

        payment.setStatus(PaymentStatus.RELEASED);
        paymentRepository.save(payment);
        mirrorPaymentStatus(booking, payment);
    }

    /**
     * A paid booking reached completion with nothing in escrow. The payout cannot
     * happen, so surface it instead of returning quietly: log at ERROR, count it,
     * and put the booking in front of an admin.
     */
    private void flagMissingEscrow(Booking booking, Payment payment) {
        LOG.error("Escrow release skipped for paid booking {}: payment status={} — flagged for admin review",
                booking.getId(), payment == null ? "none" : payment.getStatus());
        try {
            meterRegistry.counter("booking.escrow.release.skipped").increment();
        } catch (RuntimeException ignored) {
            // Metrics must never break the completion flow.
        }
        booking.setCompletionReviewStatus(CompletionReviewStatus.REVIEW_REQUIRED);
        bookingRepository.save(booking);
    }

    /**
     * Issues the cancellation refund for a booking, exactly once.
     *
     * <p>The payment row is re-read with a pessimistic lock and its status is
     * re-checked under that lock, so a retry (or two callers racing) can never
     * credit the learner's wallet twice: an already-REFUNDED payment is a no-op.
     *
     * <p>Order: lock payment → gateway refund (a failure propagates and rolls
     * back the whole cancellation) → wallet credit for wallet escrow → status
     * REFUNDED is persisted by {@link PaymentService#refundForCancellation}.
     *
     * @return the refund percentage applied (0 when there was nothing to refund)
     */
    public int refundEscrowForCancelledBooking(Booking booking, User actor) {
        Payment payment = booking.getPayment();
        if (payment == null || payment.getId() == null) {
            return 0;
        }

        Payment locked = paymentRepository.findByIdWithLock(payment.getId()).orElse(null);
        if (locked == null) {
            return 0;
        }

        // Idempotent: a retry after a successful refund must not credit again.
        if (locked.getStatus() == PaymentStatus.REFUNDED) {
            LOG.info("booking_refund_already_processed bookingId={} paymentId={}",
                    booking.getId(), locked.getId());
            mirrorPaymentStatus(booking, locked);
            return refundPercentOf(locked);
        }
        if (locked.getStatus() != PaymentStatus.ESCROWED
                && locked.getStatus() != PaymentStatus.INITIATED) {
            return 0;
        }

        // A gateway intent that was never captured has no money to return and no
        // charge to reverse: close it so it can never be paid later.
        if (locked.getStatus() == PaymentStatus.INITIATED) {
            Payment closed = paymentService.closeUncapturedPayment(locked.getId(),
                    "Booking cancelled before payment");
            mirrorPaymentStatus(booking, closed);
            LOG.info("booking_payment_closed_uncaptured bookingId={} paymentId={}",
                    booking.getId(), locked.getId());
            return 0;
        }

        int percent = cancellationPolicy.refundPercent(booking, actor, OffsetDateTime.now());
        BigDecimal refundAmount = refundPortionOf(locked.getAmount(), percent);
        BigDecimal keptAmount = locked.getAmount().subtract(refundAmount);

        // Gateway-first, idempotent refund — the external gateway is called
        // before the DB status flips; a gateway failure propagates and rolls
        // back the whole cancellation. A zero refund still closes the payment.
        Payment refunded = paymentService.refundForCancellation(locked.getId(), refundAmount,
                "Booking cancelled (" + percent + "% refund)");
        mirrorPaymentStatus(booking, refunded);
        LOG.info("booking_refund_requested bookingId={} sessionId={} paymentId={} gateway={} "
                        + "percent={} refundAmount={} keptAmount={}",
                booking.getId(), booking.getSession().getId(), locked.getId(), locked.getGateway(),
                percent, refundAmount, keptAmount);

        User learner = booking.getLearner();
        SkillSession session = booking.getSession();

        // Wallet-gateway escrow is internal money — refund it into the learner's
        // wallet (the wallet is the funding source). External-gateway payments
        // were charged at the gateway, so the refund goes back to the payer
        // there; the wallet was never debited, so no wallet credit is issued
        // (prevents a double refund).
        if (refundAmount.signum() > 0 && "wallet".equalsIgnoreCase(locked.getGateway())) {
            walletService.addEntryForUser(learner.getId(), new WalletService.WalletEntryRequest(
                    WalletTransactionType.REFUND,
                    refundAmount,
                    "INR",
                    LedgerText.description("Refund (" + percent + "%) for cancelled session: "
                            + session.getTitle()),
                    "BOOKING",
                    booking.getId()));
        }

        // A late learner cancellation leaves part of the fee with the mentor. Pay
        // it as an earning (minus the platform fee), mirroring the completion
        // payout; the reference type is distinct so it never collides with the
        // completion payout row for the same booking.
        if (keptAmount.signum() > 0) {
            BigDecimal feePercent = platformFeePercent == null
                    ? PlatformFee.DEFAULT_PERCENT
                    : platformFeePercent;
            BigDecimal mentorShare = PlatformFee.net(keptAmount, feePercent);
            walletService.addEntryForUser(session.getMentor().getId(),
                    new WalletService.WalletEntryRequest(
                            WalletTransactionType.EARNING,
                            mentorShare,
                            "INR",
                            LedgerText.description("Late-cancellation share: " + session.getTitle()
                                    + " (" + (100 - percent) + "% kept, after "
                                    + feePercent.stripTrailingZeros().toPlainString()
                                    + "% platform fee)"),
                            "BOOKING_CANCELLATION",
                            booking.getId()));
        }
        return percent;
    }

    /** The refundable share of an amount, rounded to paise. */
    private static BigDecimal refundPortionOf(BigDecimal amount, int percent) {
        if (amount == null || percent <= 0) {
            return BigDecimal.ZERO.setScale(2);
        }
        return amount.multiply(BigDecimal.valueOf(percent))
                .divide(BigDecimal.valueOf(100), 2, java.math.RoundingMode.HALF_UP);
    }

    /** Percentage actually returned by a payment that is already REFUNDED. */
    private static int refundPercentOf(Payment payment) {
        if (payment.getAmount() == null || payment.getAmount().signum() == 0
                || payment.getRefundedAmount() == null) {
            return 0;
        }
        return payment.getRefundedAmount()
                .multiply(BigDecimal.valueOf(100))
                .divide(payment.getAmount(), 0, java.math.RoundingMode.HALF_UP)
                .intValue();
    }

    /** Plain-language refund sentence for the cancellation email. */
    private static String cancellationRefundSentence(int percent) {
        if (percent >= 100) {
            return "A full refund has been issued to your wallet or original payment method.";
        }
        if (percent > 0) {
            return "A " + percent + "% refund has been issued; the remainder was retained as a "
                    + "late-cancellation fee because the cancellation was inside the "
                    + "cancellation window.";
        }
        return "No refund is due because the cancellation was made inside the cancellation window.";
    }
}
