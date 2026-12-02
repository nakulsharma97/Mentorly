package com.mentorly.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * application-dev.yml / application-local.yml fall back to the password '12345'
 * for convenience. That fallback is correct locally and unacceptable on a server,
 * so the validator must refuse to start any profile other than dev/local with it.
 */
class EnvironmentConfigValidatorTest {

    private static MockEnvironment environment(String password, String... profiles) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        env.setProperty("app.jwt.secret", "a-real-secret");
        env.setProperty("spring.datasource.password", password);
        return env;
    }

    @Test
    void devDefaultPasswordIsAllowedForDevProfile() {
        assertDoesNotThrow(() -> new EnvironmentConfigValidator(environment("12345", "dev"))
                .afterPropertiesSet());
    }

    @Test
    void devDefaultPasswordIsAllowedForLocalProfile() {
        assertDoesNotThrow(() -> new EnvironmentConfigValidator(environment("12345", "local"))
                .afterPropertiesSet());
    }

    @Test
    void devDefaultPasswordBlocksStagingProfile() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new EnvironmentConfigValidator(environment("12345", "staging"))
                        .afterPropertiesSet());

        assertTrue(error.getMessage().contains("local development default"),
                "the failure must explain which default was rejected");
    }

    @Test
    void devDefaultPasswordBlocksAnUnprofiledDeployment() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new EnvironmentConfigValidator(environment("12345"))
                        .afterPropertiesSet());

        assertTrue(error.getMessage().contains("local development default"));
    }

    @Test
    void aRealPasswordIsAllowedWithoutAProfile() {
        assertDoesNotThrow(() -> new EnvironmentConfigValidator(
                environment("s3cret-from-the-deployment"))
                .afterPropertiesSet());
    }
}
