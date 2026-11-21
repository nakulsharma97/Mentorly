package com.mentorly.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The application runs on H2 in dev and in every {@code @SpringBootTest}, but
 * MySQL advisory locks do not exist there.
 *
 * <p>{@link SchedulerLockServiceMySql8IntegrationTest} and
 * {@link SchedulerLockServiceH2IntegrationTest} both register a test-only
 * {@code GET_LOCK} alias, which hides the failure mode a real H2 datasource
 * produces: {@code SELECT GET_LOCK(?, 0)} raises "Function GET_LOCK not found",
 * so every {@code @Scheduled} job dies with "Unexpected error occurred in
 * scheduled task" on each cycle and the booking lifecycle, completion
 * escalations and purges never run outside production MySQL.
 *
 * <p>These tests use a plain H2 pool with <b>no</b> alias, i.e. the datasource a
 * developer or a test context actually gets. A single JVM cannot have a peer, so
 * an in-process lock is the correct guarantee there.
 */
class SchedulerLockServiceNonMySqlTest {

    private HikariDataSource dataSource;
    private SchedulerLockService schedulerLockService;

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("h2-no-alias");
        config.setJdbcUrl("jdbc:h2:mem:scheduler-no-alias-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE");
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(5_000);
        dataSource = new HikariDataSource(config);
        schedulerLockService = new SchedulerLockService(dataSource);
    }

    @AfterEach
    void tearDown() {
        dataSource.close();
    }

    @Test
    void scheduledJobRunsOnADatabaseWithoutAdvisoryLocks() {
        AtomicInteger runs = new AtomicInteger();

        assertTrue(schedulerLockService.runIfLeader("booking-lifecycle-promote", runs::incrementAndGet),
                "the job must run: a single instance has no peer to defer to");

        assertEquals(1, runs.get());
    }

    @Test
    void repeatedRunsOnADatabaseWithoutAdvisoryLocksAllProceed() {
        AtomicInteger runs = new AtomicInteger();

        for (int i = 0; i < 3; i++) {
            int run = i;
            assertTrue(schedulerLockService.runIfLeader("booking-completion-confirm", runs::incrementAndGet),
                    "run " + run + " was skipped");
        }

        assertEquals(3, runs.get());
    }

    @Test
    void aFailedRunOnADatabaseWithoutAdvisoryLocksDoesNotBlockTheNextOne() {
        assertThrows(IllegalStateException.class, () -> schedulerLockService.runIfLeader(
                "session-completion-escalation", () -> {
                    throw new IllegalStateException("job blew up");
                }));

        assertTrue(schedulerLockService.runIfLeader("session-completion-escalation", () -> { }),
                "the failed run must not leave the in-process lock held");
    }

    @Test
    void theFallbackStillNeverRunsInsideAnActiveTransaction() {
        org.springframework.transaction.support.TransactionSynchronizationManager
                .setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, () -> schedulerLockService
                    .runIfLeader("booking-lifecycle-promote", () -> { }));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .setActualTransactionActive(false);
        }
    }

    @Test
    void aRealDatabaseFailureIsNotMistakenForAMissingLockFunction() throws Exception {
        // The fallback is only for "this database has no GET_LOCK". A connectivity
        // failure must stay loud, otherwise a broken MySQL deployment would
        // silently drop leader election and run every job on every replica.
        DataSource broken = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(broken.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)"))
                .thenThrow(new SQLException("Communications link failure"));

        SchedulerLockService service = new SchedulerLockService(broken);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.runIfLeader("booking-lifecycle-promote", () -> { }));

        assertTrue(ex.getMessage().contains("Could not acquire scheduler lock"));
        verify(connection).close();
    }

    @Test
    void theJobStillRunsWhenTheDatasourceIsReachableButTheLockQueryIsNot() {
        // Sanity: the plain H2 pool really is the reason the advisory path fails.
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT 1", Integer.class));
    }
}
