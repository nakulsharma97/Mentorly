package com.mentorly.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Validates critical environment variables at application startup.
 * Fails fast with a clear message if required configuration is missing,
 * preventing silent misconfiguration in production.
 */
@Component
public class EnvironmentConfigValidator implements InitializingBean {

    private static final Logger LOG = LoggerFactory.getLogger(EnvironmentConfigValidator.class);

    /** The password application-dev.yml / application-local.yml fall back to. */
    private static final String DEV_DEFAULT_DB_PASSWORD = "12345";

    private final Environment env;

    public EnvironmentConfigValidator(Environment env) {
        this.env = env;
    }

    @Override
    public void afterPropertiesSet() {
        String[] activeProfiles = env.getActiveProfiles();
        boolean isProduction = false;
        for (String profile : activeProfiles) {
            if ("prod".equalsIgnoreCase(profile) || "production".equalsIgnoreCase(profile)) {
                isProduction = true;
                break;
            }
        }

        List<String> errors = new ArrayList<>();

        // ── Critical: no defaults → app will fail without these ──
        checkRequired(env, "JWT_SECRET", "app.jwt.secret", errors);
        checkRequired(env, "SPRING_DATASOURCE_PASSWORD", "spring.datasource.password", errors);

        // ── The developer convenience password must never reach a real deployment ──
        // application-dev.yml / application-local.yml default the datasource password
        // to '12345'. Prod/staging have no fallback, but a deployment that activates
        // any other profile (e.g. `--spring.profiles.active=dev` on a server) would
        // start happily with that password. Refuse to boot in that case.
        String dbPassword = env.getProperty("spring.datasource.password");
        if (DEV_DEFAULT_DB_PASSWORD.equals(dbPassword) && !isLocalProfile(activeProfiles)) {
            errors.add(String.format(
                    "SPRING_DATASOURCE_PASSWORD (spring.datasource.password) — the local "
                            + "development default is active with profile(s) '%s'. Set a real "
                            + "password (the default is only allowed for dev/local profiles).",
                    activeProfiles.length == 0 ? "default" : String.join(",", activeProfiles)));
        }

        // ── Critical in production profile only ──
        if (isProduction) {
            checkRequired(env, "CORS_ALLOWED_ORIGINS", "app.cors.allowed-origins", errors);
            checkRequired(env, "OAUTH2_REDIRECT_URL", "app.oauth2.redirect-url", errors);
        }

        // ── Important: has defaults but should be explicitly set in production ──
        if (isProduction) {
            warnIfDefault(env, "SPRING_DATASOURCE_URL", "spring.datasource.url",
                    "jdbc:mysql://localhost:3306/mentorly?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
            warnIfDefault(env, "SPRING_DATASOURCE_USERNAME", "spring.datasource.username", "root");
            warnIfDefault(env, "APP_EMAIL_ENABLED", "app.email.enabled", "false");
            warnIfDefault(env, "SENTRY_DSN", "sentry.dsn", "");
        }

        if (!errors.isEmpty()) {
            String message = String.format(
                    "❌ Application startup blocked: %d required environment variable(s) are missing.%n%n"
                    + "Please set the following variables before starting the application:%n",
                    errors.size());
            for (String error : errors) {
                message += "   • " + error + "\n";
            }
            message += "\nSee backend/.env.example for a complete list of configuration options.";
            LOG.error(message);
            throw new IllegalStateException(message);
        }

        LOG.info("✅ Environment configuration validated successfully (profile: {})",
                activeProfiles.length > 0 ? String.join(", ", activeProfiles) : "default");
    }

    private static void checkRequired(Environment env, String envVar, String propertyKey, List<String> errors) {
        String value = env.getProperty(propertyKey);
        if (value == null || value.isBlank()) {
            errors.add(String.format("%s (${%s})", envVar, propertyKey));
        } else if (isPlaceholder(value)) {
            errors.add(String.format(
                    "%s (${%s}) — resolved to unresolved placeholder: '%s'",
                    envVar, propertyKey, value));
        }
    }

    private static void warnIfDefault(Environment env, String envVar, String propertyKey, String defaultValue) {
        String value = env.getProperty(propertyKey);
        if (value != null && value.equals(defaultValue)) {
            LOG.warn("⚠️  {} is using its default value '{}'. Set {} explicitly in production for security.",
                    envVar, defaultValue, envVar);
        }
    }

    /** dev/local are the only profiles allowed to use the 12345 fallback. */
    private static boolean isLocalProfile(String[] activeProfiles) {
        for (String profile : activeProfiles) {
            if ("dev".equalsIgnoreCase(profile) || "local".equalsIgnoreCase(profile)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPlaceholder(String value) {
        return value != null && value.startsWith("${") && value.endsWith("}");
    }
}
