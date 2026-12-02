package com.mentorly.booking;

import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentRepository;
import com.mentorly.session.SessionRepository;
import com.mentorly.session.SessionType;
import com.mentorly.session.SkillSession;
import com.mentorly.user.MentorVerificationStatus;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import com.mentorly.wallet.WalletLedgerEntry;
import com.mentorly.wallet.WalletLedgerEntryRepository;
import com.mentorly.wallet.WalletService;
import com.mentorly.wallet.WalletTransactionType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Item 3 concurrency tests for booking state transitions.
 *
 * <p>Deliberately NOT {@code @Transactional}: every worker must run its own
 * transaction against committed data, otherwise the threads cannot race on the
 * same rows.
 *
 * <p><b>Database:</b> H2 in MySQL mode. H2 does implement row-level
 * {@code SELECT ... FOR UPDATE}, so the pessimistic lock is exercised, but its
 * lost-update detection and lock escalation differ from MySQL/InnoDB. These
 * tests are tagged {@code concurrency} so they can be selected or excluded
 * separately, and MySQL-specific proof still needs a MySQL run (see Item 0).
 */
public abstract class BookingConcurrencyTestSupport {

    private static final int RACE_ROUNDS = 8;

    /** Rounds per race. The MySQL suite overrides this to keep CI time bounded. */
    protected int raceRounds() {
        return RACE_ROUNDS;
    }

    protected final List<Long> createdBookingIds = new ArrayList<>();
    protected final List<Long> createdSessionIds = new ArrayList<>();
    protected final List<Long> createdUserIds = new ArrayList<>();

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private EmailNotificationService emailNotificationService;

    @MockBean
    private ProfileCompletionGuard profileCompletionGuard;

    @Autowired
    protected BookingLifecycleService bookingLifecycleService;

    @Autowired
    protected BookingRepository bookingRepository;

    @Autowired
    protected PaymentRepository paymentRepository;

    @Autowired
    protected UserRepository userRepository;

    @Autowired
    protected SessionRepository sessionRepository;

    @Autowired
    protected WalletService walletService;

    @Autowired
    protected WalletLedgerEntryRepository ledgerRepository;

    @Autowired
    protected PasswordEncoder passwordEncoder;

    protected User mentor;
    protected User learner;

    @BeforeEach
    void setUp() {
        mentor = createUser(UserRole.MENTOR);
        learner = createUser(UserRole.LEARNER);
    }

    // ── (a) Learner + mentor confirm simultaneously ──────────────────────────

    @Test
    void simultaneousLearnerAndMentorConfirmation_recordsBothAndPaysOnce() throws Exception {
        for (int round = 0; round < raceRounds(); round++) {
            Long bookingId = inProgressBookingAwaitingConfirmation();
            Long learnerId = learner.getId();
            Long mentorId = mentor.getId();

            List<Throwable> failures = race(
                    () -> bookingLifecycleService.confirmSessionCompletion(bookingId, user(learnerId)),
                    () -> bookingLifecycleService.confirmSessionCompletion(bookingId, user(mentorId)));

            Booking booking = bookingRepository.findById(bookingId).orElseThrow();
            assertThat(booking.getBookingStatus())
                    .as("round %d: concurrent confirmations must both be recorded (%s)", round, failures)
                    .isEqualTo(BookingStatus.COMPLETED);
            assertThat(booking.getLearnerConfirmationStatus()).isEqualTo(ConfirmationStatus.CONFIRMED);
            assertThat(booking.getMentorConfirmationStatus()).isEqualTo(ConfirmationStatus.CONFIRMED);
            assertThat(earningEntries(bookingId))
                    .as("round %d: exactly one mentor payout", round)
                    .hasSize(1);
            assertThat(booking.getPayment().getStatus()).isEqualTo(com.mentorly.payment.PaymentStatus.RELEASED);
        }
    }

    // ── (b) Two simultaneous accepts of a wallet-paid booking ────────────────

    @Test
    void simultaneousAccepts_debitTheWalletExactlyOnce() throws Exception {
        Long learnerId = learner.getId();
        Long mentorId = mentor.getId();

        for (int round = 0; round < raceRounds(); round++) {
            credit(learnerId, new BigDecimal("200.00"));
            Long bookingId = pendingBooking(new BigDecimal("100.00"));
            Long sessionId = bookingRepository.findById(bookingId).orElseThrow().getSession().getId();

            List<Throwable> failures = race(
                    () -> bookingLifecycleService.handleStatusUpdate(bookingId, user(mentorId),
                            BookingStatus.ACCEPTED, emailNotificationService),
                    () -> bookingLifecycleService.handleStatusUpdate(bookingId, user(mentorId),
                            BookingStatus.ACCEPTED, emailNotificationService));

            assertThat(debitEntries(bookingId))
                    .as("round %d booking %d: exactly one escrow debit (failures=%s)", round, bookingId, failures)
                    .hasSize(1);
            assertThat(paymentsFor(bookingId, sessionId))
                    .as("round %d: exactly one payment row", round)
                    .hasSize(1);

            Booking booking = bookingRepository.findById(bookingId).orElseThrow();
            assertThat(booking.getBookingStatus()).isEqualTo(BookingStatus.ACCEPTED);
            BigDecimal debited = debitEntries(bookingId).get(0).getAmount().abs();
            assertThat(debited).isEqualByComparingTo("100.00");
        }
    }

