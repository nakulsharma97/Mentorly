package com.mentorly.session;

import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingLifecycleService;
import com.mentorly.booking.BookingRepository;
import com.mentorly.booking.BookingStatus;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.config.EndpointRateLimitFilter;
import com.mentorly.config.JwtAuthenticationFilter;
import com.mentorly.config.MaintenanceModeFilter;
import com.mentorly.config.RequestTraceFilter;
import com.mentorly.notification.NotificationService;
import com.mentorly.user.MentorVerificationStatus;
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
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A mentor must not be able to move the price or the times of a session a learner
 * has already booked, must still be able to edit its title/link (and the learner
 * must hear about it), and must still be able to edit a session that already
 * started as long as the times stay put.
 */
@WebMvcTest(SessionController.class)
@AutoConfigureMockMvc(addFilters = false)
class SessionBookedEditTest {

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
    private User learner;
    private SkillSession session;
    private OffsetDateTime start;

    @BeforeEach
    void setUp() {
        mentor = new User();
        mentor.setId(5L);
        mentor.setRole(UserRole.MENTOR);
        mentor.setFullName("Mentor One");
        mentor.setUsername("mentor");
        mentor.setEnabled(true);
        mentor.setProfileCompleted(true);
        mentor.setVerificationStatus(MentorVerificationStatus.APPROVED);

        learner = new User();
        learner.setId(9L);
        learner.setRole(UserRole.LEARNER);
        learner.setFullName("Learner One");

        start = OffsetDateTime.of(2027, 3, 1, 10, 0, 0, 0, ZoneOffset.UTC);
        session = new SkillSession();
        session.setId(42L);
        session.setMentor(mentor);
        session.setTitle("Original title");
        session.setDescription("Description");
        session.setSessionType(SessionType.PUBLIC);
        session.setStartTime(start);
        session.setEndTime(start.plusHours(1));
        session.setPriceAmount(new BigDecimal("100.00"));
        session.setMeetingLink("https://meet.example.com/original");
        session.setMaxParticipants(1);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(mentor, null,
                mentor.getAuthorities()));
        SecurityContextHolder.setContext(context);

        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session));
        when(sessionRepository.save(any(SkillSession.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(savedMentorRepository.findByMentorId(any())).thenReturn(List.of());
        when(skillWatchlistRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(org.springframework.data.domain.Page.empty());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void claimSession() {
        when(bookingRepository.countBySessionIdAndBookingStatusIn(eq(42L), any())).thenReturn(1L);
        Booking booking = new Booking();
        booking.setId(500L);
        booking.setLearner(learner);
        booking.setSession(session);
        booking.setBookingStatus(BookingStatus.ACCEPTED);
        when(bookingRepository.findBySessionIdAndBookingStatusIn(eq(42L), any()))
                .thenReturn(List.of(booking));
    }

    private String body(String title, OffsetDateTime startTime, OffsetDateTime endTime, String price) {
        return """
                {
                  "title": "%s",
                  "description": "Description",
                  "sessionType": "PUBLIC",
                  "startTime": "%s",
                  "endTime": "%s",
                  "priceAmount": %s,
                  "meetingLink": "https://meet.example.com/original"
                }
                """.formatted(title, startTime, endTime, price);
    }

    @Test
    void bookedSessionRejectsAPriceChange() throws Exception {
        claimSession();

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Original title", start, start.plusHours(1), "120.00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("price")));
    }

    @Test
    void bookedSessionRejectsATimeChangeAndPointsAtReschedule() throws Exception {
        claimSession();

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Original title", start.plusDays(1), start.plusDays(1).plusHours(1),
                                "100.00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("reschedule")));
    }

    @Test
    void bookedSessionAllowsATitleChangeAndNotifiesTheLearner() throws Exception {
        claimSession();

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Renamed title", start, start.plusHours(1), "100.00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Renamed title"));

        verify(notificationService).notifyUser(eq(learner.getId()), eq("SESSION_UPDATED"), any(),
                any(), eq(42L));
    }

    @Test
    void unbookedSessionStillAllowsAPriceChange() throws Exception {
        when(bookingRepository.countBySessionIdAndBookingStatusIn(eq(42L), any())).thenReturn(0L);

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Original title", start, start.plusHours(1), "120.00")))
                .andExpect(status().isOk());

        verify(notificationService, never()).notifyUser(any(), eq("SESSION_UPDATED"), any(), any(), any());
    }

    @Test
    void anAlreadyStartedSessionCanBeEditedWithoutMovingItsTimes() throws Exception {
        OffsetDateTime past = OffsetDateTime.now().minusHours(2);
        session.setStartTime(past);
        session.setEndTime(past.plusHours(1));
        when(bookingRepository.countBySessionIdAndBookingStatusIn(eq(42L), any())).thenReturn(1L);
        when(bookingRepository.findBySessionIdAndBookingStatusIn(eq(42L), any())).thenReturn(List.of());

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Fixed a typo", past, past.plusHours(1), "100.00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Fixed a typo"));
    }

    @Test
    void creatingASessionStillRequiresAFutureStart() throws Exception {
        OffsetDateTime past = OffsetDateTime.now().minusHours(2);

        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("New session", past, past.plusHours(1), "100.00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("future")));
    }

    private String bodyWithVersion(String title, OffsetDateTime startTime, OffsetDateTime endTime, String price,
            long version) {
        return """
                {
                  "title": "%s",
                  "description": "Description",
                  "sessionType": "PUBLIC",
                  "startTime": "%s",
                  "endTime": "%s",
                  "priceAmount": %s,
                  "meetingLink": "https://meet.example.com/original",
                  "version": %d
                }
                """.formatted(title, startTime, endTime, price, version);
    }

    @Test
    void staleEditIsRejectedWithAConflict() throws Exception {
        session.setVersion(3L);

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyWithVersion("Renamed", start, start.plusHours(1), "100.00", 2)))
                .andExpect(status().isConflict());
    }

    @Test
    void editWithTheCurrentVersionSucceeds() throws Exception {
        session.setVersion(3L);

        mockMvc.perform(patch("/api/v1/sessions/42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyWithVersion("Renamed", start, start.plusHours(1), "100.00", 3)))
                .andExpect(status().isOk());
    }
}
