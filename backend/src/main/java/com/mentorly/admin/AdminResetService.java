package com.mentorly.admin;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;

/**
 * Service that resets the application to a fresh state by deleting all
 * user-generated data while preserving the database schema and system
 * configuration (admin_settings, admin_notif_preferences, skills).
 */
@Service
public class AdminResetService {

    @Value("${app.files.upload-dir:uploads}")
    private String uploadDir;

    @Value("${app.admin.allow-reset:false}")
    private boolean allowReset;

    private final Environment environment;

    public AdminResetService(Environment environment) {
        this.environment = environment;
    }

    private static final Logger LOG = LoggerFactory.getLogger(AdminResetService.class);

    /**
     * Tables to clear, ordered for readability. Execution order does not matter
     * because FOREIGN_KEY_CHECKS is disabled during the entire operation — every
     * table is deleted before re-enabling constraints.
     */
    private static final String[] ALL_TABLES_IN_DELETION_ORDER = {
            // Step 1: Auth & token tables (no FK to users)
            "access_token_denylist",
            "login_attempts",
            "refresh_token_sessions",

            // Step 2: Learning roadmaps (FK to bookings)
            "learning_roadmaps",

            // Step 4: Skill verification submissions (FK to tasks, users)
            "skill_verification_submissions",
            "skill_verification_tasks",

            // Step 5: Session waitlist (FK to sessions, users)
            "session_waitlist",

            // Step 6: Booking idempotency keys (FK to bookings, users)
            "booking_idempotency_keys",

            // Step 7: Payment idempotency keys (FK to payments, users)
            "payment_idempotency_keys",

            // Step 8: Payments (FK to sessions, users)
            "payments",

            // Step 9: Bookings (FK to sessions, users)
            "bookings",

            // Step 10: Reviews (FK to bookings, users)
            "learner_reviews",
            "mentor_reviews",

            // Step 11: Chat messages (FK to bookings, users)
            "chat_messages",

            // Step 12: User certifications (FK to users, bookings)
            "user_certifications",

            // Step 13: Direct messages & conversations, message requests (FK to users)
            "direct_messages",
            "direct_conversations",
            "message_requests",

            // Step 14: Mentor certifications (FK to users)
            "mentor_certifications",

            // Step 15: Session packages (FK to users)
            "session_packages",

            // Step 16: Session requests (FK to users)
            "session_requests",

            // Step 17: Sessions (FK to users)
            "sessions",

            // Step 18: Mentor verification requests (FK to users)
            "mentor_verification_requests",

            // Step 19: Mentor wallets (FK to users)
            "mentor_wallets",

            // Step 20: Wallet ledger entries (FK to users)
            "wallet_ledger_entries",

            // Step 21: Notification preferences (FK to users)
            "notification_preferences",

            // Step 22: App notifications (FK to users)
            "app_notifications",
            "account_login_attempts",
            "email_verifications",
            "flagged_content_events",
            "flagged_content",
            "google_calendar_tokens",
            "learner_tasks",
            "learner_todos",
            "mentor_connect_accounts",
            "notification_broadcasts",
            "razorpay_linked_accounts",
            "session_notes",
            "site_reviews",
            "skill_requests",
            "stored_files",
            "wallet_top_ups",
            "wallet_withdrawal_idempotency_keys",
            "webhook_events",

            // Step 23: User projects (FK to users)
            "user_projects",

            // Step 24: User availability slots (FK to users)
            "user_availability_slots",

            // Step 25: Saved mentors (FK to users)
            "saved_mentors",

            // Step 26: Skill watchlist (FK to users)
            "skill_watchlist",

            // Step 27: User reports (FK to users)
            "user_reports",

            // Step 28: User blocks (FK to users)
            "user_blocks",

            // Step 29: Audit logs (FK to users)
            "audit_logs",

            // Step 30: Preserve the calling admin; other users are reset.
            "users",

            // NOTE: The following tables are PRESERVED (system data):
            //   - skills (system-defined skill categories)
            //   - admin_settings (system configuration)
            //   - admin_notif_preferences (notification preferences)
    };

    private static final String[] UPLOAD_SUBDIRS = {"chat", "certificates"};

    @PersistenceContext
    private EntityManager entityManager;

