package com.mentorly.config;

import com.mentorly.auth.AccessTokenDenylistRepository;
import com.mentorly.auth.AuthCookieService;
import com.mentorly.auth.JwtService;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CSRF defence for the cookie fallback path.
 *
 * <p>CSRF protection is disabled globally, so the access_token cookie may only be
 * trusted when the request is provably same-origin. A MISSING Origin on a
 * state-changing request must not be treated as same-origin: browsers omit Origin
 * on some same-site requests, and a non-browser client can omit it deliberately.
 */
class JwtAuthenticationFilterCookieOriginTest {

    private static final String ALLOWED_ORIGIN = "https://mentorly.example.com";
    private static final String TOKEN = "token-cookie";

    private final JwtService jwtService = mock(JwtService.class);
    private final AccessTokenDenylistRepository accessTokenDenylistRepository =
            mock(AccessTokenDenylistRepository.class);
    private final UserDetailsService userDetailsService = mock(UserDetailsService.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    private JwtAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        filter = new JwtAuthenticationFilter(jwtService, accessTokenDenylistRepository, userDetailsService,
                userRepository, transactionManager);
        ReflectionTestUtils.setField(filter, "allowedOrigins",
                "http://localhost:5174, " + ALLOWED_ORIGIN);

        User user = new User();
        user.setId(11L);
        user.setEmail("learner@test.com");
        user.setFullName("Cookie Learner");
        user.setRole(UserRole.LEARNER);
        user.setEnabled(true);
        user.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));

        when(jwtService.isAccessToken(TOKEN)).thenReturn(true);
        when(jwtService.extractJwtId(TOKEN)).thenReturn("jti-1");
        when(jwtService.extractUsername(TOKEN)).thenReturn("learner@test.com");
        when(accessTokenDenylistRepository.existsByJtiAndExpiresAtAfter(anyString(), any()))
                .thenReturn(false);
        when(userDetailsService.loadUserByUsername("learner@test.com")).thenReturn(user);
        when(jwtService.isTokenValid(TOKEN, user)).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletRequest cookieRequest(String method) {
        // The cookie fallback exists for the WebSocket handshake only.
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/ws/bookings");
        request.setCookies(new Cookie(AuthCookieService.ACCESS_TOKEN_COOKIE, TOKEN));
        return request;
    }

    @Test
    void cookieIsIgnoredOnApiPaths() throws Exception {
        // CSRF is disabled, so an httpOnly access_token cookie must never
        // authenticate a REST call — otherwise every state-changing endpoint is a
        // cookie-replay surface. Only /ws/** may fall back to it.
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/bookings");
        request.setCookies(new Cookie(AuthCookieService.ACCESS_TOKEN_COOKIE, TOKEN));

        assertAuthenticated(request, false);
    }

    private boolean authenticated(MockHttpServletRequest request) throws Exception {
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        return SecurityContextHolder.getContext().getAuthentication() != null;
    }

    @Test
    void allowedOriginOnPostAuthenticates() throws Exception {
        MockHttpServletRequest request = cookieRequest("POST");
        request.addHeader("Origin", ALLOWED_ORIGIN);

        assertAuthenticated(request, true);
    }

    @Test
    void foreignOriginOnPostIsRejected() throws Exception {
        MockHttpServletRequest request = cookieRequest("POST");
        request.addHeader("Origin", "https://evil.example.com");

        assertAuthenticated(request, false);
    }

    @Test
    void missingOriginOnPostIsRejected() throws Exception {
        // The whole point: a cookie-authenticated write without proof of origin
        // must not be trusted just because the header is absent.
        assertAuthenticated(cookieRequest("POST"), false);
        assertAuthenticated(cookieRequest("PUT"), false);
        assertAuthenticated(cookieRequest("PATCH"), false);
        assertAuthenticated(cookieRequest("DELETE"), false);
    }

    @Test
    void missingOriginOnGetIsStillAllowed() throws Exception {
        // Navigation, the WebSocket upgrade and read clients keep working.
        assertAuthenticated(cookieRequest("GET"), true);
        SecurityContextHolder.clearContext();
        assertAuthenticated(cookieRequest("OPTIONS"), true);
    }

    @Test
    void nullOriginLiteralIsRejected() throws Exception {
        MockHttpServletRequest request = cookieRequest("POST");
        request.addHeader("Origin", "null");

        assertAuthenticated(request, false);
    }

    @Test
    void bearerRequestWithoutOriginIsUnaffected() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/bookings");
        request.addHeader("Authorization", "Bearer " + TOKEN);

        assertAuthenticated(request, true);
    }

    @Test
    void missingOriginOnPostFallsBackToAnAllowedReferer() throws Exception {
        MockHttpServletRequest request = cookieRequest("POST");
        request.addHeader("Referer", ALLOWED_ORIGIN + "/dashboard?tab=bookings");

        assertAuthenticated(request, true);
    }

    @Test
    void missingOriginOnPostWithForeignRefererIsRejected() throws Exception {
        MockHttpServletRequest request = cookieRequest("POST");
        request.addHeader("Referer", "https://evil.example.com/attack.html");

        assertAuthenticated(request, false);
    }

    private void assertAuthenticated(MockHttpServletRequest request, boolean expected) throws Exception {
        SecurityContextHolder.clearContext();
        assertEqualsBoolean(expected, authenticated(request));
    }

    private static void assertEqualsBoolean(boolean expected, boolean actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual,
                expected ? "request should be authenticated" : "request should stay unauthenticated");
    }
}
