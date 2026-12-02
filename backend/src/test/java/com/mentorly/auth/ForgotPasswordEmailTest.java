package com.mentorly.auth;

import com.mentorly.common.AuditLogService;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The reset token only reaches the user by email. This pins that an existing
 * account receives exactly one message containing a usable link, that only a
 * hash is stored, and that an unknown address sends nothing (no enumeration).
 */
@ExtendWith(MockitoExtension.class)
class ForgotPasswordEmailTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private AuthenticationManager authenticationManager;
    @Mock
    private JwtService jwtService;
    @Mock
    private RefreshTokenSessionRepository refreshTokenSessionRepository;
    @Mock
    private AccessTokenDenylistRepository accessTokenDenylistRepository;
    @Mock
    private MeterRegistry meterRegistry;
    @Mock
    private LoginAttemptRepository loginAttemptRepository;
    @Mock
    private AuthAttemptRecorder attemptRecorder;
    @Mock
    private AccountLoginThrottle accountLoginThrottle;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private EmailNotificationService emailNotificationService;

    @InjectMocks
    private AuthService authService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(authService, "frontendBaseUrl", "https://mentorly.app");
    }

    @Test
    void existingUserReceivesOneResetLinkWithToken() {
        User user = new User();
        user.setId(7L);
        user.setEmail("learner@example.com");
        when(userRepository.findByEmail("learner@example.com")).thenReturn(Optional.of(user));

        authService.forgotPassword(new AuthDtos.ForgotPasswordRequest("learner@example.com"), null);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService).sendRawEmail(eq("learner@example.com"), anyString(), body.capture());

        String link = "https://mentorly.app/reset-password?token=";
        assertThat(body.getValue()).contains(link);
        String token = body.getValue().substring(body.getValue().indexOf(link) + link.length()).trim();
        assertThat(token).isNotBlank();

        // Only the SHA-256 hash is persisted — never the plaintext token.
        assertThat(user.getPasswordResetToken()).isNotBlank();
        assertThat(user.getPasswordResetToken()).isNotEqualTo(token);
        assertThat(user.getPasswordResetToken()).hasSize(64);
        assertThat(user.getPasswordResetTokenExpiry()).isNotNull();
        verify(userRepository).save(user);
    }

    @Test
    void unknownEmailSendsNothing() {
        when(userRepository.findByEmail("nobody@example.com")).thenReturn(Optional.empty());

        authService.forgotPassword(new AuthDtos.ForgotPasswordRequest("nobody@example.com"), null);

        verify(emailNotificationService, never()).sendRawEmail(anyString(), anyString(), anyString());
        verify(userRepository, never()).save(any());
    }
}
