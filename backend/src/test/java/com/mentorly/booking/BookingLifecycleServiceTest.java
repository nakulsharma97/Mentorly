package com.mentorly.booking;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.certification.CertificationService;
import com.mentorly.common.ApiClientException;
import com.mentorly.notification.NotificationService;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentRepository;
import com.mentorly.payment.PaymentService;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.session.SkillSession;
import com.mentorly.session.SessionRepository;
import com.mentorly.user.MentorVerificationStatus;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import com.mentorly.wallet.WalletService;
import com.mentorly.wallet.WalletTransactionType;
import com.mentorly.waitlist.SessionWaitlistRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BookingLifecycleServiceTest {

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentService paymentService;

    @Mock
    private CertificationService certificationService;

    @Mock
    private SessionWaitlistRepository sessionWaitlistRepository;

    @Mock
    private NotificationService notificationService;

    @Mock
    private EmailNotificationService emailNotificationService;

    @Mock
    private WalletService walletService;

    @Mock
    private SessionRepository sessionRepository;

    @Mock
    private BookingIdempotencyKeyRepository bookingIdempotencyKeyRepository;

    @Mock
    private MeterRegistry meterRegistry;

    @Mock
    private CancellationPolicy cancellationPolicy;

    @Captor
    private ArgumentCaptor<Booking> bookingCaptor;

    @InjectMocks
    private BookingLifecycleService bookingLifecycleService;

    private User learner;
    private User mentor;
    private User admin;
    private User otherUser;
    private SkillSession session;
    private Booking booking;

    @BeforeEach
    void setUp() {
        learner = new User();
        learner.setId(1L);
        learner.setEmail("learner@test.com");
        learner.setRole(UserRole.LEARNER);

        mentor = new User();
        mentor.setId(2L);
        mentor.setEmail("mentor@test.com");
        mentor.setRole(UserRole.MENTOR);
        // Marketplace gates require an admin-APPROVED verification status.
        mentor.setVerificationStatus(MentorVerificationStatus.APPROVED);
        mentor.setProfileCompleted(true);

        otherUser = new User();
        otherUser.setId(3L);
        otherUser.setRole(UserRole.LEARNER);

        admin = new User();
        admin.setId(4L);
        admin.setRole(UserRole.ADMIN);

        session = new SkillSession();
        session.setId(10L);
        session.setMentor(mentor);
        session.setTitle("React Fundamentals");
        session.setPriceAmount(new BigDecimal("100.00"));
        session.setMaxParticipants(2);
        // Future session: booking/accepting an already-started session is rejected.
        session.setStartTime(OffsetDateTime.now().plusDays(1));
        session.setEndTime(OffsetDateTime.now().plusDays(1).plusHours(1));

        booking = new Booking();
        booking.setId(100L);
        booking.setLearner(learner);
        booking.setSession(session);
        booking.setBookingStatus(BookingStatus.PENDING);

        // Existing cancellation tests assume the pre-policy full refund; the policy
        // itself is covered by CancellationPolicyTest and the new tests below.
        lenient().when(cancellationPolicy.refundPercent(any(), any(), any())).thenReturn(100);
    }

    // IdempotencyKeySupport requires 8-120 character keys
    private static final String IDEM_KEY = "key-test-123456";

    // ── createBooking ───────────────────────────────────

    @Test
    void createBookingRejectsNonLearner() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.createBooking(mentor, IDEM_KEY, new BookingRequest(session.getId())));
        assertEquals("Only learners can create bookings", ex.getMessage());
    }

    @Test
    void createBookingRejectsSessionNotFound() {
        when(sessionRepository.findByIdWithLock(session.getId())).thenReturn(Optional.empty());

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class,
                () -> bookingLifecycleService.createBooking(learner, IDEM_KEY, new BookingRequest(session.getId())));
        assertEquals("Session not found", ex.getMessage());
    }

    @Test
    void createBookingRejectsSessionFromDisabledMentor() {
        // Approved but suspended: the verification flag stays, the account does not.
        mentor.setEnabled(false);
        when(sessionRepository.findByIdWithLock(session.getId())).thenReturn(Optional.of(session));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.createBooking(learner, IDEM_KEY, new BookingRequest(session.getId())));
        assertEquals("This mentor is currently unavailable.", ex.getMessage());
    }

    @Test
    void createBookingRejectsSessionFromDeletedMentor() {
        mentor.setDeletedAt(OffsetDateTime.now());
        when(sessionRepository.findByIdWithLock(session.getId())).thenReturn(Optional.of(session));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.createBooking(learner, IDEM_KEY, new BookingRequest(session.getId())));
        assertEquals("This mentor is currently unavailable.", ex.getMessage());
    }

    @Test
    void createBookingRejectsASessionThatAlreadyStarted() {
        SkillSession started = new SkillSession();
        started.setId(11L);
        started.setMentor(mentor);
        started.setTitle("Started session");
        started.setPriceAmount(new BigDecimal("100.00"));
        started.setMaxParticipants(2);
        started.setStartTime(OffsetDateTime.now().minusHours(2));
        started.setEndTime(OffsetDateTime.now().plusHours(1));
        when(sessionRepository.findByIdWithLock(11L)).thenReturn(Optional.of(started));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.createBooking(learner, IDEM_KEY,
                        new BookingRequest(11L)));

        assertEquals("This session is no longer available.", ex.getMessage());
        verify(bookingRepository, never()).save(any());
    }

    @Test
    void createBookingRejectsDuplicateBooking() {
        when(sessionRepository.findByIdWithLock(session.getId())).thenReturn(Optional.of(session));
        when(bookingRepository.existsBySessionIdAndLearnerIdAndBookingStatusIn(
                eq(session.getId()), eq(learner.getId()), anyList())).thenReturn(true);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.createBooking(learner, IDEM_KEY, new BookingRequest(session.getId())));
        assertEquals("You already have a booking for this session", ex.getMessage());
    }

    @Test
    void createBookingRejectsFullSession() {
        when(sessionRepository.findByIdWithLock(session.getId())).thenReturn(Optional.of(session));
        when(bookingRepository.countActiveBySessionIdWithLock(eq(session.getId()), anyList())).thenReturn(2L);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.createBooking(learner, IDEM_KEY, new BookingRequest(session.getId())));
        assertEquals("Session is full. Join waitlist.", ex.getMessage());
    }

    @Test
    void createBookingSuccess() {
        when(sessionRepository.findByIdWithLock(session.getId())).thenReturn(Optional.of(session));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        when(bookingIdempotencyKeyRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(bookingIdempotencyKeyRepository.findByUserIdAndEndpointAndIdempotencyKey(
                anyLong(), anyString(), anyString())).thenReturn(Optional.empty());

        Booking result = bookingLifecycleService.createBooking(learner, IDEM_KEY,
                new BookingRequest(session.getId()));

        assertNotNull(result);
        assertEquals(BookingStatus.PENDING, result.getBookingStatus());
        assertEquals(learner.getId(), result.getLearner().getId());
        verify(notificationService).notifyUser(eq(mentor.getId()), eq("BOOKING_CREATED"),
                anyString(), anyString(), any());
    }

    @Test
    void createBookingIdempotencyReplay() {
        BookingIdempotencyKey existingKey = new BookingIdempotencyKey();

        when(bookingIdempotencyKeyRepository.findByUserIdAndEndpointAndIdempotencyKey(
                eq(learner.getId()), anyString(), eq(IDEM_KEY)))
                .thenReturn(Optional.of(existingKey));
        existingKey.setBooking(booking);
        existingKey.setRequestHash(String.valueOf(session.getId()));

        Booking result = bookingLifecycleService.createBooking(learner, IDEM_KEY,
                new BookingRequest(session.getId()));

        assertEquals(booking.getId(), result.getId());
        verify(sessionRepository, never()).findByIdWithLock(anyLong());
    }

    // ── acceptBooking ───────────────────────────────────

    @Test
    void acceptBookingByMentorSuccess() {
        booking.setBookingStatus(BookingStatus.PENDING);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.acceptBooking(100L, mentor);

        assertEquals(BookingStatus.ACCEPTED, result.getBookingStatus());
    }

    @Test
    void acceptBookingByAdminSuccess() {
        User admin = new User();
        admin.setId(99L);
        admin.setRole(UserRole.ADMIN);
        booking.setBookingStatus(BookingStatus.PENDING);

        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.acceptBooking(100L, admin);

        assertEquals(BookingStatus.ACCEPTED, result.getBookingStatus());
    }

    @Test
    void acceptBookingRejectsNonMentor() {
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.acceptBooking(100L, otherUser));
        assertEquals("Only the session mentor can accept a booking", ex.getMessage());
    }

    @Test
    void acceptBookingRejectsAStaleBookingWhoseSessionStarted() {
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.acceptBooking(100L, mentor));

        assertTrue(ex.getMessage().contains("already started"));
        assertEquals(BookingStatus.PENDING, booking.getBookingStatus());
    }

    @Test
    void requestRescheduleInsideTheWindowIsRejected() {
        session.setStartTime(OffsetDateTime.now().plusHours(6));
        session.setEndTime(OffsetDateTime.now().plusHours(8));
        session.setRescheduleWindowHours(12);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.requestReschedule(100L, learner,
                        OffsetDateTime.now().plusDays(3), OffsetDateTime.now().plusDays(3).plusHours(1),
                        "Sick"));

        assertTrue(ex.getMessage().contains("12 hours"));
        assertEquals(BookingStatus.PENDING, booking.getBookingStatus());
    }

    @Test
    void acceptBookingRejectsNonPending() {
        booking.setBookingStatus(BookingStatus.COMPLETED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.acceptBooking(100L, mentor));
        assertEquals("Only pending bookings can be accepted", ex.getMessage());
    }

    // ── confirmBooking ─────────────────────────────────

    @Test
    void confirmBookingSuccess() {
        booking.setBookingStatus(BookingStatus.ACCEPTED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.confirmBooking(100L, mentor);

        assertEquals(BookingStatus.CONFIRMED, result.getBookingStatus());
        verify(emailNotificationService, times(2)).sendNotificationEmail(any(), anyString(), anyString());
    }

    @Test
    void confirmBookingRejectsWrongState() {
        booking.setBookingStatus(BookingStatus.COMPLETED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.confirmBooking(100L, mentor));
    }

    // ── startBooking ────────────────────────────────────

    @Test
    void startBookingByMentorSuccess() {
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.startBooking(100L, mentor);

        assertEquals(BookingStatus.IN_PROGRESS, result.getBookingStatus());
    }

    @Test
    void startBookingByAssignedLearnerSuccess() {
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.startBooking(100L, learner);

        assertEquals(BookingStatus.IN_PROGRESS, result.getBookingStatus());
    }

    @Test
    void startBookingByAdminSuccess() {
        User admin = new User();
        admin.setId(99L);
        admin.setRole(UserRole.ADMIN);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.startBooking(100L, admin);

        assertEquals(BookingStatus.IN_PROGRESS, result.getBookingStatus());
    }

    @Test
    void startBookingRejectsUnrelatedLearner() {
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.startBooking(100L, otherUser));

        assertEquals("Only the session mentor, assigned learner, or an admin can start a booking",
                ex.getMessage());
        verify(bookingRepository, never()).save(any());
    }

    @Test
    void startBookingRejectsUnrelatedMentor() {
        User otherMentor = new User();
        otherMentor.setId(42L);
        otherMentor.setRole(UserRole.MENTOR);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.startBooking(100L, otherMentor));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    void startBookingRejectsNullUser() {
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.startBooking(100L, null));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    void startBookingRejectsBeforeStartTime() {
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        session.setStartTime(OffsetDateTime.now().plusHours(2));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.startBooking(100L, mentor));
    }

    @Test
    void startBookingRejectsWrongState() {
        booking.setBookingStatus(BookingStatus.PENDING);
        session.setStartTime(OffsetDateTime.now().minusHours(1));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.startBooking(100L, mentor));
    }

    // ── completeBooking ─────────────────────────────────

    @Test
    void completeBookingAsAdminCompletesAndReleases() {
        // Only an admin may complete unilaterally (dispute resolution).
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        session.setEndTime(OffsetDateTime.now().minusMinutes(5));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Payment escrow = Payment.builder().id(200L).amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED).build();
        booking.setPayment(escrow);
        when(paymentRepository.findByIdWithLock(200L)).thenReturn(Optional.of(escrow));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.completeBooking(100L, admin);

        assertEquals(BookingStatus.COMPLETED, result.getBookingStatus());
        assertEquals(CompletionReviewStatus.RESOLVED, result.getCompletionReviewStatus());
        verify(certificationService).evaluateAndAward(learner);
        verify(certificationService).evaluateAndAward(mentor);
        verify(walletService).addEntryForUser(eq(mentor.getId()),
                argThat(req -> req.type() == WalletTransactionType.EARNING));
    }

    @Test
    void completeBookingByMentorRecordsConfirmationWithoutReleasingEscrow() {
        // A participant's "complete" is their own confirmation — no money moves
        // until the other side confirms too.
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        booking.setCompletionReviewStatus(CompletionReviewStatus.AWAITING_CONFIRMATION);
        session.setEndTime(OffsetDateTime.now().minusMinutes(5));
        Payment escrow = Payment.builder().id(200L).amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED).build();
        booking.setPayment(escrow);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.completeBooking(100L, mentor);

        assertEquals(BookingStatus.IN_PROGRESS, result.getBookingStatus());
        assertEquals(ConfirmationStatus.CONFIRMED, result.getMentorConfirmationStatus());
        verify(walletService, never()).addEntryForUser(anyLong(), any());
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void completeBookingRejectsWrongState() {
        booking.setBookingStatus(BookingStatus.PENDING);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.completeBooking(100L, admin));
    }

    // ── cancelBooking ───────────────────────────────────

    @Test
    void cancelPendingBookingSuccess() {
        booking.setBookingStatus(BookingStatus.PENDING);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.cancelBooking(100L, learner);

        assertEquals(BookingStatus.CANCELLED, result.getBookingStatus());
        verify(notificationService).notifyUser(eq(mentor.getId()), eq("BOOKING_CANCELLED"),
                anyString(), anyString(), eq(100L));
        verify(emailNotificationService, times(2)).sendNotificationEmail(any(), anyString(), anyString());
    }

    @Test
    void cancelBookingRejectsCompleted() {
        booking.setBookingStatus(BookingStatus.COMPLETED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.cancelBooking(100L, learner));
    }

    // ── cancelStalePendingBookings ─────────────────────

    @Test
    void cancelStalePendingBookingsCancelsExpiredRequestsAndClosesUncapturedPayments() {
        Payment initiated = Payment.builder()
                .id(310L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.INITIATED)
                .build();
        Booking stale = new Booking();
        stale.setId(700L);
        stale.setLearner(learner);
        stale.setSession(session);
        stale.setBookingStatus(BookingStatus.PENDING);
        stale.setPayment(initiated);

        when(bookingRepository.findByBookingStatusInAndSessionStartTimeLessThanEqual(
                eq(List.of(BookingStatus.PENDING)), any())).thenReturn(List.of(stale));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        int cancelled = bookingLifecycleService.cancelStalePendingBookings();

        assertEquals(1, cancelled);
        assertEquals(BookingStatus.CANCELLED, stale.getBookingStatus());
        assertEquals(PaymentStatus.FAILED, initiated.getStatus());
        verify(notificationService).notifyUser(eq(learner.getId()), eq("BOOKING_EXPIRED"),
                any(), any(), eq(700L));
    }

    @Test
    void cancelStalePendingBookingsLeavesBookingsThatAreAlreadyAccepted() {
        Booking accepted = new Booking();
        accepted.setId(701L);
        accepted.setLearner(learner);
        accepted.setSession(session);
        accepted.setBookingStatus(BookingStatus.ACCEPTED);

        // The query can return a row a concurrent accept already moved on.
        when(bookingRepository.findByBookingStatusInAndSessionStartTimeLessThanEqual(
                eq(List.of(BookingStatus.PENDING)), any())).thenReturn(List.of(accepted));

        assertEquals(0, bookingLifecycleService.cancelStalePendingBookings());
        assertEquals(BookingStatus.ACCEPTED, accepted.getBookingStatus());
        verify(bookingRepository, never()).save(any());
    }

    // ── holdEscrowForAcceptedBooking ────────────────────

    @Test
    void holdEscrowDeductsFromLearnerWallet() {
        when(walletService.balance(learner)).thenReturn(new WalletService.WalletBalance(
                new BigDecimal("200.00"), "CREDITS"));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.holdEscrowForAcceptedBooking(booking);

        verify(walletService).addEntryForUser(eq(learner.getId()),
                argThat(req -> req.amount().compareTo(new BigDecimal("100.00")) == 0 &&
                        req.type() == WalletTransactionType.DEBIT));
        verify(paymentRepository).save(argThat(p ->
                p.getStatus() == PaymentStatus.ESCROWED &&
                new BigDecimal("100.00").compareTo(p.getAmount()) == 0));
    }

    @Test
    void holdEscrowRejectsInsufficientBalance() {
        when(walletService.balance(learner)).thenReturn(new WalletService.WalletBalance(
                new BigDecimal("50.00"), "CREDITS"));

        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.holdEscrowForAcceptedBooking(booking));
    }

    @Test
    void holdEscrowSkipsWhenGatewayPaymentAlreadyEscrowed() {
        // A learner who paid through the gateway already has an ESCROWED
        // payment — the mentor's accept must succeed even with an empty wallet
        // (the wallet was never the funding source) and must not touch it.
        Payment escrowed = Payment.builder()
                .id(210L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED)
                .gateway("razorpay")
                .build();
        booking.setPayment(escrowed);

        bookingLifecycleService.holdEscrowForAcceptedBooking(booking);

        verify(walletService, never()).addEntryForUser(anyLong(), any());
        verify(paymentRepository, never()).save(any());
        verify(bookingRepository, never()).save(any());
    }

    @Test
    void holdEscrowSkipsWhenGatewayIntentInFlight() {
        // INITIATED = a gateway order was created but not yet captured. Nothing
        // has been charged, so the wallet must not be debited on top of it
        // (double-charge) nor block acceptance for a wallet-less learner.
        Payment initiated = Payment.builder()
                .id(211L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.INITIATED)
                .gateway("razorpay")
                .build();
        booking.setPayment(initiated);

        bookingLifecycleService.holdEscrowForAcceptedBooking(booking);

        verify(walletService, never()).addEntryForUser(anyLong(), any());
        verify(paymentRepository, never()).save(any());
        verify(bookingRepository, never()).save(any());
    }

    // ── releaseEscrowForCompletedBooking ─────────────────

    @Test
    void releaseEscrowPaysMentorMinusFee() {
        Payment escrowedPayment = Payment.builder()
                .id(200L)
                .amount(new BigDecimal("100.00"))
                .currency("INR")
                .status(PaymentStatus.ESCROWED)
                .build();
        booking.setPayment(escrowedPayment);
        when(paymentRepository.findByIdWithLock(200L)).thenReturn(Optional.of(escrowedPayment));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.releaseEscrowForCompletedBooking(booking);

        verify(walletService).addEntryForUser(eq(mentor.getId()),
                argThat(req -> req.amount().compareTo(new BigDecimal("90.00")) == 0 &&
                        req.type() == WalletTransactionType.EARNING));
        verify(paymentRepository).save(argThat(p -> p.getStatus() == PaymentStatus.RELEASED));
    }

    @Test
    void releaseEscrowFlagsAPaidBookingWithNoPaymentInsteadOfPayingSilently() {
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.releaseEscrowForCompletedBooking(booking);

        verify(walletService, never()).addEntryForUser(anyLong(), any());
        verify(paymentRepository, never()).save(any());
        assertEquals(CompletionReviewStatus.REVIEW_REQUIRED, booking.getCompletionReviewStatus());
        verify(bookingRepository).save(booking);
    }

    @Test
    void releaseEscrowFlagsAnInitiatedPaymentInsteadOfPayingSilently() {
        Payment initiated = Payment.builder()
                .id(212L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.INITIATED)
                .build();
        booking.setPayment(initiated);
        when(paymentRepository.findByIdWithLock(212L)).thenReturn(Optional.of(initiated));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.releaseEscrowForCompletedBooking(booking);

        verify(walletService, never()).addEntryForUser(anyLong(), any());
        assertEquals(CompletionReviewStatus.REVIEW_REQUIRED, booking.getCompletionReviewStatus());
    }

    @Test
    void releaseEscrowDoesNotFlagAnAlreadyReleasedPayment() {
        Payment released = Payment.builder()
                .id(213L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.RELEASED)
                .build();
        booking.setPayment(released);
        when(paymentRepository.findByIdWithLock(213L)).thenReturn(Optional.of(released));

        bookingLifecycleService.releaseEscrowForCompletedBooking(booking);

        verify(walletService, never()).addEntryForUser(anyLong(), any());
        assertNotEquals(CompletionReviewStatus.REVIEW_REQUIRED, booking.getCompletionReviewStatus());
    }

    @Test
    void completionIsBlockedWhileThePaymentIsOnlyInitiated() {
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        booking.setPayment(Payment.builder()
                .id(214L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.INITIATED)
                .build());
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        User admin = new User();
        admin.setId(3L);
        admin.setRole(UserRole.ADMIN);

        assertThrows(IllegalStateException.class,
                () -> bookingLifecycleService.completeBooking(100L, admin));
        verify(walletService, never()).addEntryForUser(anyLong(), any());
    }

    // ── refundEscrowForCancelledBooking ──────────────────

    @Test
    void refundEscrowReturnsFundsToLearnerForWalletEscrow() {
        // Wallet-gateway escrow: the learner's wallet is credited AND the
        // gateway-first primitive is invoked (which is idempotent + skips the
        // external call for wallet payments).
        Payment escrowedPayment = Payment.builder()
                .id(200L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED)
                .gateway("wallet")
                .build();
        booking.setPayment(escrowedPayment);
        when(paymentRepository.findByIdWithLock(200L)).thenReturn(Optional.of(escrowedPayment));
        when(paymentService.refundForCancellation(200L, new BigDecimal("100.00"), "Booking cancelled (100% refund)"))
                .thenReturn(escrowedPayment);

        int refundPercent = bookingLifecycleService.refundEscrowForCancelledBooking(booking, learner);

        assertEquals(100, refundPercent);
        verify(paymentService).refundForCancellation(200L, new BigDecimal("100.00"), "Booking cancelled (100% refund)");
        verify(walletService).addEntryForUser(eq(learner.getId()),
                argThat(req -> req.amount().compareTo(new BigDecimal("100.00")) == 0 &&
                        req.type() == WalletTransactionType.REFUND));
    }

    @Test
    void refundEscrowForExternalGatewayCreditsNoWallet() {
        // External-gateway escrow: money goes back to the payer at the gateway,
        // so no wallet credit is issued (prevents a double refund).
        Payment escrowedPayment = Payment.builder()
                .id(201L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED)
                .gateway("razorpay")
                .build();
        booking.setPayment(escrowedPayment);
        when(paymentRepository.findByIdWithLock(201L)).thenReturn(Optional.of(escrowedPayment));
        when(paymentService.refundForCancellation(201L, new BigDecimal("100.00"), "Booking cancelled (100% refund)"))
                .thenReturn(escrowedPayment);

        int refundPercent = bookingLifecycleService.refundEscrowForCancelledBooking(booking, learner);

        assertEquals(100, refundPercent);
        verify(paymentService).refundForCancellation(201L, new BigDecimal("100.00"), "Booking cancelled (100% refund)");
        verify(walletService, never()).addEntryForUser(anyLong(), any());
    }

    @Test
    void refundEscrowSkipsIfNoPayment() {
        assertEquals(0, bookingLifecycleService.refundEscrowForCancelledBooking(booking, learner));
        verify(paymentService, never()).refundForCancellation(anyLong(), any(), anyString());
        verify(walletService, never()).addEntryForUser(anyLong(), any());
    }

    @Test
    void cancelConfirmedBookingRequestsGatewayRefund() {
        // Direct POST /bookings/{id}/cancel on a confirmed booking must route
        // through the gateway-first primitive (not just flip the DB status).
        Payment escrowedPayment = Payment.builder()
                .id(202L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED)
                .gateway("razorpay")
                .build();
        booking.setPayment(escrowedPayment);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.findByIdWithLock(202L)).thenReturn(Optional.of(escrowedPayment));
        when(paymentService.refundForCancellation(202L, new BigDecimal("100.00"), "Booking cancelled (100% refund)"))
                .thenReturn(escrowedPayment);

        Booking result = bookingLifecycleService.cancelBooking(100L, learner);

        assertEquals(BookingStatus.CANCELLED, result.getBookingStatus());
        verify(paymentService).refundForCancellation(202L, new BigDecimal("100.00"), "Booking cancelled (100% refund)");
    }

    @Test
    void refundEscrowIsIdempotentWhenPaymentAlreadyRefunded() {
        // A retry (or a second cancel path) must never credit the wallet twice.
        Payment alreadyRefunded = Payment.builder()
                .id(203L)
                .amount(new BigDecimal("100.00"))
                .refundedAmount(new BigDecimal("100.00"))
                .status(PaymentStatus.REFUNDED)
                .gateway("wallet")
                .build();
        booking.setPayment(alreadyRefunded);
        when(paymentRepository.findByIdWithLock(203L)).thenReturn(Optional.of(alreadyRefunded));

        int refundPercent = bookingLifecycleService.refundEscrowForCancelledBooking(booking, learner);

        assertEquals(100, refundPercent);
        verify(walletService, never()).addEntryForUser(anyLong(), any());
        verify(paymentService, never()).refundForCancellation(anyLong(), any(), anyString());
    }

    @Test
    void lateLearnerCancellationRefundsThePolicyShareAndPaysTheMentorTheRest() {
        when(cancellationPolicy.refundPercent(any(), any(), any())).thenReturn(50);
        Payment escrowed = Payment.builder()
                .id(204L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED)
                .gateway("wallet")
                .build();
        booking.setPayment(escrowed);
        when(paymentRepository.findByIdWithLock(204L)).thenReturn(Optional.of(escrowed));
        when(paymentService.refundForCancellation(eq(204L), eq(new BigDecimal("50.00")), anyString()))
                .thenReturn(escrowed);

        int percent = bookingLifecycleService.refundEscrowForCancelledBooking(booking, learner);

        assertEquals(50, percent);
        verify(paymentService).refundForCancellation(eq(204L), eq(new BigDecimal("50.00")), anyString());
        // Learner gets the 50% refund back into the wallet it was taken from.
        verify(walletService).addEntryForUser(eq(learner.getId()),
                argThat(req -> req.type() == WalletTransactionType.REFUND
                        && req.amount().compareTo(new BigDecimal("50.00")) == 0));
        // Mentor keeps the other 50, minus the 10% platform fee → 45.00.
        verify(walletService).addEntryForUser(eq(mentor.getId()),
                argThat(req -> req.type() == WalletTransactionType.EARNING
                        && req.amount().compareTo(new BigDecimal("45.00")) == 0));
    }

    @Test
    void cancellingBeforePaymentCaptureClosesTheIntentWithoutARefund() {
        Payment initiated = Payment.builder()
                .id(205L)
                .amount(new BigDecimal("100.00"))
                .status(PaymentStatus.INITIATED)
                .gateway("razorpay")
                .build();
        booking.setPayment(initiated);
        when(paymentRepository.findByIdWithLock(205L)).thenReturn(Optional.of(initiated));
        when(paymentService.closeUncapturedPayment(eq(205L), anyString())).thenReturn(initiated);

        int percent = bookingLifecycleService.refundEscrowForCancelledBooking(booking, learner);

        assertEquals(0, percent);
        verify(paymentService).closeUncapturedPayment(eq(205L), anyString());
        verify(paymentService, never()).refundForCancellation(anyLong(), any(), anyString());
        verify(walletService, never()).addEntryForUser(anyLong(), any());
    }

    @Test
    void cancellingThroughTheStatusEndpointSendsOneCancellationEmail() {
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.handleStatusUpdate(100L, learner, BookingStatus.CANCELLED,
                emailNotificationService);

        // cancelBooking() owns the single cancellation email (it states the refund
        // percentage); the status path must not send a second one.
        verify(emailNotificationService, never()).sendBookingCancelled(any(), any(), anyInt());
    }

    // ── handleStatusUpdate (switch) ─────────────────────

    @Test
    void handleStatusUpdateAccepted() {
        booking.setBookingStatus(BookingStatus.PENDING);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(walletService.balance(learner)).thenReturn(new WalletService.WalletBalance(
                new BigDecimal("200.00"), "CREDITS"));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.handleStatusUpdate(100L, mentor,
                BookingStatus.ACCEPTED, emailNotificationService);

        assertEquals(BookingStatus.ACCEPTED, result.getBookingStatus());
        verify(emailNotificationService).sendBookingAccepted(learner, mentor, session);
    }

    @Test
    void handleStatusUpdateCompletedByAdmin() {
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        session.setEndTime(OffsetDateTime.now().minusMinutes(5));
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // Completing a booking needs a real payment escrowed for releaseEscrow to proceed
        Payment escrow = Payment.builder().id(200L).amount(new BigDecimal("100.00")).status(PaymentStatus.ESCROWED).build();
        booking.setPayment(escrow);
        when(paymentRepository.findByIdWithLock(200L)).thenReturn(Optional.of(escrow));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.handleStatusUpdate(100L, admin,
                BookingStatus.COMPLETED, emailNotificationService);

        assertEquals(BookingStatus.COMPLETED, result.getBookingStatus());
    }

    @Test
    void handleStatusUpdateCompletedByMentorOnlyDoesNotComplete() {
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        booking.setCompletionReviewStatus(CompletionReviewStatus.AWAITING_CONFIRMATION);
        session.setEndTime(OffsetDateTime.now().minusMinutes(5));
        Payment escrow = Payment.builder().id(200L).amount(new BigDecimal("100.00"))
                .status(PaymentStatus.ESCROWED).build();
        booking.setPayment(escrow);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.handleStatusUpdate(100L, mentor,
                BookingStatus.COMPLETED, emailNotificationService);

        assertEquals(BookingStatus.IN_PROGRESS, result.getBookingStatus());
        verify(emailNotificationService, never()).sendBookingCompleted(any(), any(), any());
        verify(walletService, never()).addEntryForUser(anyLong(), any());
    }

    @Test
    void handleStatusUpdateCancelled() {
        booking.setBookingStatus(BookingStatus.PENDING);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingLifecycleService.handleStatusUpdate(100L, learner,
                BookingStatus.CANCELLED, emailNotificationService);

        assertEquals(BookingStatus.CANCELLED, result.getBookingStatus());
    }

    @Test
    void handleStatusUpdateInvalidTransition() {
        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.handleStatusUpdate(100L, mentor,
                        BookingStatus.IN_PROGRESS, emailNotificationService));
    }

    // ── promoteDueBookings ──────────────────────────────

    @Test
    void promoteDueBookingsPromotesEligibleBookings() {
        Booking dueBooking = new Booking();
        dueBooking.setId(101L);
        dueBooking.setBookingStatus(BookingStatus.CONFIRMED);
        dueBooking.setLearner(learner);
        SkillSession dueSession = new SkillSession();
        dueSession.setTitle("Test");
        dueBooking.setSession(dueSession);

        when(bookingRepository.findByBookingStatusInAndSessionStartTimeLessThanEqual(anyList(), any()))
                .thenReturn(List.of(dueBooking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        int promoted = bookingLifecycleService.promoteDueBookings();

        assertEquals(1, promoted);
        assertEquals(BookingStatus.IN_PROGRESS, dueBooking.getBookingStatus());
        verify(emailNotificationService, times(2)).sendNotificationEmail(any(), anyString(), anyString());
    }

    // ── recordMentorJoin → SCHEDULED → LIVE ──────────────────────────────

    @Test
    void recordMentorJoinTransitionsScheduledToLive() {
        com.mentorly.session.LiveSessionStatus originalStatus = com.mentorly.session.LiveSessionStatus.SCHEDULED;
        session.setLiveSessionStatus(originalStatus);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.recordMentorJoin(100L, mentor);

        assertEquals(com.mentorly.session.LiveSessionStatus.LIVE, session.getLiveSessionStatus());
        verify(sessionRepository).save(session);
    }

    @Test
    void recordMentorJoinDoesNotDowngradeLiveToScheduled() {
        session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.LIVE);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        bookingLifecycleService.recordMentorJoin(100L, mentor);

        assertEquals(com.mentorly.session.LiveSessionStatus.LIVE, session.getLiveSessionStatus());
        verify(sessionRepository, never()).save(session);
    }

    // ── initiateCompletionConfirmations → LIVE → ENDED ──────────────────

    @Test
    void initiateCompletionConfirmationsTransitionsLiveToEnded() {
        session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.LIVE);
        session.setEndTime(OffsetDateTime.now().minusHours(1)); // session already ended
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        booking.setCompletionReviewStatus(CompletionReviewStatus.NOT_APPLICABLE);
        booking.setSession(session);

        when(bookingRepository.findByBookingStatusIn(List.of(BookingStatus.IN_PROGRESS)))
                .thenReturn(List.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        int initiated = bookingLifecycleService.initiateCompletionConfirmations();

        assertEquals(1, initiated);
        assertEquals(com.mentorly.session.LiveSessionStatus.ENDED, session.getLiveSessionStatus());
        assertEquals(CompletionReviewStatus.AWAITING_CONFIRMATION, booking.getCompletionReviewStatus());
        verify(sessionRepository).save(session);
    }

    @Test
    void initiateCompletionConfirmationsDoesNotEndScheduledSession() {
        session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.SCHEDULED);
        session.setEndTime(OffsetDateTime.now().minusHours(1)); // session already ended
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        booking.setCompletionReviewStatus(CompletionReviewStatus.NOT_APPLICABLE);
        booking.setSession(session);

        when(bookingRepository.findByBookingStatusIn(List.of(BookingStatus.IN_PROGRESS)))
                .thenReturn(List.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        int initiated = bookingLifecycleService.initiateCompletionConfirmations();

        assertEquals(1, initiated);
        assertEquals(com.mentorly.session.LiveSessionStatus.SCHEDULED, session.getLiveSessionStatus());
        verify(sessionRepository, never()).save(session);
    }

    // ── requestReschedule → RESCHEDULE_REQUESTED / RESCHEDULED ───────────

    @Test
    void requestRescheduleTransitionsBookingAndSession() {
        session.setLiveSessionStatus(com.mentorly.session.LiveSessionStatus.SCHEDULED);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OffsetDateTime newStart = OffsetDateTime.now().plusDays(3);
        OffsetDateTime newEnd = newStart.plusHours(1);
        Booking result = bookingLifecycleService.requestReschedule(
                100L, mentor, newStart, newEnd, "Conflict on original date");

        assertEquals(BookingStatus.RESCHEDULE_REQUESTED, result.getBookingStatus());
        assertEquals(com.mentorly.session.LiveSessionStatus.RESCHEDULED, session.getLiveSessionStatus());
        verify(notificationService).notifyUser(
                eq(learner.getId()),
                eq("SESSION_RESCHEDULED"),
                anyString(),
                anyString(),
                anyLong());
    }

    @Test
    void requestRescheduleRejectsInProgressBooking() {
        booking.setBookingStatus(BookingStatus.IN_PROGRESS);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        OffsetDateTime newStart = OffsetDateTime.now().plusDays(3);
        OffsetDateTime newEnd = newStart.plusHours(1);
        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.requestReschedule(
                        100L, mentor, newStart, newEnd, "Need to change time"));
    }

    @Test
    void requestRescheduleRejectsCompletedBooking() {
        booking.setBookingStatus(BookingStatus.COMPLETED);
        when(bookingRepository.findByIdWithLock(100L)).thenReturn(Optional.of(booking));

        OffsetDateTime newStart = OffsetDateTime.now().plusDays(3);
        OffsetDateTime newEnd = newStart.plusHours(1);
        assertThrows(IllegalArgumentException.class,
                () -> bookingLifecycleService.requestReschedule(
                        100L, mentor, newStart, newEnd, "Need to change time"));
    }

}
