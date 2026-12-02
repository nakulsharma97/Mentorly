package com.mentorly.common.exception;

/**
 * A request that is well-formed but conflicts with the current state of a
 * resource — most importantly a stale write (the client edited a row that
 * someone else changed first). Maps to HTTP 409.
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
