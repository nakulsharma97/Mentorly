package com.mentorly.config;

import com.mentorly.auth.AccessTokenDenylistRepository;
import com.mentorly.auth.JwtService;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The last_active_at write is throttled, but nothing that decides whether a
 * request is allowed is cached: a disabled account and a denylisted token must
 * still be rejected on the very next request.
 */
class JwtAuthenticationFilterActivityThrottleTest {

    private static final String TOKEN = "token-abc";
    private static final String EMAIL = "learner@test.com";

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
        ReflectionTestUtils.setField(filter, "lastActiveRefreshMinutes", 5L);
        ReflectionTestUtils.setField(filter, "allowedOrigins", "http://localhost:5174");

        when(jwtService.isAccessToken(TOKEN)).thenReturn(true);
        when(jwtService.extractJwtId(TOKEN)).thenReturn("jti-1");
        when(jwtService.extractUsername(TOKEN)).thenReturn(EMAIL);
        when(accessTokenDenylistRepository.existsByJtiAndExpiresAtAfter(anyString(), any()))
                .thenReturn(false);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static User user(boolean enabled, OffsetDateTime lastActiveAt) {
        User user = new User();
        user.setId(21L);
        user.setEmail(EMAIL);
        user.setFullName("Activity Learner");
        user.setRole(UserRole.LEARNER);
        user.setEnabled(enabled);
        user.setLastActiveAt(lastActiveAt);
        user.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        return user;
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        return request;
    }

    private MockHttpServletResponse runFilter(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void freshActivityIsNotRewrittenOnEveryRequest() throws Exception {
        User active = user(true, OffsetDateTime.now().minusSeconds(30));
        when(userDetailsService.loadUserByUsername(EMAIL)).thenReturn(active);
        when(jwtService.isTokenValid(TOKEN, active)).thenReturn(true);

        for (int i = 0; i < 5; i++) {
            SecurityContextHolder.clearContext();
            runFilter(request());
            assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        }

        verify(userRepository, never()).updateLastActiveAt(anyString(), any());
    }

    @Test
    void staleActivityIsRefreshed() throws Exception {
        User idle = user(true, OffsetDateTime.now().minusMinutes(10));
        when(userDetailsService.loadUserByUsername(EMAIL)).thenReturn(idle);
        when(jwtService.isTokenValid(TOKEN, idle)).thenReturn(true);

        runFilter(request());

        verify(userRepository, times(1)).updateLastActiveAt(eq(EMAIL), any());
    }

    @Test
    void disabledAccountIsRejectedImmediatelyEvenWhenActivityIsStale() throws Exception {
        User disabled = user(false, OffsetDateTime.now().minusMinutes(10));
        when(userDetailsService.loadUserByUsername(EMAIL)).thenReturn(disabled);
        when(jwtService.isTokenValid(TOKEN, disabled)).thenReturn(true);

        MockHttpServletResponse response = runFilter(request());

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("ACCOUNT_DISABLED"));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        // No activity side effect for a request that was refused.
        verify(userRepository, never()).updateLastActiveAt(anyString(), any());
    }

    @Test
    void denylistedTokenIsRejectedImmediately() throws Exception {
        User user = user(true, OffsetDateTime.now().minusMinutes(10));
        when(userDetailsService.loadUserByUsername(EMAIL)).thenReturn(user);
        when(jwtService.isTokenValid(TOKEN, user)).thenReturn(true);
        when(accessTokenDenylistRepository.existsByJtiAndExpiresAtAfter(anyString(), any()))
                .thenReturn(true);

        runFilter(request());

        assertNull(SecurityContextHolder.getContext().getAuthentication(),
                "a logged-out (denylisted) token must not authenticate");
        verify(userRepository, never()).updateLastActiveAt(anyString(), any());
    }
}
