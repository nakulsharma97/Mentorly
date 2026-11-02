package com.mentorly.auth;

import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Locale;

/**
 * Per-account brute-force protection, independent of the per-IP counters in
 * {@link AuthAttemptRecorder}.
 *
 * <p>Why both: the per-IP counter stops one host hammering the form, but an
 * attacker with a pool of addresses can spend a few guesses per IP against a
 * single account and never trip it. This service buckets failures by the
 * <em>account</em> instead:
 *
 * <ul>
 *   <li>{@code 10} failures inside {@code 15} minutes lock the account for
 *       {@code 15} minutes.</li>
 *   <li>Each further lock for the same identifier doubles the wait (15m, 30m,
 *       1h, 2h, capped at 4h), so a persistent attacker pays progressively
 *       more without a legitimate user being locked out forever.</li>
 *   <li>Any successful login clears the row, and the counter restarts after a
 *       quiet window, so a user who mistypes a few times is never trapped.</li>
 * </ul>
 *
 * <p>Identifiers that do not resolve to a user are tracked too, under their own
 * key, with the same thresholds — the caller answers a locked identifier with
 * exactly the same generic error as a wrong password, so being throttled never
 * reveals whether the account exists.
 */
@Service
@RequiredArgsConstructor
public class AccountLoginThrottle {

    private static final Logger LOG = LoggerFactory.getLogger(AccountLoginThrottle.class);

    /** Failures allowed inside one window before the account is locked. */
    static final int MAX_FAILURES = 10;

    /** Window after which an accumulated counter starts over. */
    static final Duration WINDOW = Duration.ofMinutes(15);

    /** First lockout; doubles per repeat lock up to {@link #MAX_LOCK}. */
    static final Duration FIRST_LOCK = Duration.ofMinutes(15);

    static final Duration MAX_LOCK = Duration.ofHours(4);

    /** Upper bound on the identifier we store (unique key + longest valid email). */
    private static final int MAX_IDENTIFIER_LENGTH = 255;

    private final AccountLoginAttemptRepository repository;

    /**
     * Bucket key for one login attempt. A resolved account is keyed by its id so
     * email and username sign-in share one counter; anything unresolved is keyed
     * by the normalized identifier it was attempted with. Both forms are
     * throttled identically.
     */
    public String keyFor(User user, String normalizedIdentifier) {
        if (user != null && user.getId() != null) {
            return "u:" + user.getId();
        }
        String identifier = normalizedIdentifier == null
                ? ""
                : normalizedIdentifier.trim().toLowerCase(Locale.ROOT);
        if (identifier.length() > MAX_IDENTIFIER_LENGTH) {
            identifier = identifier.substring(0, MAX_IDENTIFIER_LENGTH);
        }
        return "i:" + identifier;
    }

    /** True while the identifier is inside a temporary lockout window. */
    public boolean isLocked(String key) {
        return repository.findByIdentifier(key)
                .map(attempt -> attempt.getLockedUntil() != null
                        && attempt.getLockedUntil().isAfter(OffsetDateTime.now()))
                .orElse(false);
    }

    /**
     * Records one failed attempt for the identifier and arms the next lock when
     * the threshold is reached.
     *
     * <p>{@code REQUIRES_NEW} for the same reason as the per-IP recorder: the
     * failed login throws inside the auth transaction, which rolls back, so a row
     * written in that transaction would never survive.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(String key) {
        try {
            AccountLoginAttempt attempt = repository.findByIdentifier(key)
                    .orElseGet(() -> {
                        AccountLoginAttempt fresh = new AccountLoginAttempt();
                        fresh.setIdentifier(key);
                        return fresh;
                    });
            OffsetDateTime now = OffsetDateTime.now();
            int count = withinWindow(attempt, now) + 1;
            attempt.setAttemptCount(count);
            attempt.setLastAttemptAt(now);

            if (count >= MAX_FAILURES) {
                int lockCount = attempt.getLockCount() + 1;
                attempt.setLockCount(lockCount);
                attempt.setLockedUntil(now.plus(lockDuration(lockCount)));
                // The lock is now the state that matters: restart the counter so
                // the first mistake after it expires does not instantly re-lock.
                attempt.setAttemptCount(0);
                LOG.warn("Account login throttled: key={}, lockCount={}", key, lockCount);
            }

            repository.save(attempt);
        } catch (RuntimeException ex) {
            // Never turn throttling into a 500 on the login path.
            LOG.warn("Failed to record account login attempt for key={}", key, ex);
        }
    }

    /**
     * Clears the counter after a successful login, in its own transaction for the
     * same rollback reason as {@link #recordFailure}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reset(String key) {
        try {
            int removed = repository.deleteByIdentifier(key);
            if (removed > 0) {
                LOG.debug("Cleared account login failures after a successful login: key={}", key);
            }
        } catch (RuntimeException ex) {
            LOG.warn("Failed to clear account login attempts for key={}", key, ex);
        }
    }

    /** Failures that still count toward the current window (0 once it elapsed). */
    private static int withinWindow(AccountLoginAttempt attempt, OffsetDateTime now) {
        if (attempt.getAttemptCount() <= 0) {
            return 0;
        }
        OffsetDateTime lastAttemptAt = attempt.getLastAttemptAt();
        if (lastAttemptAt != null && !lastAttemptAt.isBefore(now.minus(WINDOW))) {
            return attempt.getAttemptCount();
        }
        return 0;
    }

    /** 15m, 30m, 1h, 2h, then 4h for every further lock. */
    private static Duration lockDuration(int lockCount) {
        long minutes = FIRST_LOCK.toMinutes() << Math.min(Math.max(lockCount - 1, 0), 5);
        return Duration.ofMinutes(Math.min(minutes, MAX_LOCK.toMinutes()));
    }
}
