package com.mentorly.booking;

import com.mentorly.certification.CertificationService;
import com.mentorly.common.GlobalExceptionHandler;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.config.EndpointRateLimitFilter;
import com.mentorly.config.JwtAuthenticationFilter;
import com.mentorly.config.MaintenanceModeFilter;
import com.mentorly.config.RequestTraceFilter;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.notification.NotificationService;
import com.mentorly.payment.Payment;
import com.mentorly.payment.PaymentRepository;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.session.SessionRepository;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import com.mentorly.waitlist.SessionWaitlistRepository;
import com.mentorly.wallet.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/v1/bookings} returns a read model, not the JPA entity.
 *
 * <p>These tests pin the per-role contract: the field names the SPA reads stay,
 * while contact columns and payment gateway internals never leave the server.
 */
@WebMvcTest(BookingController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class BookingListResponseTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private BookingRepository bookingRepository;

    @MockBean
    private WalletService walletService;

    @MockBean
    private EmailNotificationService emailService;

    @MockBean
    private BookingLifecycleService bookingLifecycleService;

    @MockBean
    private SessionRepository sessionRepository;

    @MockBean
    private PaymentRepository paymentRepository;

    @MockBean
    private NotificationService notificationService;

    @MockBean
    private CertificationService certificationService;

    @MockBean
    private SessionWaitlistRepository sessionWaitlistRepository;

    @MockBean
    private BookingIdempotencyKeyRepository bookingIdempotencyKeyRepository;

    @MockBean
    private MeterRegistry meterRegistry;

    @MockBean
    private ProfileCompletionGuard profileCompletionGuard;

    @MockBean
    private JwtAuthenticationFilter jwtAuthenticationFilter;

    @MockBean
    private EndpointRateLimitFilter endpointRateLimitFilter;

    @MockBean
    private RequestTraceFilter requestTraceFilter;

    @MockBean
    private MaintenanceModeFilter maintenanceModeFilter;

    @MockBean
    private UserDetailsService userDetailsService;

    @MockBean
    private UserRepository userRepository;

    @MockBean
    private com.mentorly.auth.OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    @MockBean
    private com.mentorly.auth.OAuth2LoginFailureHandler oAuth2LoginFailureHandler;

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private static User user(Long id, UserRole role, String name, String email) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setFullName(name);
        user.setUsername(name.toLowerCase().replace(' ', '.'));
        user.setEmail(email);
        user.setPasswordHash("$2a$10$hash-that-must-never-leak");
        user.setPhoneNumber("+919999999999");
        user.setWalletAddress("0xWALLETADDRESS");
        user.setCountry("India");
        user.setHeadline("Backend mentor");
        user.setSkills("[{\"name\":\"Java\"}]");
        user.setCreatedAt(OffsetDateTime.now().minusDays(30));
        user.setLastActiveAt(OffsetDateTime.now().minusMinutes(2));
        return user;
    }

    private static Booking booking(User learner, User mentor, Payment payment) {
        SkillSession session = new SkillSession();
        session.setId(500L);
        session.setMentor(mentor);
        session.setTitle("Backend Deep Dive");
        session.setDescription("Spring Boot internals");
        session.setStartTime(OffsetDateTime.now().plusDays(2));
        session.setEndTime(OffsetDateTime.now().plusDays(2).plusHours(1));
        session.setPriceAmount(new BigDecimal("1500"));
        session.setMeetingLink("https://meet.example.com/abc");

        Booking booking = new Booking();
        booking.setId(77L);
        booking.setLearner(learner);
        booking.setSession(session);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        booking.setPaymentStatus(PaymentStatus.COMPLETED);
        booking.setCompletionReviewStatus(CompletionReviewStatus.AWAITING_CONFIRMATION);
        booking.setLearnerDisputeReason("Learner says the session was short");
        booking.setMentorDisputeReason("Mentor says otherwise");
        booking.setCreatedAt(OffsetDateTime.now().minusDays(1));
        booking.setPayment(payment);
        return booking;
    }

    private static Payment paymentWithGatewayInternals() {
        Payment payment = new Payment();
        payment.setId(900L);
        payment.setOrderId("order-internal-ref");
        payment.setGatewayOrderId("order_SECRETGATEWAYID");
        payment.setPaymentId("pay_SECRETPAYMENTID");
        payment.setSignature("SECRETSIGNATURE");
        payment.setAmount(new BigDecimal("1500"));
        payment.setGatewayResponse(Map.of("id", "order_SECRETGATEWAYID", "raw", "SECRETRAWBODY"));
        return payment;
    }

    private static void authenticate(User user) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    private static Page<Booking> pageOf(Booking booking) {
        return new PageImpl<>(List.of(booking), PageRequest.of(0, 20), 1);
    }

    // ── tests ────────────────────────────────────────────────────────────────

    @Test
    void learnerListKeepsTheUiFieldsAndDropsEverySensitiveOne() throws Exception {
        User learner = user(11L, UserRole.LEARNER, "Learner One", "learner@example.com");
        User mentor = user(20L, UserRole.MENTOR, "Mentor One", "mentor@example.com");
        when(bookingRepository.findByLearnerIdOrderByCreatedAtDesc(eq(11L), any(Pageable.class)))
                .thenReturn(pageOf(booking(learner, mentor, paymentWithGatewayInternals())));
        authenticate(learner);

        mockMvc.perform(get("/api/v1/bookings"))
                .andExpect(status().isOk())
                // Fields the SPA reads, with the familiar names.
                .andExpect(jsonPath("$.data.content[0].id").value(77))
                .andExpect(jsonPath("$.data.content[0].bookingStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.content[0].paymentStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.data.content[0].completionReviewStatus")
                        .value("AWAITING_CONFIRMATION"))
                .andExpect(jsonPath("$.data.content[0].learnerDisputeReason").isString())
                .andExpect(jsonPath("$.data.content[0].createdAt").exists())
                .andExpect(jsonPath("$.data.content[0].session.title").value("Backend Deep Dive"))
                .andExpect(jsonPath("$.data.content[0].session.startTime").exists())
                .andExpect(jsonPath("$.data.content[0].session.endTime").exists())
                .andExpect(jsonPath("$.data.content[0].session.meetingLink").isString())
                .andExpect(jsonPath("$.data.content[0].session.priceAmount").value(1500))
                .andExpect(jsonPath("$.data.content[0].session.mentor.fullName").value("Mentor One"))
                .andExpect(jsonPath("$.data.content[0].learner.fullName").value("Learner One"))
                // Contact details are not needed by a learner viewing their own rows.
                .andExpect(jsonPath("$.data.content[0].learner.email").doesNotExist())
                .andExpect(jsonPath("$.data.content[0].session.mentor.email").doesNotExist())
                // Nothing sensitive anywhere in the body.
                .andExpect(content().string(not(containsString("passwordHash"))))
                .andExpect(content().string(not(containsString("phoneNumber"))))
                .andExpect(content().string(not(containsString("walletAddress"))))
                .andExpect(content().string(not(containsString("gatewayOrderId"))))
                .andExpect(content().string(not(containsString("gatewayResponse"))))
                .andExpect(content().string(not(containsString("SECRET"))))
                .andExpect(content().string(not(containsString("passwordResetToken"))));
    }

    @Test
    void mentorListIncludesTheLearnerEmailTheirStudentsPageShows() throws Exception {
        User learner = user(11L, UserRole.LEARNER, "Learner One", "learner@example.com");
        User mentor = user(20L, UserRole.MENTOR, "Mentor One", "mentor@example.com");
        when(bookingRepository.findBySessionMentorId(eq(20L), any(Pageable.class)))
                .thenReturn(pageOf(booking(learner, mentor, paymentWithGatewayInternals())));
        authenticate(mentor);

        mockMvc.perform(get("/api/v1/bookings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].learner.email").value("learner@example.com"))
                // …but the mentor's own contact details and payment internals stay out.
                .andExpect(jsonPath("$.data.content[0].session.mentor.email").doesNotExist())
                .andExpect(jsonPath("$.data.content[0].payment").doesNotExist())
                .andExpect(content().string(not(containsString("gatewayOrderId"))))
                .andExpect(content().string(not(containsString("SECRET"))));
    }

    @Test
    void adminListSeesAllBookingsWithLearnerContactButNoGatewayInternals() throws Exception {
        User learner = user(11L, UserRole.LEARNER, "Learner One", "learner@example.com");
        User mentor = user(20L, UserRole.MENTOR, "Mentor One", "mentor@example.com");
        User admin = user(1L, UserRole.ADMIN, "Admin", "admin@example.com");
        when(bookingRepository.findAll(any(Pageable.class)))
                .thenReturn(pageOf(booking(learner, mentor, paymentWithGatewayInternals())));
        authenticate(admin);

        mockMvc.perform(get("/api/v1/bookings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].learner.email").value("learner@example.com"))
                .andExpect(jsonPath("$.data.content[0].mentorDisputeReason").isString())
                .andExpect(jsonPath("$.data.content[0].payment").doesNotExist())
                .andExpect(content().string(not(containsString("SECRET"))));
    }

    @Test
    void otherUsersBookingsAreNotReachableThroughTheList() throws Exception {
        // Role decides the query: a learner's list can only ever contain their own.
        User learner = user(11L, UserRole.LEARNER, "Learner One", "learner@example.com");
        when(bookingRepository.findByLearnerIdOrderByCreatedAtDesc(anyLong(), any(Pageable.class)))
                .thenReturn(Page.empty());
        authenticate(learner);

        mockMvc.perform(get("/api/v1/bookings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").isEmpty());
    }
}
