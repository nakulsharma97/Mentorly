package com.mentorly.admin;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The reset suspends foreign-key enforcement because the table list has
 * reference cycles. That statement is vendor-specific: {@code SET
 * FOREIGN_KEY_CHECKS} exists only on MySQL/MariaDB, {@code SET
 * REFERENTIAL_INTEGRITY} only on H2 — running the wrong one aborted the reset
 * with a SQL syntax error on the first statement. The check must also run
 * before anything is deleted.
 */
class AdminResetServiceDatabaseTest {

    private AdminResetService service;
    private DatabaseMetaData metaData;

    @BeforeEach
    void setUp() throws Exception {
        Environment environment = mock(Environment.class);
        when(environment.getActiveProfiles()).thenReturn(new String[] { "dev" });

        metaData = mock(DatabaseMetaData.class);
        Connection connection = mock(Connection.class);
        when(connection.getMetaData()).thenReturn(metaData);
        EntityManager entityManager = mock(EntityManager.class);
        when(entityManager.unwrap(Connection.class)).thenReturn(connection);

        service = new AdminResetService(environment);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
    }

    @Test
    void mysqlAndMariaDbAndH2AreSupported() throws Exception {
        for (String product : new String[] { "MySQL", "MariaDB", "H2" }) {
            when(metaData.getDatabaseProductName()).thenReturn(product);
            assertDoesNotThrow(service::validateResetEnvironment, product + " must be supported");
        }
    }

    @Test
    void unsupportedDatabaseIsRejectedBeforeAnythingIsDeleted() throws Exception {
        when(metaData.getDatabaseProductName()).thenReturn("PostgreSQL");

        assertThrows(IllegalStateException.class, service::validateResetEnvironment);
    }
}
