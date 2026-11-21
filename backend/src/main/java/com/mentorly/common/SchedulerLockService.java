package com.mentorly.common;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-runner guard for {@code @Scheduled} jobs when the application runs
 * with multiple instances (e.g. k8s replicas). Uses MySQL's named advisory
 * locks ({@code GET_LOCK}/{@code RELEASE_LOCK}) so exactly one pod executes a
 * job per cycle — no Redis or external dependency required.
 *
 * <p><strong>The lock is connection-scoped, not transaction-scoped.</strong>
 * MySQL keeps a {@code GET_LOCK} lock until the owning session calls
 * {@code RELEASE_LOCK} or that session is closed; committing or rolling back a
 * transaction does <em>not</em> release it. Because a pooled connection returns
 * to HikariCP still holding the session, a lock that is never released leaks:
 * peer instances stay blocked, and later runs on this instance silently observe
 * {@code GET_LOCK = 0} and skip the job.
 *
 * <p>This service therefore borrows one dedicated connection from the pool,
 * takes the lock on it, runs the task, and only after the task's own transaction
 * has committed calls {@code RELEASE_LOCK} on that same connection and hands it
 * back to the pool. The dedicated connection is never the transaction-bound one,
 * so the task's transactional work still runs on a pool connection of its own.
 *
 * <p>The task owns its own transaction boundary. Callers must therefore not be
 * {@code @Transactional} themselves (that transaction would commit after the
 * lock was already released); annotate the work inside the task instead.
 *
 * <p><strong>Advisory locks exist only on MySQL/MariaDB.</strong> The application
 * also runs on H2 (dev profile, every {@code @SpringBootTest}), where
 * {@code SELECT GET_LOCK(...)} is a syntax error — every scheduled job died with
 * "Unexpected error occurred in scheduled task" on each cycle and the booking
 * lifecycle, completion escalation and purges never ran outside production. When
 * the database rejects the lock function itself, this service falls back to an
 * in-process lock, which gives the same single-runner guarantee because there is
 * only one JVM to serialise against. A connectivity or permission failure is
 * <em>not</em> a missing function: it still fails loudly, so a real MySQL
 * deployment cannot silently degrade to single-instance semantics.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchedulerLockService {

    /** MySQL advisory lock names are limited to 64 characters. */
    private static final int MAX_LOCK_NAME_LENGTH = 64;

    private static final String ACQUIRE_SQL = "SELECT GET_LOCK(?, 0)";
    private static final String RELEASE_SQL = "SELECT RELEASE_LOCK(?)";

    private final DataSource dataSource;

    /** Used only when the database has no advisory locks (dev/test H2). */
    private final Map<String, ReentrantLock> inProcessLocks = new ConcurrentHashMap<>();

    private final AtomicBoolean fallbackLogged = new AtomicBoolean();

    /**
     * {@code null} until the first run decides; {@code false} once the database
     * has rejected {@code GET_LOCK} as an unknown function, after which every run
     * takes the in-process path without touching the database again.
     */
    private volatile Boolean advisoryLocksAvailable;

    /**
     * Runs {@code task} only on the instance that wins the named advisory
     * lock. Non-leader instances return immediately without running the task.
     *
     * @param lockName unique identifier for the job (max 64 chars)
     * @param task     the job to run on the leader instance; it must commit its
     *                 own work (its own transaction) before returning
     * @return {@code true} if this instance acquired the lock and ran the task,
     *         {@code false} if another instance holds the lock
     * @throws IllegalStateException if called from inside an active transaction
     *                               or if the lock cannot be acquired
     */
    public boolean runIfLeader(String lockName, Runnable task) {
        String safeName = validate(lockName);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // An outer transaction would commit after the lock was released,
            // which is exactly the race the lock exists to prevent.
            throw new IllegalStateException(
                    "runIfLeader(...) must not be called inside a transaction; the advisory lock has to "
                            + "outlive the task's commit. Move the caller's @Transactional boundary inside the task.");
        }

        Connection lockConnection = borrowConnection(safeName);
        try {
            if (Boolean.FALSE.equals(advisoryLocksAvailable)) {
                return runWithInProcessLock(safeName, task);
            }
            Integer acquired;
            try {
                acquired = acquireLock(lockConnection, safeName);
            } catch (IllegalStateException ex) {
                if (!isMissingLockFunction(ex.getCause())) {
                    // A real failure (connectivity, permissions, deadlock) must
                    // stay loud: downgrading here would silently disable leader
                    // election on a healthy MySQL deployment.
                    throw ex;
                }
                advisoryLocksAvailable = Boolean.FALSE;
                if (fallbackLogged.compareAndSet(false, true)) {
                    log.warn("Database has no GET_LOCK/RELEASE_LOCK functions; scheduled jobs fall back "
                            + "to an in-process lock. That is only correct for a single instance (dev/test).");
                }
                return runWithInProcessLock(safeName, task);
            }
            if (!Integer.valueOf(1).equals(acquired)) {
                // Another instance holds the lock for this cycle; it is not ours
                // to release, and recording anything here would be a no-op.
                log.debug("Scheduler lock '{}' is held by another instance; skipping", safeName);
                return false;
            }
            try {
                task.run();
            } finally {
                // Deferred on purpose: releasing before the task's commit would
                // let a peer start the same job while our writes are invisible.
                releaseLock(lockConnection, safeName);
            }
            return true;
        } finally {
            closeQuietly(lockConnection, safeName);
        }
    }

    /**
     * Whether the driver rejected {@code GET_LOCK} because the function does not
     * exist (H2 and other non-MySQL databases), as opposed to failing for a real
     * reason. H2 reports {@code Function "GET_LOCK" not found}; MySQL syntax
     * errors carry SQLState 42xxx.
     */
    private static boolean isMissingLockFunction(Throwable cause) {
        if (!(cause instanceof SQLException)) {
            return false;
        }
        SQLException sqlException = (SQLException) cause;
        String message = sqlException.getMessage();
        if (message == null || !message.toUpperCase(Locale.ROOT).contains("GET_LOCK")) {
            return false;
        }
        String state = sqlException.getSQLState();
        return message.toLowerCase(Locale.ROOT).contains("not found")
                || (state != null && state.startsWith("42"));
    }

    /**
     * Single-runner guard for databases without advisory locks. One JVM means one
     * candidate, so a JVM-local lock provides exactly the guarantee the database
     * lock would: a second overlapping run inside this process is skipped.
     */
    private boolean runWithInProcessLock(String lockName, Runnable task) {
        ReentrantLock lock = inProcessLocks.computeIfAbsent(lockName, name -> new ReentrantLock());
        if (!lock.tryLock()) {
            log.debug("In-process scheduler lock '{}' is held; skipping", lockName);
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Borrows a connection from the pool that is not bound to any transaction. */
    private Connection borrowConnection(String lockName) {
        try {
            return dataSource.getConnection();
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Could not borrow a connection for scheduler lock '" + lockName + "'", ex);
        }
    }

    private static Integer acquireLock(Connection connection, String lockName) {
        try {
            return callLockFunction(connection, ACQUIRE_SQL, lockName);
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not acquire scheduler lock '" + lockName + "'", ex);
        }
    }

    /**
     * Executes a one-row {@code SELECT} taking a single string parameter and
     * returns its first column, or {@code null} when the function yielded SQL
     * {@code NULL} (MySQL reports "lock name too long" and similar errors that
     * way instead of failing).
     */
    private static Integer callLockFunction(Connection connection, String sql, String lockName)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, lockName);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                int value = rs.getInt(1);
                return rs.wasNull() ? null : value;
            }
        }
    }

    /**
     * Releases the lock on the connection that took it, then makes sure a
     * failed release cannot be handed back to the pool: a connection that still
     * owns the lock would leak it for other instances, so it is terminated
     * instead of being recycled.
     */
    private void releaseLock(Connection lockConnection, String lockName) {
        try {
            Integer released = callLockFunction(lockConnection, RELEASE_SQL, lockName);
            if (Integer.valueOf(1).equals(released)) {
                log.debug("Scheduler lock '{}' released", lockName);
                return;
            }
            log.warn("Scheduler lock '{}' was not released by its owning connection (RELEASE_LOCK returned {}); "
                    + "terminating that connection so the lock cannot leak into the pool", lockName, released);
        } catch (SQLException ex) {
            log.warn("Could not release scheduler lock '{}'; terminating that connection so the lock "
                    + "cannot leak into the pool", lockName, ex);
        }
        abortQuietly(lockConnection, lockName);
    }

    private static void closeQuietly(Connection connection, String lockName) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ex) {
            // HikariCP only fails close() on an already-broken connection.
            log.warn("Could not close the connection used for scheduler lock '{}'", lockName, ex);
        }
    }

    /**
     * Physically terminates the connection (instead of returning it to the
     * pool) so MySQL ends the session and drops every advisory lock it holds.
     */
    private static void abortQuietly(Connection connection, String lockName) {
        try {
            connection.abort(Runnable::run);
        } catch (Exception | AbstractMethodError ex) {
            log.warn("Could not terminate the connection holding scheduler lock '{}'; the lock may persist "
                    + "until that connection is retired", lockName, ex);
        }
    }

    private static String validate(String lockName) {
        if (lockName == null || lockName.isBlank() || lockName.length() > MAX_LOCK_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "Lock name must be 1-" + MAX_LOCK_NAME_LENGTH + " characters");
        }
        return lockName;
    }
}
