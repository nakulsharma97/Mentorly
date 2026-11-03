package com.mentorly.booking;

import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentRepository;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.payment.RazorpayAdapter;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Item 2 regression matrix: BOTH cancellation endpoints must refund the same
 * way.
 *
 * <p>{@code PATCH /bookings/{id}/status -> CANCELLED} ran cancel + refund, but
 * {@code POST /bookings/{id}/cancel} only ran {@code cancelBooking()}, whose
 * refund helper flips a wallet-escrow payment to REFUNDED without ever crediting
 * the learner's wallet ("the wallet is credited by the caller"). The matrix
 * below runs every payment type through both endpoints and asserts payment
 * status, wallet balance and the exact number of REFUND ledger entries.
 *
 * <p>Runs on H2 in MySQL mode (see Item 0 in the report).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-cancel-refund;MODE=MySQL;DB_CLOSE_DELAY=-1",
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
class BookingCancellationRefundTest {

    /** The two endpoints that cancel a booking. */
    private static final String ENDPOINT_STATUS = "status";
    private static final String ENDPOINT_CANCEL = "cancel";

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private EmailNotificationService emailNotificationService;

    @MockBean
    private ProfileCompletionGuard profileCompletionGuard;

    @MockBean
    private RazorpayAdapter razorpayAdapter;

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
    private PaymentRepository paymentRepository;

    @Autowired
    private WalletService walletService;

    @Autowired
    private WalletLedgerEntryRepository ledgerRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private User mentor;
    private User learner;

    @BeforeEach
    void setUp() {
        mentor = createUser(UserRole.MENTOR);
        learner = createUser(UserRole.LEARNER);
        when(razorpayAdapter.getGatewaySlug()).thenReturn("razorpay");
    }

