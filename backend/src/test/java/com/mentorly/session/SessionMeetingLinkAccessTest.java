package com.mentorly.session;

import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingLifecycleService;
import com.mentorly.booking.BookingRepository;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.config.EndpointRateLimitFilter;
import com.mentorly.config.JwtAuthenticationFilter;
import com.mentorly.config.MaintenanceModeFilter;
import com.mentorly.config.RequestTraceFilter;
import com.mentorly.notification.NotificationService;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import com.mentorly.watchlist.SavedMentorRepository;
import com.mentorly.watchlist.SkillWatchlistRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A session's meeting link must only reach the mentor, an admin, or the learner
 * holding a paid booking. Every read endpoint is covered, because they all used
 * to serialize the raw entity.
 */
@WebMvcTest(SessionController.class)
@AutoConfigureMockMvc(addFilters = false)
class SessionMeetingLinkAccessTest {

    private static final String LINK = "https://meet.google.com/paid-session";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SessionRepository sessionRepository;
    @MockitoBean
    private UserRepository userRepository;
    @MockitoBean
    private BookingRepository bookingRepository;
    @MockitoBean
    private BookingLifecycleService bookingLifecycleService;
    @MockitoBean
    private SavedMentorRepository savedMentorRepository;
    @MockitoBean
    private SkillWatchlistRepository skillWatchlistRepository;
    @MockitoBean
    private NotificationService notificationService;
    @MockitoBean
    private ProfileCompletionGuard profileCompletionGuard;

    @MockitoBean
    private JwtAuthenticationFilter jwtAuthenticationFilter;
    @MockitoBean
    private EndpointRateLimitFilter endpointRateLimitFilter;
    @MockitoBean
    private RequestTraceFilter requestTraceFilter;
    @MockitoBean
    private MaintenanceModeFilter maintenanceModeFilter;
    @MockitoBean
    private UserDetailsService userDetailsService;
    @MockitoBean
    private com.mentorly.auth.OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;
    @MockitoBean
    private com.mentorly.auth.OAuth2LoginFailureHandler oAuth2LoginFailureHandler;
    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    private User mentor;
    private User unrelatedLearner;
    private User paidLearner;
    private SkillSession session;

    @BeforeEach
    void setUp() {
        mentor = user(5L, UserRole.MENTOR, "Mentor One");
        unrelatedLearner = user(8L, UserRole.LEARNER, "Unrelated Learner");
        paidLearner = user(9L, UserRole.LEARNER, "Paid Learner");

        session = new SkillSession();
        session.setId(42L);
        session.setMentor(mentor);
        session.setTitle("Paid 1:1");
        session.setDescription("Deep dive");
        session.setPriceAmount(new BigDecimal("499.00"));
        session.setStartTime(OffsetDateTime.now().plusDays(2));
        session.setEndTime(OffsetDateTime.now().plusDays(2).plusHours(1));
        session.setMeetingLink(LINK);
        session.setLiveSessionStatus(LiveSessionStatus.SCHEDULED);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private User user(Long id, UserRole role, String name) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setFullName(name);
        user.setEnabled(true);
        user.setUsername("user" + id);
        user.setUsernameLower("user" + id);
        return user;
    }

    private void authenticate(User user) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(user, null,
                user.getAuthorities()));
        SecurityContextHolder.setContext(context);
    }

    private Booking paidBooking(User learner) {
        Booking booking = new Booking();
        booking.setId(1L);
        booking.setSession(session);
        booking.setLearner(learner);
        booking.setApprovedByAdmin(true);
        booking.setPaymentStatus(PaymentStatus.ESCROWED);
        return booking;
    }

    @Test
    void publicListHidesTheLinkFromAnUnrelatedLearner() throws Exception {
        authenticate(unrelatedLearner);
        when(sessionRepository.findAvailablePublicSessions(any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(session)));
        when(bookingRepository.findByLearnerIdAndSessionIdInAndApprovedByAdminTrue(eq(8L), any()))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/v1/sessions/public"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].meetingLink").value(nullValue()))
                .andExpect(jsonPath("$.data.content[0].hasMeetingLink").value(true))
                .andExpect(jsonPath("$.data.content[0].mentor.email").doesNotExist());
    }

    @Test
    void publicListShowsTheLinkToThePaidLearner() throws Exception {
        authenticate(paidLearner);
        when(sessionRepository.findAvailablePublicSessions(any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(session)));
        when(bookingRepository.findByLearnerIdAndSessionIdInAndApprovedByAdminTrue(eq(9L), any()))
                .thenReturn(List.of(paidBooking(paidLearner)));

        mockMvc.perform(get("/api/v1/sessions/public"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].meetingLink").value(LINK));
    }

    @Test
    void detailHidesTheLinkFromAnUnrelatedLearner() throws Exception {
        authenticate(unrelatedLearner);
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session));
        when(bookingRepository.findByLearnerIdAndSessionIdInAndApprovedByAdminTrue(eq(8L), any()))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/v1/sessions/42"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingLink").value(nullValue()))
                .andExpect(jsonPath("$.data.hasMeetingLink").value(true));
    }

    @Test
    void detailShowsTheLinkToTheMentor() throws Exception {
        authenticate(mentor);
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session));

        mockMvc.perform(get("/api/v1/sessions/42"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingLink").value(LINK));
    }

    @Test
    void mentorCatalogueHidesTheLinkFromAnUnrelatedLearner() throws Exception {
        authenticate(unrelatedLearner);
        when(userRepository.findById(5L)).thenReturn(Optional.of(mentor));
        when(sessionRepository.findAvailablePublicSessionsByMentorId(eq(5L), any(), any(),
                any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(List.of(session));
        when(bookingRepository.findByLearnerIdAndSessionIdInAndApprovedByAdminTrue(eq(8L), any()))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/v1/sessions/mentor/5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].meetingLink").value(nullValue()))
                .andExpect(jsonPath("$.data[0].mentor.fullName").value("Mentor One"));
    }

    @Test
    void learnerBookingListHidesTheLinkOfAnUnpaidBooking() throws Exception {
        authenticate(unrelatedLearner);
        when(sessionRepository.findByLearnerIdOrderByBookingCreatedAtDesc(eq(8L), any()))
                .thenReturn(new PageImpl<>(List.of(session)));
        Booking unpaid = paidBooking(unrelatedLearner);
        unpaid.setPaymentStatus(PaymentStatus.INITIATED);
        when(bookingRepository.findByLearnerIdAndSessionIdInAndApprovedByAdminTrue(eq(8L), any()))
                .thenReturn(List.of(unpaid));

        mockMvc.perform(get("/api/v1/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].meetingLink").value(nullValue()));
    }
}
