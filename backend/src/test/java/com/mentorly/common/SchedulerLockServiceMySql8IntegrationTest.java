package com.mentorly.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The same lock-lifecycle proofs as {@link SchedulerLockServiceH2IntegrationTest},
 * but against a <strong>real MySQL 8</strong> server, which is the only place the
 * {@code GET_LOCK} behaviour itself is genuine (transaction commit does not free
 * the lock; only {@code RELEASE_LOCK} or closing the session does).
 *
 * <p>The repository does not depend on Testcontainers, and Docker is not
 * available in every CI runner, so this test is opt-in: it runs only when
 * {@code MENTORLY_TEST_MYSQL_URL} is set (a scratch database — the test creates
 * and drops no schema, it only uses {@code GET_LOCK}). Example:
 *
 * <pre>
 * MENTORLY_TEST_MYSQL_URL='jdbc:mysql://localhost:3306/mentorly_test?useSSL=false&amp;allowPublicKeyRetrieval=true&amp;serverTimezone=UTC' \
 * MENTORLY_TEST_MYSQL_USERNAME=root MENTORLY_TEST_MYSQL_PASSWORD=secret \
 *   mvn -B -ntp test -Dtest=SchedulerLockServiceMySql8IntegrationTest
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "MENTORLY_TEST_MYSQL_URL", matches = ".+")
class SchedulerLockServiceMySql8IntegrationTest {

    private static final String GET_LOCK_SQL = "SELECT GET_LOCK(?, 0)";

    private HikariDataSource dataSource;
    private SchedulerLockService schedulerLockService;
    /** Unique per run so leftovers from an aborted earlier run cannot interfere. */
    private final String baseLockName = "sched-lock-it-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void setUp() {
        dataSource = pool("mysql-leader", 3);
        schedulerLockService = new SchedulerLockService(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void aSecondConcurrentRunIsSkippedWhileTheFirstIsStillRunning() throws Exception {
        String lockName = baseLockName + "-concurrent";
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> firstRun = executor.submit(() -> schedulerLockService.runIfLeader(lockName, () -> {
                started.countDown();
                await(finish);
            }));
            assertTrue(started.await(15, TimeUnit.SECONDS), "the first run never started");

            AtomicBoolean secondRan = new AtomicBoolean(false);
            assertFalse(schedulerLockService.runIfLeader(lockName, () -> secondRan.set(true)),
                    "a second run must be skipped while the first holds the lock");
            assertFalse(secondRan.get());

            finish.countDown();
            assertTrue(firstRun.get(15, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void theLockIsReleasedSoLaterRunsProceed() {
        String lockName = baseLockName + "-release";
        AtomicInteger runs = new AtomicInteger();

        for (int i = 0; i < 3; i++) {
            int run = i;
            assertTrue(schedulerLockService.runIfLeader(lockName, () -> {
                runs.incrementAndGet();
                new JdbcTemplate(dataSource).queryForObject("SELECT 1", Integer.class);
            }), "run " + run + " was skipped");
        }

        assertEquals(3, runs.get());
    }

    @Test
    void theLockIsReleasedWhenTheTaskThrows() {
        String lockName = baseLockName + "-throwing";

        assertThrows(IllegalStateException.class, () -> schedulerLockService.runIfLeader(lockName, () -> {
            throw new IllegalStateException("job blew up");
        }));

        assertTrue(schedulerLockService.runIfLeader(lockName, () -> { }));
    }

    /**
     * The regression this whole change exists for: with a two-connection pool an
     * unreleased lock ends up on a pooled session, so roughly every other run
     * lands on the other connection, sees {@code GET_LOCK = 0} and is skipped.
     */
    @Test
    void repeatedRunsNeverLeaveTheLockOnAPooledConnection() {
        String lockName = baseLockName + "-leak";
        AtomicInteger runs = new AtomicInteger();

        for (int i = 0; i < 20; i++) {
            int run = i;
            assertTrue(schedulerLockService.runIfLeader(lockName, () -> {
                runs.incrementAndGet();
                new JdbcTemplate(dataSource).queryForObject("SELECT 1", Integer.class);
            }), "run " + run + " was skipped: an earlier run left the lock on a pooled connection");
        }

        assertEquals(20, runs.get());
    }

    private HikariDataSource pool(String name, int maxPoolSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(System.getenv("MENTORLY_TEST_MYSQL_URL"));
        config.setUsername(envOrDefault("MENTORLY_TEST_MYSQL_USERNAME", "root"));
        config.setPassword(envOrDefault("MENTORLY_TEST_MYSQL_PASSWORD", ""));
        config.setMaximumPoolSize(maxPoolSize);
        config.setConnectionTimeout(10_000);
        return new HikariDataSource(config);
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
