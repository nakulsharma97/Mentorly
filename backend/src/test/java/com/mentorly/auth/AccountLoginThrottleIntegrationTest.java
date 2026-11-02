package com.mentorly.auth;

import com.mentorly.common.ApiClientException;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;

import java.time.OffsetDateTime;

import static com.mentorly.auth.AuthDtos.LoginRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Per-ACCOUNT brute-force protection (V82), backed by a real database.
 *
 * <p>Each failure here comes from a DIFFERENT IP, so the per-IP counter can
 * never be what blocks the request: only the account-level throttle can.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:account-login-throttle-it;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=sa",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "app.jwt.secret=VGhpc0lzQVRlc3RTZWNyZXRLZXlGb3JKV1RBbmRUZXN0aW5nMTIzNDU2Nzg5MA==",
        "app.jwt.expiration-ms=3600000",
        "app.jwt.refresh-expiration-ms=604800000",
        "app.oauth2.redirect-url=http://localhost:5174/auth/callback",
        "app.polygon.rpc-url=http://localhost:8545",
        "app.security.trusted-proxy=false"
})
class AccountLoginThrottleIntegrationTest {

    private static final String WRONG_PASSWORD = "definitely-wrong-password";
    private static final String CORRECT_PASSWORD = "Str0ngPass!23";

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @Autowired
    private AuthService authService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AccountLoginAttemptRepository accountLoginAttemptRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Test
    void tenFailuresFromDifferentIpsLockTheAccount() {
        String email = createUser("throttle-locked@example.com", "throttlelocked");
        String key = "u:" + idOf(email);

        for (int i = 0; i < AccountLoginThrottle.MAX_FAILURES; i++) {
            // A different source IP every time: the per-IP window never fills.
            loginError(email, WRONG_PASSWORD, "10.3.0." + (i + 1));
        }

        AccountLoginAttempt row = accountLoginAttemptRepository.findByIdentifier(key).orElseThrow();
        assertThat(row.getLockCount()).isEqualTo(1);
        assertThat(row.getLockedUntil()).isAfter(OffsetDateTime.now());
        // The counter restarts so the first mistake after the lock expires does
        // not immediately re-lock the account.
        assertThat(row.getAttemptCount()).isZero();

        // Even the CORRECT password is refused while the lock is armed…
        ApiClientException ex = loginError(email, CORRECT_PASSWORD, "10.3.1.1");
        assertThat(ex.getCode()).isEqualTo("INVALID_CREDENTIALS");
        // …and the refusal is indistinguishable from any other failed login.
        assertThat(ex.getMessage()).isEqualTo("Email or password is incorrect.");
    }

    @Test
    void aSuccessfulLoginResetsTheAccountCounter() {
        String email = createUser("throttle-reset@example.com", "throttlereset");
        String key = "u:" + idOf(email);

        // One below the threshold.
        for (int i = 0; i < AccountLoginThrottle.MAX_FAILURES - 1; i++) {
            loginError(email, WRONG_PASSWORD, "10.4.0." + (i + 1));
        }
        assertThat(accountLoginAttemptRepository.findByIdentifier(key).orElseThrow().getAttemptCount())
                .isEqualTo(AccountLoginThrottle.MAX_FAILURES - 1);

        // Ownership proven → the account bucket is cleared.
        authService.login(new LoginRequest(email, CORRECT_PASSWORD), "10.4.1.1");
        assertThat(accountLoginAttemptRepository.findByIdentifier(key)).isEmpty();

        // The next failure starts from 1, not from 10.
        loginError(email, WRONG_PASSWORD, "10.4.1.2");
        assertThat(accountLoginAttemptRepository.findByIdentifier(key).orElseThrow().getAttemptCount())
                .isEqualTo(1);
    }

    @Test
    void anExpiredLockLetsTheCorrectPasswordThrough() {
        String email = createUser("throttle-expiry@example.com", "throttleexpiry");
        String key = "u:" + idOf(email);

        for (int i = 0; i < AccountLoginThrottle.MAX_FAILURES; i++) {
            loginError(email, WRONG_PASSWORD, "10.5.0." + (i + 1));
        }
        assertThat(loginError(email, CORRECT_PASSWORD, "10.5.1.1").getCode())
                .isEqualTo("INVALID_CREDENTIALS");

        // Fast-forward past the lock.
        AccountLoginAttempt row = accountLoginAttemptRepository.findByIdentifier(key).orElseThrow();
        row.setLockedUntil(OffsetDateTime.now().minusMinutes(1));
        accountLoginAttemptRepository.saveAndFlush(row);

        var response = authService.login(new LoginRequest(email, CORRECT_PASSWORD), "10.5.1.2");
        assertThat(response.token()).isNotBlank();
    }

    @Test
    void unknownIdentifiersAreThrottledExactlyLikeRealAccounts() {
        String email = "ghost-throttle@example.com";
        String key = "i:" + email;

        for (int i = 0; i < AccountLoginThrottle.MAX_FAILURES; i++) {
            loginError(email, WRONG_PASSWORD, "10.6.0." + (i + 1));
        }

        // The identifier that does not exist is tracked and locked the same way,
        // so the throttle cannot be used to discover registered addresses.
        AccountLoginAttempt row = accountLoginAttemptRepository.findByIdentifier(key).orElseThrow();
        assertThat(row.getLockCount()).isEqualTo(1);
        assertThat(row.getLockedUntil()).isAfter(OffsetDateTime.now());

        ApiClientException ex = loginError(email, WRONG_PASSWORD, "10.6.1.1");
        assertThat(ex.getCode()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(ex.getMessage()).isEqualTo("Email or password is incorrect.");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private String createUser(String email, String username) {
        User user = new User();
        user.setEmail(email);
        user.setUsername(username);
        user.setFullName("Account Throttle Test User");
        user.setPasswordHash(passwordEncoder.encode(CORRECT_PASSWORD));
        user.setRole(UserRole.LEARNER);
        user.setEmailVerified(true);
        return userRepository.saveAndFlush(user).getEmail();
    }

    private Long idOf(String email) {
        return userRepository.findByEmail(email).orElseThrow().getId();
    }

    private ApiClientException loginError(String email, String password, String ip) {
        ApiClientException failure = catchThrowableOfType(
                () -> authService.login(new LoginRequest(email, password), ip),
                ApiClientException.class);
        assertThat(failure).isNotNull();
        return failure;
    }
}
