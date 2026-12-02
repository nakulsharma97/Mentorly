package com.mentorly.session;

import com.mentorly.booking.BookingLifecycleService;
import com.mentorly.booking.BookingRepository;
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

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A title longer than the column/ledger limits used to reach the database and
 * break booking and payout writes. Creation now rejects it up front.
 */
@WebMvcTest(SessionController.class)
@AutoConfigureMockMvc(addFilters = false)
class SessionValidationTest {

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

    @BeforeEach
    void setUp() {
        User mentor = new User();
        mentor.setId(5L);
        mentor.setRole(UserRole.MENTOR);
        mentor.setFullName("Mentor One");
        mentor.setUsername("mentor");
        mentor.setUsernameLower("mentor");
        mentor.setEnabled(true);
        mentor.setProfileCompleted(true);
        mentor.setVerificationStatus(MentorVerificationStatus.APPROVED);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(mentor, null,
                mentor.getAuthorities()));
        SecurityContextHolder.setContext(context);

        when(sessionRepository.save(any(SkillSession.class))).thenAnswer(invocation -> {
            SkillSession session = invocation.getArgument(0);
            session.setId(42L);
            return session;
        });
        when(savedMentorRepository.findByMentorId(any())).thenReturn(java.util.List.of());
        when(skillWatchlistRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(org.springframework.data.domain.Page.empty());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private String body(String title, String meetingLink) {
        return body(title, meetingLink, "");
    }

    /** A valid create body plus extra fields (windows, etc.). */
    private String bodyWith(String extraFields) {
        return body("Valid title", null, ", " + extraFields);
    }

    private String body(String title, String meetingLink, String extraFields) {
        String link = meetingLink == null ? "null" : "\"" + meetingLink + "\"";
        return """
                {
                  "title": "%s",
                  "description": "Hands-on session",
                  "sessionType": "PUBLIC",
                  "startTime": "2027-01-01T10:00:00Z",
                  "endTime": "2027-01-01T11:00:00Z",
                  "priceAmount": 100.00,
                  "meetingLink": %s%s
                }
                """.formatted(title, link, extraFields);
    }

    @Test
    void acceptsATitleOf150Characters() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("t".repeat(150), null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(42));
    }

    @Test
    void rejectsATitleOf151Characters() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("t".repeat(151), null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("150")));
    }

    @Test
    void rejectsANegativeCancellationWindow() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyWith("\"cancellationWindowHours\": -5")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("Cancellation window")));
    }

    @Test
    void rejectsAWindowLongerThanThirtyDays() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyWith("\"rescheduleWindowHours\": 100000")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("Reschedule window")));
    }

    @Test
    void acceptsZeroWindows() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyWith("\"cancellationWindowHours\": 0, \"rescheduleWindowHours\": 0")))
                .andExpect(status().isOk());
    }

    @Test
    void rejectsAPriceWithMoreThanTwoDecimals() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Valid title", null).replace("100.00", "100.001")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("2 decimal")));
    }

    @Test
    void rejectsAMeetingLinkLongerThanTheColumn() throws Exception {
        mockMvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Valid title", "https://meet.example.com/" + "a".repeat(480))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value(containsString("500")));
    }
}
