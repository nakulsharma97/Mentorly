package com.mentorly.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * End-to-end lock lifecycle against a real HikariCP pool.
 *
 * <p>H2 has no advisory locks, so {@code GET_LOCK}/{@code RELEASE_LOCK} are
 * registered as {@code CREATE ALIAS} functions backed by {@link H2AdvisoryLock},
 * which reproduces MySQL's connection-scoped behaviour. This exercises the exact
 * production hazard: the lock lives on a <em>pooled</em> connection, so a run
 * that never releases it (or releases it on a different connection) makes later
 * runs silently skip.
 *
 * <p>A MySQL 8 run of the same proofs is available through
 * {@link SchedulerLockServiceMySql8IntegrationTest}.
 */
class SchedulerLockServiceH2IntegrationTest {

    private static final String GET_LOCK_SQL = "SELECT GET_LOCK(?, 0)";

    private HikariDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private SchedulerLockService schedulerLockService;
    private String jdbcUrl;

    @BeforeEach
    void setUp() {
        H2AdvisoryLock.reset();
        jdbcUrl = "jdbc:h2:mem:scheduler-lock-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
        dataSource = pool("leader", 2);
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("CREATE ALIAS IF NOT EXISTS GET_LOCK FOR \""
                + H2AdvisoryLock.class.getName() + ".getLock\"");
        jdbcTemplate.execute("CREATE ALIAS IF NOT EXISTS RELEASE_LOCK FOR \""
                + H2AdvisoryLock.class.getName() + ".releaseLock\"");
        schedulerLockService = new SchedulerLockService(dataSource);
    }

    @AfterEach
    void tearDown() {
        dataSource.close();
        H2AdvisoryLock.reset();
    }

    @Test
    void aSecondConcurrentRunIsSkippedWhileTheFirstIsStillRunning() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> firstRun = executor.submit(() -> schedulerLockService.runIfLeader("job", () -> {
                started.countDown();
                await(finish);
            }));
            assertTrue(started.await(10, TimeUnit.SECONDS), "the first run never started");

            AtomicBoolean secondRan = new AtomicBoolean(false);
            boolean second = schedulerLockService.runIfLeader("job", () -> secondRan.set(true));

            assertFalse(second, "a second run must be skipped while the first holds the lock");
            assertFalse(secondRan.get(), "the skipped run must not execute its task");

            finish.countDown();
            assertTrue(firstRun.get(10, TimeUnit.SECONDS), "the first run must acquire and finish");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aPeerInstanceCannotAcquireWhileTheLeaderRunsButCanAfterwards() {
        // A separate pool answers as a separate MySQL session / second instance.
        try (HikariDataSource peer = pool("peer", 1)) {
            JdbcTemplate peerJdbc = new JdbcTemplate(peer);

            assertTrue(schedulerLockService.runIfLeader("job", () -> assertEquals(0,
                    peerJdbc.queryForObject(GET_LOCK_SQL, Integer.class, "job"),
                    "a peer must not get the lock while the leader is running")));

            assertEquals(1, peerJdbc.queryForObject(GET_LOCK_SQL, Integer.class, "job"),
                    "the lock must be free for another instance after the run finished");
            assertEquals(1, peerJdbc.queryForObject("SELECT RELEASE_LOCK(?)", Integer.class, "job"));
        }
    }

    @Test
    void theLockIsReleasedSoLaterRunsProceed() {
        AtomicInteger runs = new AtomicInteger();

        for (int i = 0; i < 3; i++) {
            int run = i;
            assertTrue(schedulerLockService.runIfLeader("job", () -> {
                runs.incrementAndGet();
                // Forces a second physical connection from the pool while the
                // lock connection is still borrowed.
                jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            }), "run " + run + " was skipped");
        }

        assertEquals(3, runs.get());
    }

    @Test
    void theLockIsReleasedWhenTheTaskThrows() {
        assertThrows(IllegalStateException.class, () -> schedulerLockService.runIfLeader("job", () -> {
            throw new IllegalStateException("job blew up");
        }));

        assertTrue(schedulerLockService.runIfLeader("job", () -> { }),
                "the failed run must not leave the lock behind");
    }

    @Test
    void repeatedRunsNeverLeaveTheLockOnAPooledConnection() {
        AtomicInteger runs = new AtomicInteger();
        String lockName = "leak-check";

        // The probe answers as an independent MySQL session, so it can only take
        // the lock if the run really released it instead of leaving it on the
        // pooled connection it borrowed.
        try (HikariDataSource probe = pool("leak-probe", 1)) {
            JdbcTemplate probeJdbc = new JdbcTemplate(probe);
            for (int i = 0; i < 25; i++) {
                int run = i;
                assertTrue(schedulerLockService.runIfLeader(lockName, () -> {
                    runs.incrementAndGet();
                    jdbcTemplate.queryForObject("SELECT 1", Integer.class);
                }), "run " + run + " was skipped: an earlier run left the lock on a pooled connection");

                assertEquals(1, probeJdbc.queryForObject(GET_LOCK_SQL, Integer.class, lockName),
                        "run " + run + " left the lock held");
                assertEquals(1, probeJdbc.queryForObject("SELECT RELEASE_LOCK(?)", Integer.class, lockName));
            }
        }

        assertEquals(25, runs.get(), "every run must execute exactly once");
    }

    private HikariDataSource pool(String name, int maxPoolSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(jdbcUrl);
        config.setMaximumPoolSize(maxPoolSize);
        config.setConnectionTimeout(5_000);
        return new HikariDataSource(config);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
