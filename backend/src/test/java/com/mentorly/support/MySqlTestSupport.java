package com.mentorly.support;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Helpers for the MySQL-only test suite.
 * <p>
 * The mentor search queries use {@code MATCH ... AGAINST} and {@code EXPLAIN}, which
 * H2 cannot execute, so those tests cannot share the in-memory datasource the rest of
 * the suite uses. They are tagged {@code mysql} and excluded from the default build
 * (see the surefire configuration in {@code pom.xml}); run them with
 * {@code mvn test -Pmysql-tests} against a throwaway schema.
 * <p>
 * Always point {@code TEST_MYSQL_*} at a disposable database. These tests migrate and
 * seed their schema, and must never touch production or a shared instance.
 */
public final class MySqlTestSupport {

    private MySqlTestSupport() {
    }

    /**
     * Default datasource for the MySQL test suite: a disposable local schema, matching
     * the dev-profile local credentials. Override with {@code TEST_MYSQL_URL}.
     */
    public static final String DEFAULT_URL =
            "jdbc:mysql://localhost:3306/mentorly_perf"
                    + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";

    public static final String DEFAULT_USER = "root";
    public static final String DEFAULT_PASSWORD = "12345";

    /**
     * Fails the test when the connection is not actually MySQL.
     * <p>
     * Without this guard a misconfigured run could silently execute the "MySQL" tests
     * against H2, where the full-text predicates do not exist — the test would then
     * pass while proving nothing.
     */
    public static void assertMySql(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            String version = connection.getMetaData().getDatabaseProductVersion();
            if (!product.toLowerCase().contains("mysql") && !product.toLowerCase().contains("mariadb")) {
                throw new IllegalStateException(
                        "MySQL tests must run against MySQL, but the datasource reports '"
                                + product + "'. Set TEST_MYSQL_URL to a disposable MySQL 8 schema.");
            }
            if (version.startsWith("5.")) {
                throw new IllegalStateException(
                        "MySQL 5.x is not supported by the full-text predicates under test; found " + version);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Cannot inspect the MySQL test datasource", ex);
        }
    }

    /** Runs a statement, translating SQL failures into assertion-friendly exceptions. */
    public static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
