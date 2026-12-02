package com.mentorly.booking;

import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentStatus;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.annotation.Rollback;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Item 1 regression tests: a single participant must never be able to complete
 * a booking and release escrow on their own.
 *
 * <p>Once the scheduler moves an IN_PROGRESS booking to
 * {@code completionReviewStatus = AWAITING_CONFIRMATION}, the booking status is
 * still IN_PROGRESS. Before the fix, {@code POST /bookings/{id}/complete} and
 * {@code PATCH /bookings/{id}/status -> COMPLETED} accepted that state, marked
 * the booking COMPLETED and immediately released escrow — so whoever called
 * first (typically the mentor) got paid before the other party could confirm or
 * dispute.
 *
 * <p>Runs on H2 in MySQL mode (see Item 0 in the report).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-direct-completion;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=sa",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "app.jwt.secret=VGhpc0lzQVRlc3RTZWNyZXRLZXlGb3JKV1RBbmRUZXN0aW5nMTIzNDU2Nzg5MA==",
        "app.jwt.expiration-ms=3600000",
        "app.jwt.refresh-expiration-ms=604800000",
        "app.auth.cookies.secure=false",
        "app.oauth2.redirect-url=http://localhost:5174/auth/callback",
        "app.polygon.rpc-url=http://localhost:8545"
})
@Transactional
@Rollback
class BookingDirectCompletionTest {

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private EmailNotificationService emailNotificationService;

    @MockBean
    private ProfileCompletionGuard profileCompletionGuard;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private WalletService walletService;

    @Autowired
    private WalletLedgerEntryRepository ledgerRepository;

    @Autowired
    private BookingLifecycleService bookingLifecycleService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private User mentor;
    private User learner;
    private SkillSession pastSession;

    @BeforeEach
    void setUp() {
        mentor = createUser(uniqueEmail("mentor"), UserRole.MENTOR);
        learner = createUser(uniqueEmail("learner"), UserRole.LEARNER);
        // Future start: booking/accepting an already-started session is rejected.
        // The helper below moves it into the past once the booking is accepted.
        pastSession = createSession(mentor, new BigDecimal("100.00"),
                OffsetDateTime.now().plusHours(2),
                OffsetDateTime.now().plusHours(3));
    }

    // ── 1. POST /complete by the mentor alone ────────────────────────────────

    @Test
    void mentorPostComplete_whileAwaitingLearnerConfirmation_doesNotCompleteOrPay() throws Exception {
        Long bookingId = escrowedInProgressBookingAwaitingConfirmation();

        mockMvc.perform(post("/api/v1/bookings/{id}/complete", bookingId)
                        .with(csrf())
                        .with(user(mentor)))
                .andExpect(status().isOk());

        Booking booking = reload(bookingId);
        // The booking must NOT be completed by one side, and escrow must be intact.
        assertThat(booking.getBookingStatus()).isNotEqualTo(BookingStatus.COMPLETED);
        assertThat(booking.getPayment().getStatus()).isEqualTo(PaymentStatus.ESCROWED);
        assertThat(mentorBalance()).isEqualByComparingTo("0");
        assertThat(earningEntries(bookingId)).isEmpty();
        // The mentor's own confirmation is recorded instead.
        assertThat(booking.getMentorConfirmationStatus()).isEqualTo(ConfirmationStatus.CONFIRMED);
    }

    // ── 2. PATCH /status -> COMPLETED by the learner alone ───────────────────

