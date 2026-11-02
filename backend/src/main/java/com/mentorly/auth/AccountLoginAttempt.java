package com.mentorly.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;

/**
 * Failure counter for ONE account (or one unresolvable identifier), used to
 * block password guessing that rotates source IPs.
 *
 * <p>Complements {@link LoginAttempt}, which is keyed by IP and therefore blind
 * to a distributed attack on a single account. The row is reused per
 * {@link #identifier}, so the table does not grow per attempt.
 */
@Entity
@Table(name = "account_login_attempts")
@Getter
@Setter
public class AccountLoginAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * {@code u:<user id>} for a resolved account, {@code i:<normalized
     * identifier>} otherwise. See {@link AccountLoginThrottle#keyFor}.
     */
    @Column(name = "identifier", nullable = false, length = 255)
    private String identifier;

    /** Failures recorded inside the current window. */
    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    /** How many times this identifier has been locked; drives the backoff. */
    @Column(name = "lock_count", nullable = false)
    private int lockCount;

    @Column(name = "last_attempt_at", nullable = false)
    private OffsetDateTime lastAttemptAt = OffsetDateTime.now();

    /** Temporary lockout; in the past or null when the account is usable again. */
    @Column(name = "locked_until")
    private OffsetDateTime lockedUntil;
}