    public void validateResetEnvironment() {
        boolean production = java.util.Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "prod".equalsIgnoreCase(profile)
                        || "production".equalsIgnoreCase(profile));
        if (production && !allowReset) {
            throw new IllegalStateException(
                    "Full reset is disabled in the prod profile. Set app.admin.allow-reset=true to enable it.");
        }
        // Fail before anything is deleted: a database without a way to suspend
        // foreign-key enforcement would abort the reset halfway through.
        foreignKeyToggle();
    }

    /**
     * Deletes all user-generated data from the database and clears uploaded files.
     * This operation is irreversible.
     *
     * @return a summary of the cleanup operation
     */
    @Transactional
    public CleanupResult resetAllData(Long callingAdminId) {
        int totalDeleted = 0;

        // The deletion list has reference cycles (users <-> bookings/work),
        // so constraints must be suspended for the duration. The statement is
        // vendor-specific — MySQL's SET FOREIGN_KEY_CHECKS is a syntax error on
        // H2, and H2's SET REFERENTIAL_INTEGRITY means nothing to MySQL.
        String[] toggle = foreignKeyToggle();
        entityManager.createNativeQuery(toggle[0]).executeUpdate();

        try {
            for (String table : ALL_TABLES_IN_DELETION_ORDER) {
                int deleted;
                if ("users".equals(table)) {
                    deleted = entityManager.createNativeQuery(
                                    "DELETE FROM users WHERE id <> :adminId")
                            .setParameter("adminId", callingAdminId)
                            .executeUpdate();
                } else {
                    deleted = entityManager.createNativeQuery("DELETE FROM " + table)
                            .executeUpdate();
                }
                totalDeleted += deleted;

                LOG.info("Cleared table {} ({} rows deleted)", table, deleted);
            }
        } finally {
            // Re-enable foreign key checks
            entityManager.createNativeQuery(toggle[1]).executeUpdate();
        }

        int cleanedFiles = clearUploadedFiles();

        LOG.warn("Database reset complete: {} rows deleted from {} tables, {} uploaded files removed",
                totalDeleted, ALL_TABLES_IN_DELETION_ORDER.length, cleanedFiles);

        return new CleanupResult(totalDeleted, ALL_TABLES_IN_DELETION_ORDER.length, cleanedFiles);
    }

    /**
     * Vendor-specific "suspend/resume foreign-key enforcement" statements.
     *
     * <p>Returns {@code [disable, enable]}. Throws when the database has no such
     * switch, so a reset can never start on a database where it would abort
     * halfway with a constraint violation.
     */
    private String[] foreignKeyToggle() {
        String product = databaseProduct();
        if (product.contains("mysql") || product.contains("mariadb")) {
            return new String[] { "SET FOREIGN_KEY_CHECKS = 0", "SET FOREIGN_KEY_CHECKS = 1" };
        }
        if (product.startsWith("h2")) {
            return new String[] { "SET REFERENTIAL_INTEGRITY FALSE", "SET REFERENTIAL_INTEGRITY TRUE" };
        }
        throw new IllegalStateException(
                "Full reset cannot suspend foreign-key checks on " + product
                        + "; it is supported on MySQL/MariaDB and H2 only.");
    }

    /** Lower-cased JDBC product name, e.g. {@code mysql}, {@code mariadb}, {@code h2}. */
    private String databaseProduct() {
        try {
            String product = entityManager.unwrap(java.sql.Connection.class)
                    .getMetaData().getDatabaseProductName();
            return product == null ? "" : product.toLowerCase(java.util.Locale.ROOT);
        } catch (java.sql.SQLException | RuntimeException ex) {
            throw new IllegalStateException("Could not determine the database product: " + ex.getMessage(), ex);
        }
    }

    /**
     * Deletes all uploaded files from the uploads directory.
     */
    private int clearUploadedFiles() {
        int cleaned = 0;
        for (String subdir : UPLOAD_SUBDIRS) {
            Path dir = Paths.get(uploadDir, subdir);
            if (Files.isDirectory(dir)) {
                try (var files = Files.list(dir)) {
                    for (Path file : files.toList()) {
                        try {
                            Files.deleteIfExists(file);
                            cleaned++;
                            LOG.info("Deleted uploaded file: {}", file);
                        } catch (IOException e) {
                            LOG.warn("Failed to delete uploaded file: {}", file, e);
                        }
                    }
                    // Remove the now-empty subdirectory
                    try {
                        Files.deleteIfExists(dir);
                    } catch (IOException e) {
                        LOG.warn("Failed to delete empty upload directory: {}", dir, e);
                    }
                } catch (IOException e) {
                    LOG.warn("Failed to list upload directory: {}", dir, e);
                }
            }
        }
        return cleaned;
    }

    /**
     * Result of the cleanup operation.
     */
    public record CleanupResult(int rowsDeleted, int tablesCleared, int uploadedFilesRemoved) {
        public String summary() {
            return String.format(
                    "Deleted %d rows from %d tables and removed %d uploaded files.",
                    rowsDeleted, tablesCleared, uploadedFilesRemoved);
        }
    }
}
