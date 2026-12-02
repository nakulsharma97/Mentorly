package com.mentorly.common;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "That value is already in use" is only right for a duplicate key. A too-long
 * value or a broken reference is a bad request and used to be reported as a
 * conflict, which hid the cause of failing ledger/booking writes.
 */
class GlobalExceptionHandlerDataIntegrityTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void duplicateKeyIsReportedAsConflict() {
        DataIntegrityViolationException ex = new DataIntegrityViolationException(
                "could not execute statement",
                new SQLIntegrityConstraintViolationException(
                        "Duplicate entry 'mentor@example.com' for key 'uk_users_email'",
                        "23000", 1062));

        var response = handler.handleDataIntegrityViolation(ex);

        assertEquals(409, response.getStatusCode().value());
        assertTrue(errorOf(response).contains("already in use"));
    }

    @Test
    void dataTooLongIsReportedAsBadRequest() {
        DataIntegrityViolationException ex = new DataIntegrityViolationException(
                "could not execute statement",
                new SQLException("Data truncation: Data too long for column 'description'", "22001", 1406));

        var response = handler.handleDataIntegrityViolation(ex);

        assertEquals(400, response.getStatusCode().value());
        assertTrue(errorOf(response).contains("Invalid or too long value"));
    }

    @Test
    void foreignKeyFailureIsReportedAsBadRequest() {
        DataIntegrityViolationException ex = new DataIntegrityViolationException(
                "could not execute statement",
                new SQLIntegrityConstraintViolationException(
                        "Cannot add or update a child row: a foreign key constraint fails"));

        var response = handler.handleDataIntegrityViolation(ex);

        assertEquals(400, response.getStatusCode().value());
    }

    @SuppressWarnings("unchecked")
    private static String errorOf(org.springframework.http.ResponseEntity<ApiResponse<Map<String, Object>>> response) {
        return String.valueOf(response.getBody().data().get("error"));
    }
}