    // ── (d) Two simultaneous escrow releases ─────────────────────────────────

    /**
     * Item 4: releasing escrow twice for the same payment must credit the mentor
     * once. Before the fix the release path only checked
     * {@code payment.getStatus() == ESCROWED} on an unlocked row, so two callers
     * both credited the mentor and both flipped the status.
     */
    @Test
    void simultaneousEscrowRelease_paysMentorExactlyOnce() throws Exception {
        Long learnerId = learner.getId();
        Long mentorId = mentor.getId();

        for (int round = 0; round < raceRounds(); round++) {
            credit(learnerId, new BigDecimal("200.00"));
            Long bookingId = pendingBooking(new BigDecimal("100.00"));
            bookingLifecycleService.handleStatusUpdate(bookingId, user(mentorId),
                    BookingStatus.ACCEPTED, emailNotificationService);

            assertThat(earningEntries(bookingId)).isEmpty();

            race(
                    () -> {
                        bookingLifecycleService.releaseEscrowForCompletedBooking(
                                bookingRepository.findById(bookingId).orElseThrow());
                        return null;
                    },
                    () -> {
                        bookingLifecycleService.releaseEscrowForCompletedBooking(
                                bookingRepository.findById(bookingId).orElseThrow());
                        return null;
                    });

            assertThat(earningEntries(bookingId))
                    .as("round %d booking %d: one payout only", round, bookingId)
                    .hasSize(1);
            Payment payment = bookingRepository.findById(bookingId).orElseThrow().getPayment();
            assertThat(payment.getStatus()).isEqualTo(com.mentorly.payment.PaymentStatus.RELEASED);
        }
    }

    // ── (c) Cancel racing accept ─────────────────────────────────────────────

