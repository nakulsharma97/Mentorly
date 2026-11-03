package com.mentorly.common;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test-only stand-in for MySQL's {@code GET_LOCK}/{@code RELEASE_LOCK}, exposed
 * to H2 through {@code CREATE ALIAS} (H2 has no advisory locks).
 *
 * <p>The semantics mirror MySQL 8 where the production code depends on them: the
 * lock belongs to the <em>session</em> that took it, re-acquiring from that same
 * session succeeds, and another session gets 0. That is what makes it possible to
 * prove in a normal unit-test run that a lock was released rather than left on a
 * pooled connection.
 *
 * <p>Sessions are identified by H2's {@code SESSION_ID()}: H2 hands the alias a
 * fresh {@link java.sql.JdbcConnection} wrapper on every call, so comparing
 * {@link Connection} object identity would not work.
 */
public final class H2AdvisoryLock {

    /** Lock name → id of the session currently owning it. */
    private static final Map<String, String> OWNERS = new ConcurrentHashMap<>();

    private H2AdvisoryLock() {
    }

    /** Forgets every lock; called between tests so state cannot leak across cases. */
    public static void reset() {
        OWNERS.clear();
    }

    /** {@code SELECT GET_LOCK(name, timeout)}. */
    public static Integer getLock(Connection connection, String name, int timeoutSeconds) throws SQLException {
        String session = sessionId(connection);
        synchronized (OWNERS) {
            String owner = OWNERS.get(name);
            if (owner != null) {
                return owner.equals(session) ? 1 : 0;
            }
            OWNERS.put(name, session);
            return 1;
        }
    }

    /** {@code SELECT RELEASE_LOCK(name)}: 1 released, 0 not owned, null unknown. */
    public static Integer releaseLock(Connection connection, String name) throws SQLException {
        String session = sessionId(connection);
        synchronized (OWNERS) {
            String owner = OWNERS.get(name);
            if (owner == null) {
                return null;
            }
            if (!owner.equals(session)) {
                return 0;
            }
            OWNERS.remove(name);
            return 1;
        }
    }

    private static String sessionId(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT SESSION_ID()")) {
            if (!rs.next()) {
                throw new SQLException("H2 did not return a session id");
            }
            return rs.getString(1);
        }
    }
}
