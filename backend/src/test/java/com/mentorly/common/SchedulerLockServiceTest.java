package com.mentorly.common;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the MySQL advisory-lock based leader election used by
 * scheduled jobs.
 *
 * <p>MySQL advisory locks are connection-scoped: they are held until
 * {@code RELEASE_LOCK} runs on the owning connection or that connection dies.
 * These tests pin down that protocol — acquire and release happen on the same
 * pooled connection, the release happens only after the task returned (so a
 * peer cannot start the job before the task's commit), and every path returns
 * the connection to the pool.
 */
@ExtendWith(MockitoExtension.class)
class SchedulerLockServiceTest {

    private static final String ACQUIRE_SQL = "SELECT GET_LOCK(?, 0)";
    private static final String RELEASE_SQL = "SELECT RELEASE_LOCK(?)";

    @Mock
    private DataSource dataSource;

    private SchedulerLockService schedulerLockService;

    @BeforeEach
    void setUp() {
        schedulerLockService = new SchedulerLockService(dataSource);
    }

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void runIfLeaderRunsTaskAndReleasesLockOnTheSameConnection() throws SQLException {
        Connection connection = connectionReturning(1, 1);

        Runnable task = mock(Runnable.class);
        boolean ran = schedulerLockService.runIfLeader("booking-lifecycle-promote", task);

        assertTrue(ran);
        verify(task).run();
        // Acquire and release both went through the one borrowed connection.
        verify(connection).prepareStatement(ACQUIRE_SQL);
        verify(connection).prepareStatement(RELEASE_SQL);
        verify(connection).close();
        verify(dataSource).getConnection();
    }

    @Test
    void runIfLeaderSkipsTaskWhenAnotherInstanceHoldsLock() throws SQLException {
        Connection connection = connectionReturning(0, null);

        Runnable task = mock(Runnable.class);
        boolean ran = schedulerLockService.runIfLeader("booking-lifecycle-promote", task);

        assertFalse(ran);
        verify(task, never()).run();
        // A lock we never took must not be released (that would free a peer's lock).
        verify(connection, never()).prepareStatement(RELEASE_SQL);
        verify(connection).close();
    }

    @Test
    void runIfLeaderTreatsNullAcquireResultAsNotAcquired() throws SQLException {
        // MySQL returns NULL for an invalid lock name instead of raising an error.
        Connection connection = connectionReturning(0, null, true);

        boolean ran = schedulerLockService.runIfLeader("another-job", mock(Runnable.class));

        assertFalse(ran);
        verify(connection).close();
    }

    @Test
    void runIfLeaderReleasesTheLockOnlyAfterTheTaskReturned() throws SQLException {
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        boolean[] released = {false};
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            if (RELEASE_SQL.equals(invocation.getArgument(0))) {
                released[0] = true;
            }
            return statementReturning(1);
        });

        boolean[] releasedWhileRunning = {true};
        boolean ran = schedulerLockService.runIfLeader("notification-broadcast-poll", () -> {
            releasedWhileRunning[0] = released[0];
        });

        assertTrue(ran);
        assertFalse(releasedWhileRunning[0], "the lock must still be held while the task runs");
        assertTrue(released[0], "the lock must be released once the task finished");
    }

    @Test
    void runIfLeaderReleasesLockAndClosesConnectionWhenTaskThrows() throws SQLException {
        Connection connection = connectionReturning(1, 1);

        assertThrows(IllegalStateException.class, () -> schedulerLockService.runIfLeader(
                "files-expired-purge", () -> {
                    throw new IllegalStateException("job blew up");
                }));

        verify(connection).prepareStatement(RELEASE_SQL);
        verify(connection).close();
    }

    @Test
    void runIfLeaderClosesConnectionWhenAcquireFails() throws SQLException {
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(ACQUIRE_SQL)).thenThrow(new SQLException("no connection"));

        assertThrows(IllegalStateException.class,
                () -> schedulerLockService.runIfLeader("booking-lifecycle-promote", mock(Runnable.class)));

        verify(connection, never()).prepareStatement(RELEASE_SQL);
        verify(connection).close();
    }

    @Test
    void runIfLeaderTerminatesConnectionWhenReleaseDoesNotSucceed() throws SQLException {
        // RELEASE_LOCK returns 0 when the connection does not own the lock: the
        // connection must not go back to the pool still holding it.
        Connection connection = connectionReturning(1, 0);

        boolean ran = schedulerLockService.runIfLeader("audit-retention-purge", () -> { });

        assertTrue(ran);
        verify(connection).abort(any());
    }

    @Test
    void runIfLeaderPassesLockNameAsQueryParameter() throws SQLException {
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        PreparedStatement acquire = statementReturning(1);
        PreparedStatement release = statementReturning(1);
        when(connection.prepareStatement(ACQUIRE_SQL)).thenReturn(acquire);
        when(connection.prepareStatement(RELEASE_SQL)).thenReturn(release);
        String tricky = "mentorly'job";

        schedulerLockService.runIfLeader(tricky, () -> { });

        // The name is bound as a parameter, never concatenated into the SQL, and
        // it is not escaped or rewritten on the way in.
        verify(acquire).setString(1, tricky);
        verify(release).setString(1, tricky);
        InOrder inOrder = inOrder(connection);
        inOrder.verify(connection).prepareStatement(ACQUIRE_SQL);
        inOrder.verify(connection).prepareStatement(RELEASE_SQL);
    }

    @Test
    void runIfLeaderRejectsInvalidLockName() throws SQLException {
        assertThrows(IllegalArgumentException.class,
                () -> schedulerLockService.runIfLeader(null, () -> { }));
        assertThrows(IllegalArgumentException.class,
                () -> schedulerLockService.runIfLeader("", () -> { }));
        assertThrows(IllegalArgumentException.class,
                () -> schedulerLockService.runIfLeader("   ", () -> { }));
        assertThrows(IllegalArgumentException.class,
                () -> schedulerLockService.runIfLeader("x".repeat(65), () -> { }));
        // Long names would make MySQL return NULL, so they must never reach the DB.
        verify(dataSource, never()).getConnection();
    }

    @Test
    void runIfLeaderRefusesToRunInsideAnActiveTransaction() throws SQLException {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThrows(IllegalStateException.class, () -> schedulerLockService.runIfLeader(
                "booking-completion-confirm", mock(Runnable.class)));

        // Nothing is acquired, so nothing can be leaked or released early.
        verify(dataSource, never()).getConnection();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /**
     * Stubs a connection whose {@code GET_LOCK} and {@code RELEASE_LOCK} calls
     * return the given values.
     */
    private Connection connectionReturning(int acquireResult, Integer releaseResult) throws SQLException {
        return connectionReturning(acquireResult, releaseResult, false);
    }

    private Connection connectionReturning(int acquireResult, Integer releaseResult, boolean acquireIsNull)
            throws SQLException {
        Connection connection = mock(Connection.class);
        // The statement mocks are built first: stubbing one mock inside another
        // mock's when(...) leaves Mockito with unfinished stubbing.
        PreparedStatement acquireStatement = statementReturning(acquireResult, acquireIsNull);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(ACQUIRE_SQL)).thenReturn(acquireStatement);
        if (releaseResult != null) {
            PreparedStatement releaseStatement = statementReturning(releaseResult, false);
            when(connection.prepareStatement(RELEASE_SQL)).thenReturn(releaseStatement);
        }
        return connection;
    }

    private static PreparedStatement statementReturning(int value) throws SQLException {
        return statementReturning(value, false);
    }

    private static PreparedStatement statementReturning(int value, boolean isNull) throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getInt(1)).thenReturn(value);
        when(resultSet.wasNull()).thenReturn(isNull);
        return statement;
    }
}