    /**
     * The application state machine does not let "cancel" and "confirm" race:
     * confirm-completion requires {@code AWAITING_CONFIRMATION}, which the
     * scheduler only sets on IN_PROGRESS bookings, while cancel is only allowed
     * before IN_PROGRESS. The concurrent transitions that CAN happen on the same
     * row are cancel-vs-accept and cancel-vs-start; this covers cancel-vs-accept.
     */
    @Test
    void simultaneousCancelAndAccept_leaveOneConsistentOutcome() throws Exception {
        Long learnerId = learner.getId();
        Long mentorId = mentor.getId();

        for (int round = 0; round < raceRounds(); round++) {
            credit(learnerId, new BigDecimal("200.00"));
            Long bookingId = pendingBooking(new BigDecimal("100.00"));

            race(
                    () -> bookingLifecycleService.cancelBooking(bookingId, user(learnerId)),
                    () -> bookingLifecycleService.handleStatusUpdate(bookingId, user(mentorId),
                            BookingStatus.ACCEPTED, emailNotificationService));

            Booking booking = bookingRepository.findById(bookingId).orElseThrow();
            List<WalletLedgerEntry> debits = debitEntries(bookingId);
            List<WalletLedgerEntry> refunds = refundEntries(bookingId);

            if (booking.getBookingStatus() == BookingStatus.CANCELLED) {
                // Cancelled without a payout; money either never left or was refunded.
                assertThat(refunds.size()).isLessThanOrEqualTo(1);
                assertThat(debits.size() - refunds.size()).isBetween(0, 1);
                assertThat(earningEntries(bookingId)).isEmpty();
            } else {
                assertThat(booking.getBookingStatus()).isEqualTo(BookingStatus.ACCEPTED);
                assertThat(debits).as("round %d: canceled? no, accepted once", round).hasSize(1);
                assertThat(refunds).isEmpty();
            }
            assertThat(booking.getPayment() != null && booking.getPayment().getStatus()
                    == com.mentorly.payment.PaymentStatus.RELEASED)
                    .as("round %d: no payout may happen from a cancel/accept race", round)
                    .isFalse();
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private Long inProgressBookingAwaitingConfirmation() {
        credit(learner.getId(), new BigDecimal("200.00"));
        Long bookingId = pendingBooking(new BigDecimal("100.00"));
        bookingLifecycleService.handleStatusUpdate(bookingId, user(mentor.getId()),
                BookingStatus.ACCEPTED, emailNotificationService);
        elapseSession(bookingId);
        bookingLifecycleService.startBooking(bookingId, user(mentor.getId()));
        bookingLifecycleService.initiateCompletionConfirmations();
        return bookingId;
    }

    protected Long pendingBooking(BigDecimal price) {
        SkillSession session = new SkillSession();
        session.setMentor(mentor);
        session.setTitle("Race Session " + UUID.randomUUID().toString().substring(0, 8));
        session.setDescription("Session description");
        session.setSessionType(SessionType.PUBLIC);
        // Future start: accepting an already-started session is now rejected.
        // Tests that need an elapsed session call elapseSession() after accepting.
        session.setStartTime(OffsetDateTime.now().plusHours(2));
        session.setEndTime(OffsetDateTime.now().plusHours(3));
        session.setPriceAmount(price);
        session.setMeetingLink("https://example.com/meeting/" + UUID.randomUUID());
        session.setMaxParticipants(1);
        session = sessionRepository.save(session);
        createdSessionIds.add(session.getId());

        Booking booking = new Booking();
        booking.setSession(session);
        booking.setLearner(learner);
        booking.setBookingStatus(BookingStatus.PENDING);
        Booking saved = bookingRepository.save(booking);
        createdBookingIds.add(saved.getId());
        return saved.getId();
    }

    /** Moves the booking's session into the past, as the clock would after it ended. */
    protected void elapseSession(Long bookingId) {
        Booking booking = bookingRepository.findById(bookingId).orElseThrow();
        SkillSession session = booking.getSession();
        session.setStartTime(OffsetDateTime.now().minusHours(2));
        session.setEndTime(OffsetDateTime.now().minusHours(1));
        sessionRepository.save(session);
    }

    protected List<Throwable> race(Callable<?> first, Callable<?> second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Throwable> failures = new ArrayList<>();
        try {
            List<Future<?>> futures = List.of(
                    pool.submit(() -> runAfterLatch(start, first, failures)),
                    pool.submit(() -> runAfterLatch(start, second, failures)));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        return failures;
    }

    private Void runAfterLatch(CountDownLatch start, Callable<?> action, List<Throwable> failures) {
        try {
            start.await();
            action.call();
            return null;
        } catch (Throwable t) {
            synchronized (failures) {
                failures.add(t);
            }
            return null;
        }
    }

    protected User user(Long id) {
        return userRepository.findById(id).orElseThrow();
    }

    private void credit(Long userId, BigDecimal amount) {
        walletService.addEntryForUser(userId, new WalletService.WalletEntryRequest(
                WalletTransactionType.CREDIT, amount, "INR", "Race credit", "TEST", userId));
    }

    private List<WalletLedgerEntry> debitEntries(Long bookingId) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(learner.getId()).stream()
                .filter(e -> e.getType() == WalletTransactionType.DEBIT)
                .filter(e -> "BOOKING".equals(e.getReferenceType()))
                .filter(e -> bookingId.equals(e.getReferenceId()))
                .toList();
    }

    private List<WalletLedgerEntry> refundEntries(Long bookingId) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(learner.getId()).stream()
                .filter(e -> e.getType() == WalletTransactionType.REFUND)
                .filter(e -> "BOOKING".equals(e.getReferenceType()))
                .filter(e -> bookingId.equals(e.getReferenceId()))
                .toList();
    }

    private List<WalletLedgerEntry> earningEntries(Long bookingId) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(mentor.getId()).stream()
                .filter(e -> e.getType() == WalletTransactionType.EARNING)
                .filter(e -> "BOOKING".equals(e.getReferenceType()))
                .filter(e -> bookingId.equals(e.getReferenceId()))
                .toList();
    }

    private List<Payment> paymentsFor(Long bookingId, Long sessionId) {
        return paymentRepository.findBySessionId(sessionId).stream()
                .filter(p -> p.getLearnerId().equals(learner.getId()))
                .filter(p -> p.getAmount().compareTo(
                        bookingRepository.findById(bookingId).orElseThrow()
                                .getSession().getPriceAmount()) == 0)
                .toList();
    }

    /** H2 runs create-drop; the MySQL suite overrides this to delete its rows. */
    @org.junit.jupiter.api.AfterEach
    protected void cleanUpCreatedRows() {
        // nothing to do for the in-memory database
    }

    private User createUser(UserRole role) {
        String email = role.name().toLowerCase() + "+race-" + UUID.randomUUID() + "@example.com";
        User created = new User();
        created.setEmail(email);
        created.setPasswordHash(passwordEncoder.encode("Password123!"));
        created.setRole(role);
        created.setUsername(email.substring(0, email.indexOf('@')).replaceAll("[^a-zA-Z0-9_]", "")
                + UUID.randomUUID().toString().substring(0, 4));
        created.setFullName(role.name() + " Race " + UUID.randomUUID().toString().substring(0, 8));
        created.setEnabled(true);
        if (role == UserRole.MENTOR) {
            created.setVerificationStatus(MentorVerificationStatus.APPROVED);
            created.setProfileCompleted(true);
        }
        User persisted = userRepository.save(created);
        createdUserIds.add(persisted.getId());
        return persisted;
    }
}