    // ── 1. Wallet-escrowed payment ───────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = { ENDPOINT_STATUS, ENDPOINT_CANCEL })
    void walletEscrow_refundsWalletExactlyOnce(String endpoint) throws Exception {
        credit(learner, "200.00");
        Long bookingId = acceptedBooking(new BigDecimal("100.00"));
        acceptByMentor(bookingId); // holds wallet escrow: 200 - 100 = 100

        assertThat(learnerBalance()).isEqualByComparingTo("100.00");
        assertThat(refundEntries(bookingId)).isEmpty();

        cancel(endpoint, bookingId);

        assertThat(reload(bookingId).getBookingStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(reload(bookingId).getPayment().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(learnerBalance()).isEqualByComparingTo("200.00");
        assertThat(refundEntries(bookingId)).hasSize(1);
    }

    // ── 2. Gateway escrow (captured at the gateway) ──────────────────────────

    @ParameterizedTest
    @ValueSource(strings = { ENDPOINT_STATUS, ENDPOINT_CANCEL })
    void gatewayEscrow_refundsThroughGatewayWithoutWalletCredit(String endpoint) throws Exception {
        Long bookingId = acceptedBooking(new BigDecimal("100.00"));
        attachPayment(bookingId, "razorpay", PaymentStatus.ESCROWED, "pay_rzp_" + UUID.randomUUID());
        acceptByMentor(bookingId); // settles ACCEPTED; the gateway escrow holds the money
        when(razorpayAdapter.processRefund(anyString(), any(), anyString())).thenReturn("rfnd_1");

        cancel(endpoint, bookingId);

        assertThat(reload(bookingId).getBookingStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(reload(bookingId).getPayment().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(learnerBalance()).isEqualByComparingTo("0");
        assertThat(refundEntries(bookingId)).isEmpty();
    }

    // ── 3. Gateway intent that was never captured ────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = { ENDPOINT_STATUS, ENDPOINT_CANCEL })
    void gatewayInitiatedIntact_noGatewayCallAndNoWalletCredit(String endpoint) throws Exception {
        Long bookingId = acceptedBooking(new BigDecimal("100.00"));
        attachPayment(bookingId, "razorpay", PaymentStatus.INITIATED, null);
        acceptByMentor(bookingId); // nothing captured yet; the wallet must stay untouched

        cancel(endpoint, bookingId);

        assertThat(reload(bookingId).getBookingStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(reload(bookingId).getPayment().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(learnerBalance()).isEqualByComparingTo("0");
        assertThat(refundEntries(bookingId)).isEmpty();
    }

    // ── 4. Free (₹0) session ─────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = { ENDPOINT_STATUS, ENDPOINT_CANCEL })
    void freeSession_cancelsWithoutRefund(String endpoint) throws Exception {
        Long bookingId = acceptedBooking(BigDecimal.ZERO);
        acceptByMentor(bookingId);

        cancel(endpoint, bookingId);

        assertThat(reload(bookingId).getBookingStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(reload(bookingId).getPayment()).isNull();
        assertThat(learnerBalance()).isEqualByComparingTo("0");
        assertThat(refundEntries(bookingId)).isEmpty();
    }

    // ── 5. No payment at all (still PENDING) ─────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = { ENDPOINT_STATUS, ENDPOINT_CANCEL })
    void pendingBookingWithoutPayment_cancelsWithoutRefund(String endpoint) throws Exception {
        Long bookingId = createBooking(createSession(new BigDecimal("100.00"), mentor));

        cancel(endpoint, bookingId);

        assertThat(reload(bookingId).getBookingStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(reload(bookingId).getPayment()).isNull();
        assertThat(learnerBalance()).isEqualByComparingTo("0");
        assertThat(refundEntries(bookingId)).isEmpty();
    }

    // ── 6. A retried cancel never creates a second REFUND entry ──────────────

    @Test
    void repeatedCancellation_neverCreatesSecondRefundEntry() throws Exception {
        credit(learner, "200.00");
        Long bookingId = acceptedBooking(new BigDecimal("100.00"));
        acceptByMentor(bookingId);

        cancel(ENDPOINT_CANCEL, bookingId);
        // A retry of either endpoint must not mint a second refund. The booking
        // is already CANCELLED, so the state guard rejects it.
        mockMvc.perform(post("/api/v1/bookings/{id}/cancel", bookingId)
                        .with(csrf())
                        .with(user(learner)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(patch("/api/v1/bookings/{id}/status", bookingId)
                        .with(csrf())
                        .with(user(learner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isBadRequest());

        assertThat(learnerBalance()).isEqualByComparingTo("200.00");
        assertThat(refundEntries(bookingId)).hasSize(1);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private void cancel(String endpoint, Long bookingId) throws Exception {
        if (ENDPOINT_STATUS.equals(endpoint)) {
            mockMvc.perform(patch("/api/v1/bookings/{id}/status", bookingId)
                            .with(csrf())
                            .with(user(learner))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"CANCELLED\"}"))
                    .andExpect(status().isOk());
        } else {
            mockMvc.perform(post("/api/v1/bookings/{id}/cancel", bookingId)
                            .with(csrf())
                            .with(user(learner)))
                    .andExpect(status().isOk());
        }
    }

    private Long acceptedBooking(BigDecimal price) throws Exception {
        SkillSession session = createSession(price, mentor);
        return createBooking(session);
    }

    private void acceptByMentor(Long bookingId) throws Exception {
        mockMvc.perform(patch("/api/v1/bookings/{id}/status", bookingId)
                        .with(csrf())
                        .with(user(mentor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());
    }

    private void attachPayment(Long bookingId, String gateway, PaymentStatus status, String gatewayPaymentId) {
        Booking booking = reload(bookingId);
        Payment payment = Payment.builder()
                .orderId("ORDER_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase())
                .paymentId(gatewayPaymentId)
                .learnerId(learner.getId())
                .mentorId(mentor.getId())
                .sessionId(booking.getSession().getId())
                .amount(booking.getSession().getPriceAmount())
                .currency("INR")
                .gateway(gateway)
                .status(status)
                .createdAt(OffsetDateTime.now())
                .build();
        payment = paymentRepository.save(payment);
        booking.setPayment(payment);
        bookingRepository.save(booking);
    }

    private Long createBooking(SkillSession session) throws Exception {
        String body = mockMvc.perform(post("/api/v1/bookings")
                        .with(csrf())
                        .with(user(learner))
                        .header("Idempotency-Key", "cancel-it-" + UUID.randomUUID().toString().substring(0, 8))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\": %d}".formatted(session.getId())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    private Booking reload(Long bookingId) {
        return bookingRepository.findById(bookingId).orElseThrow();
    }

    private BigDecimal learnerBalance() {
        return walletService.balance(userRepository.findById(learner.getId()).orElseThrow()).balance();
    }

    private List<WalletLedgerEntry> refundEntries(Long bookingId) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(learner.getId()).stream()
                .filter(e -> e.getType() == WalletTransactionType.REFUND)
                .filter(e -> "BOOKING".equals(e.getReferenceType()))
                .filter(e -> bookingId.equals(e.getReferenceId()))
                .toList();
    }

    private void credit(User user, String amount) {
        walletService.addEntryForUser(user.getId(), new WalletService.WalletEntryRequest(
                WalletTransactionType.CREDIT, new BigDecimal(amount), "INR", "Test credit", "TEST", user.getId()));
    }

    private User createUser(UserRole role) {
        String email = role.name().toLowerCase() + "+" + UUID.randomUUID() + "@example.com";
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

    private SkillSession createSession(BigDecimal price, User sessionMentor) {
        SkillSession session = new SkillSession();
        session.setMentor(sessionMentor);
        session.setTitle("Cancel Session " + UUID.randomUUID().toString().substring(0, 8));
        session.setDescription("Session description");
        session.setSessionType(SessionType.PUBLIC);
        session.setStartTime(OffsetDateTime.now().plusDays(2));
        session.setEndTime(OffsetDateTime.now().plusDays(2).plusHours(1));
        session.setPriceAmount(price);
        session.setMeetingLink("https://example.com/meeting/" + UUID.randomUUID());
        session.setMaxParticipants(1);
        return sessionRepository.save(session);
    }
}
