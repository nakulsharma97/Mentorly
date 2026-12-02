package com.mentorly.booking;

import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * The one place that decides how much of a booking is refunded on cancellation.
 *
 * <p>Rules:
 * <ul>
 *   <li>Mentor-initiated (or admin-initiated) cancellation — always 100%: the
 *       learner did nothing wrong.</li>
 *   <li>Learner-initiated at least {@code cancellationWindowHours} before the
 *       session starts — 100%.</li>
 *   <li>Learner-initiated inside that window — the late-cancellation rate
 *       ({@code app.booking.late-cancel-refund-percent}, default 50%). The
 *       mentor keeps the rest, minus the platform fee, as compensation for the
 *       slot they held.</li>
 * </ul>
 *
 * <p>{@code cancellationWindowHours} was previously stored and displayed but
 * never enforced; it is now the actual cutoff.
 */
@Component
public class CancellationPolicy {

    public static final int DEFAULT_WINDOW_HOURS = 24;
    public static final int DEFAULT_LATE_REFUND_PERCENT = 50;

    private final int lateCancelRefundPercent;

    public CancellationPolicy(
            @Value("${app.booking.late-cancel-refund-percent:50}") int lateCancelRefundPercent) {
        // Clamp: a misconfigured value must never refund more than 100% or less than 0%.
        this.lateCancelRefundPercent = Math.max(0, Math.min(100, lateCancelRefundPercent));
    }

    /** Refund percentage applied to a cancellation happening at {@code now}. */
    public int refundPercent(Booking booking, User actor, OffsetDateTime now) {
        if (booking == null || booking.getSession() == null) {
            return 100;
        }
        if (actor != null && (actor.getRole() == UserRole.ADMIN
                || actor.getRole() == UserRole.MENTOR)) {
            // A mentor can only cancel their own session (enforced by the caller),
            // and an admin acting on a dispute is not penalising the learner.
            return 100;
        }

        OffsetDateTime startTime = booking.getSession().getStartTime();
        if (startTime == null) {
            return 100;
        }
        Integer configuredWindow = booking.getSession().getCancellationWindowHours();
        int windowHours = configuredWindow == null ? DEFAULT_WINDOW_HOURS : configuredWindow;

        OffsetDateTime cutoff = startTime.minusHours(windowHours);
        if (!now.isAfter(cutoff)) {
            return 100;
        }
        return lateCancelRefundPercent;
    }

    public int lateCancelRefundPercent() {
        return lateCancelRefundPercent;
    }
}
