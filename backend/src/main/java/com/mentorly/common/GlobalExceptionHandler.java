package com.mentorly.common;

import com.mentorly.notification.EmailNotConfiguredException;
import io.sentry.Sentry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import jakarta.validation.ConstraintViolationException;

import org.slf4j.MDC;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GlobalExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiClientException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleApiClientException(ApiClientException ex) {
        LOG.warn("API client exception: {}", ex.getMessage(), ex);
        return ResponseEntity.status(ex.getStatus())
                .body(new ApiResponse<>("Request failed", baseError(ex.getCode(), ex.getMessage(), ex.isRetryable())));
    }

    /**
     * Failed authentication (wrong password via DaoAuthenticationProvider, or a
     * disabled/locked account) surfaces as an AuthenticationException from the
     * login call. It is a client error — 401 Unauthorized — and must never be
     * reported as a 500 or sent to Sentry. The message stays generic so it does
     * not reveal whether a given email exists.
     */
    @ExceptionHandler(AuthenticationException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ApiResponse<Map<String, Object>> handleAuthenticationFailed(AuthenticationException ex) {
        LOG.warn("Authentication failed: {}", ex.getMessage());
        return new ApiResponse<>("Request failed",
                baseError("UNAUTHORIZED", "Invalid email or password", false));
    }

    /**
     * An endpoint that must deliver a code was called while email delivery is
     * switched off in a production-like environment. 503 (not 4xx) tells the
     * client the service is temporarily unavailable and the failure is on our
     * side, and the message is safe to show verbatim.
     */
    @ExceptionHandler(EmailNotConfiguredException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleEmailNotConfigured(
            EmailNotConfiguredException ex) {
        LOG.warn("Email delivery requested but not configured: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ApiResponse<>(EmailNotConfiguredException.MESSAGE,
                        baseError("EMAIL_NOT_CONFIGURED", EmailNotConfiguredException.MESSAGE, false)));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        LOG.warn("Invalid request: {}", ex.getMessage(), ex);
        return new ApiResponse<>("Request failed", baseError("BAD_REQUEST", ex.getMessage(), false));
    }

    /**
     * Database unique-constraint violations (e.g. two simultaneous signups
     * claiming the same username/email, or an admin tool creating a duplicate
     * handle). These are client errors — 409 Conflict — never 500s. The
     * message stays generic because the same exception can be raised by
     * several columns (email, username, …).
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleDataIntegrityViolation(
            DataIntegrityViolationException ex) {
        // "That value is already in use" is only true for a duplicate key. A value
        // that is too long, a broken foreign key or a failed NOT NULL is a bad
        // request, and telling the user to "choose a different one" (409) hid the
        // real cause of ledger/booking write failures.
        if (isDuplicateKey(ex)) {
            LOG.warn("Unique constraint violation: {}", ex.getMostSpecificCause().getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ApiResponse<>("Request failed",
                            baseError("CONFLICT",
                                    "That value is already in use. Please choose a different one.",
                                    false)));
        }
        LOG.error("Data integrity violation", ex);
        return ResponseEntity.badRequest()
                .body(new ApiResponse<>("Request failed",
                        baseError("BAD_REQUEST", "Invalid or too long value", false)));
    }

    private static final java.util.regex.Pattern DUPLICATE_KEY = java.util.regex.Pattern.compile(
            "duplicate entry|duplicate key|unique index|unique constraint|primary key violation",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** A unique/primary-key conflict, as opposed to any other integrity failure. */
    static boolean isDuplicateKey(Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof java.sql.SQLException sql) {
                // 23000 is integrity-constraint; MySQL 1062 / H2 23505 are duplicates.
                if (sql.getErrorCode() == 1062 || "23505".equals(sql.getSQLState())) {
                    return true;
                }
            }
            String message = cause.getMessage();
            if (message != null && DUPLICATE_KEY.matcher(message).find()) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleValidation(MethodArgumentNotValidException ex) {
        Map<String, String> errors = ex.getBindingResult().getFieldErrors().stream()
                .collect(Collectors.toMap(
                        err -> err.getField(),
                        err -> err.getDefaultMessage() == null ? "Invalid value" : err.getDefaultMessage(),
                        (first, second) -> first,
                        LinkedHashMap::new));
        LOG.warn("Validation failed: {}", errors, ex);
        return ResponseEntity.badRequest().body(new ApiResponse<>("Request failed", validationBody(errors)));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleConstraintViolation(ConstraintViolationException ex) {
        Map<String, String> errors = ex.getConstraintViolations().stream()
                .collect(Collectors.toMap(
                        violation -> {
                            String path = violation.getPropertyPath() == null ? "request"
                                    : violation.getPropertyPath().toString();
                            int lastDot = path.lastIndexOf('.');
                            return lastDot >= 0 ? path.substring(lastDot + 1) : path;
                        },
                        violation -> violation.getMessage() == null ? "Invalid value" : violation.getMessage(),
                        (first, second) -> first,
                        LinkedHashMap::new));
        LOG.warn("Constraint violation: {}", errors, ex);
        return ResponseEntity.badRequest().body(new ApiResponse<>("Request failed", validationBody(errors)));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Map<String, Object>> handleUnreadableMessage(HttpMessageNotReadableException ex) {
        return new ApiResponse<>("Request failed",
                baseError("BAD_REQUEST", "Malformed or unreadable request body", false));
    }

    @ExceptionHandler({ MissingRequestHeaderException.class, MissingServletRequestParameterException.class })
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Map<String, Object>> handleMissingRequestValue(Exception ex) {
        return new ApiResponse<>("Request failed",
                baseError("BAD_REQUEST", "Required request value is missing", false));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public ApiResponse<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        return new ApiResponse<>("Request failed",
                baseError("METHOD_NOT_ALLOWED", "HTTP method is not allowed for this endpoint", false));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    public ApiResponse<Map<String, Object>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
        return new ApiResponse<>("Request failed",
                baseError("UNSUPPORTED_MEDIA_TYPE", "Unsupported media type", false));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    @ResponseStatus(HttpStatus.NOT_ACCEPTABLE)
    public ApiResponse<Map<String, Object>> handleMediaTypeNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        return new ApiResponse<>("Request failed",
                baseError("NOT_ACCEPTABLE", "Requested media type is not acceptable", false));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public ApiResponse<Map<String, Object>> handleUploadTooLarge(MaxUploadSizeExceededException ex) {
        return new ApiResponse<>("Request failed",
                baseError("PAYLOAD_TOO_LARGE", "Uploaded file exceeds the maximum size", false));
    }

    @ExceptionHandler({ MethodArgumentTypeMismatchException.class, ResponseStatusException.class })
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Map<String, Object>> handleRequestFormat(Exception ex) {
        LOG.warn("Request format error", ex);
        return new ApiResponse<>("Request failed", baseError("REQUEST_FORMAT_ERROR", "Invalid request format", false));
    }

    // Unmatched routes (e.g. a typo'd /api/... path or an admin URL that no
    // controller maps) throw NoResourceFoundException/NoHandlerFoundException
    // instead of reaching a controller. These are client errors, not server
    // faults, so they must be returned as 404 — the generic catch-all below
    // must never turn them into 500s.
    @ExceptionHandler({ NoResourceFoundException.class, NoHandlerFoundException.class })
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Map<String, Object>> handleNotFound(Exception ex) {
        LOG.warn("Resource not found: {}", ex.getMessage());
        return new ApiResponse<>("Request failed", baseError("NOT_FOUND", "Resource not found", false));
    }

    // Note: this catch-all intentionally lives in the LOWEST_PRECEDENCE advice.
    // ServiceGlobalExceptionHandler (HIGHEST_PRECEDENCE) resolves the specific
    // service exceptions (ResourceNotFoundException, UnauthorizedException,
    // BadRequestException, MeetingProviderException) first; only exceptions that
    // no specific handler matches reach this fallback.
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ApiResponse<Map<String, Object>> handleUnhandled(Exception ex) {
        LOG.error("Unhandled exception processing request", ex);
        Sentry.captureException(ex);
        // Never echo the raw exception message to the client — it may expose
        // internal details (SQL fragments, class names, file paths). Full
        // details are captured in logs and Sentry; the client gets a generic
        // message with the trace id for correlation.
        return new ApiResponse<>("Request failed",
                baseError("INTERNAL_ERROR", "Unexpected server error", true));
    }

    private Map<String, Object> baseError(String code, String errorMessage, boolean retryable) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("error", errorMessage);
        error.put("message", errorMessage);
        error.put("retryable", retryable);
        error.put("traceId", MDC.get("traceId") == null ? "na" : MDC.get("traceId"));
        return error;
    }

    private Map<String, Object> validationBody(Map<String, String> errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", 400);
        body.put("errors", errors);
        return body;
    }
}