    @Test
    void learnerPatchCompleted_whileAwaitingMentorConfirmation_doesNotCompleteOrPay() throws Exception {
        Long bookingId = escrowedInProgressBookingAwaitingConfirmation();

        mockMvc.perform(patch("/api/v1/bookings/{id}/status", bookingId)
                        .with(csrf())
                        .with(user(learner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\"}"))
                .andExpect(status().isOk());

        Booking booking = reload(bookingId);
        assertThat(booking.getBookingStatus()).isNotEqualTo(BookingStatus.COMPLETED);
        assertThat(booking.getPayment().getStatus()).isEqualTo(PaymentStatus.ESCROWED);
        assertThat(mentorBalance()).isEqualByComparingTo("0");
        assertThat(earningEntries(bookingId)).isEmpty();
        assertThat(booking.getLearnerConfirmationStatus()).isEqualTo(ConfirmationStatus.CONFIRMED);
    }

    // ── 3. Both confirming does complete and pays exactly once ───────────────

    @Test
    void bothParticipantsConfirm_completesAndPaysExactlyOnce() throws Exception {
        Long bookingId = escrowedInProgressBookingAwaitingConfirmation();

        mockMvc.perform(post("/api/v1/bookings/{id}/confirm-completion", bookingId)
                        .with(csrf())
                        .with(user(mentor)))
                .andExpect(status().isOk());

        // Still not paid after one confirmation.
        assertThat(mentorBalance()).isEqualByComparingTo("0");

        mockMvc.perform(post("/api/v1/bookings/{id}/confirm-completion", bookingId)
                        .with(csrf())
                        .with(user(learner)))
                .andExpect(status().isOk());

        Booking booking = reload(bookingId);
        assertThat(booking.getBookingStatus()).isEqualTo(BookingStatus.COMPLETED);
        assertThat(booking.getCompletionReviewStatus()).isEqualTo(CompletionReviewStatus.RESOLVED);
        assertThat(booking.getLearnerConfirmationStatus()).isEqualTo(ConfirmationStatus.CONFIRMED);
        assertThat(booking.getMentorConfirmationStatus()).isEqualTo(ConfirmationStatus.CONFIRMED);
        assertThat(booking.getPayment().getStatus()).isEqualTo(PaymentStatus.RELEASED);
        assertThat(mentorBalance()).isEqualByComparingTo("90.00");
        assertThat(earningEntries(bookingId)).hasSize(1);
    }

    // ── 4. A dispute blocks the mentor's own "complete" ──────────────────────

    @Test
    void learnerDispute_blocksReleaseWhenMentorCallsComplete() throws Exception {
        Long bookingId = escrowedInProgressBookingAwaitingConfirmation();

        mockMvc.perform(post("/api/v1/bookings/{id}/dispute-completion", bookingId)
                        .with(csrf())
                        .with(user(learner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"The mentor never joined the session\"}"))
                .andExpect(status().isOk());

        // Whether the endpoint reports the review state as an error or records a
        // confirmation, it must never complete the booking or pay the mentor.
        mockMvc.perform(post("/api/v1/bookings/{id}/complete", bookingId)
                .with(csrf())
                .with(user(mentor)));

        Booking booking = reload(bookingId);
        assertThat(booking.getBookingStatus()).isNotEqualTo(BookingStatus.COMPLETED);
        assertThat(booking.getPayment().getStatus()).isEqualTo(PaymentStatus.ESCROWED);
        assertThat(mentorBalance()).isEqualByComparingTo("0");
        assertThat(earningEntries(bookingId)).isEmpty();
        assertThat(booking.getLearnerConfirmationStatus()).isEqualTo(ConfirmationStatus.DISPUTED);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Wallet-paid booking on an ended session, IN_PROGRESS, moved into the
     * dual-confirmation flow by the real scheduler method.
     */
    private Long escrowedInProgressBookingAwaitingConfirmation() throws Exception {
        walletService.addEntryForUser(learner.getId(), new WalletService.WalletEntryRequest(
                WalletTransactionType.CREDIT,
                new BigDecimal("200.00"),
                "INR",
                "Test credit",
                "TEST",
                learner.getId()));

        Long bookingId = createBooking(pastSession.getId(), learner);

        mockMvc.perform(patch("/api/v1/bookings/{id}/status", bookingId)
                        .with(csrf())
                        .with(user(mentor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());

        pastSession.setStartTime(OffsetDateTime.now().minusHours(3));
        pastSession.setEndTime(OffsetDateTime.now().minusHours(1));
        sessionRepository.save(pastSession);

        mockMvc.perform(post("/api/v1/bookings/{id}/start", bookingId)
                        .with(csrf())
                        .with(user(mentor)))
                .andExpect(status().isOk());

        bookingLifecycleService.initiateCompletionConfirmations();

        Booking booking = reload(bookingId);
        assertThat(booking.getBookingStatus()).isEqualTo(BookingStatus.IN_PROGRESS);
        assertThat(booking.getCompletionReviewStatus()).isEqualTo(CompletionReviewStatus.AWAITING_CONFIRMATION);
        assertThat(booking.getPayment()).isNotNull();
        assertThat(booking.getPayment().getStatus()).isEqualTo(PaymentStatus.ESCROWED);
        return bookingId;
    }

    private Booking reload(Long bookingId) {
        return bookingRepository.findById(bookingId).orElseThrow();
    }

    private BigDecimal mentorBalance() {
        return walletService.balance(userRepository.findById(mentor.getId()).orElseThrow()).balance();
    }

    private List<WalletLedgerEntry> earningEntries(Long bookingId) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(mentor.getId()).stream()
                .filter(e -> e.getType() == WalletTransactionType.EARNING)
                .filter(e -> "BOOKING".equals(e.getReferenceType()))
                .filter(e -> bookingId.equals(e.getReferenceId()))
                .toList();
    }

    private User createUser(String email, UserRole role) {
        User user = new User();
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode("Password123!"));
        user.setRole(role);
        user.setUsername(email.substring(0, email.indexOf('@')).replaceAll("[^a-zA-Z0-9_]", "")
                + UUID.randomUUID().toString().substring(0, 4));
        user.setFullName(role.name() + " User " + UUID.randomUUID().toString().substring(0, 8));
        user.setEnabled(true);
        if (role == UserRole.MENTOR) {
            user.setVerificationStatus(MentorVerificationStatus.APPROVED);
            user.setProfileCompleted(true);
        }
        return userRepository.save(user);
    }

    private SkillSession createSession(User sessionMentor, BigDecimal price,
            OffsetDateTime start, OffsetDateTime end) {
        SkillSession session = new SkillSession();
        session.setMentor(sessionMentor);
        session.setTitle("Completion Session " + UUID.randomUUID().toString().substring(0, 8));
        session.setDescription("Session description");
        session.setSessionType(SessionType.PUBLIC);
        session.setStartTime(start);
        session.setEndTime(end);
        session.setPriceAmount(price);
        session.setMeetingLink("https://example.com/meeting/" + UUID.randomUUID());
        session.setMaxParticipants(1);
        return sessionRepository.save(session);
    }

    private Long createBooking(Long sessionId, User learnerUser) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/bookings")
                        .with(csrf())
                        .with(user(learnerUser))
                        .header("Idempotency-Key", "itest-" + UUID.randomUUID().toString().substring(0, 8))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\": %d}".formatted(sessionId)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private String uniqueEmail(String prefix) {
        return prefix + "+" + UUID.randomUUID() + "@example.com";
    }
}
