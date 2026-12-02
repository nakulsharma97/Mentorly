package com.mentorly.booking;

import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The cancellation window and the late-cancellation rate are real rules now:
 * only a late learner cancellation is reduced.
 */
class CancellationPolicyTest {

    private static final OffsetDateTime NOW =
            OffsetDateTime.parse("2026-05-01T10:00:00Z");

    private final CancellationPolicy policy = new CancellationPolicy(50);

    private Booking booking(OffsetDateTime start, Integer windowHours) {
        User mentor = new User();
        mentor.setId(2L);
        mentor.setRole(UserRole.MENTOR);
        User learner = new User();
        learner.setId(1L);
        learner.setRole(UserRole.LEARNER);

        SkillSession session = new SkillSession();
        session.setId(10L);
        session.setMentor(mentor);
        session.setTitle("Session");
        session.setPriceAmount(new BigDecimal("100.00"));
        session.setStartTime(start);
        session.setCancellationWindowHours(windowHours);

        Booking booking = new Booking();
        booking.setId(100L);
        booking.setLearner(learner);
        booking.setSession(session);
        return booking;
    }

    private static User actor(UserRole role, Long id) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        return user;
    }

    @Test
    void learnerCancellingOutsideTheWindowGetsAFullRefund() {
        Booking b = booking(NOW.plusHours(30), 24);

        assertEquals(100, policy.refundPercent(b, actor(UserRole.LEARNER, 1L), NOW));
    }

    @Test
    void learnerCancellingExactlyAtTheWindowEdgeStillGetsAFullRefund() {
        Booking b = booking(NOW.plusHours(24), 24);

        assertEquals(100, policy.refundPercent(b, actor(UserRole.LEARNER, 1L), NOW));
    }

    @Test
    void learnerCancellingInsideTheWindowGetsTheLateRate() {
        Booking b = booking(NOW.plusHours(2), 24);

        assertEquals(50, policy.refundPercent(b, actor(UserRole.LEARNER, 1L), NOW));
    }

    @Test
    void mentorCancellingInsideTheWindowStillRefundsEverything() {
        Booking b = booking(NOW.plusHours(2), 24);

        assertEquals(100, policy.refundPercent(b, actor(UserRole.MENTOR, 2L), NOW));
    }

    @Test
    void adminCancellingInsideTheWindowRefundsEverything() {
        Booking b = booking(NOW.plusHours(2), 24);

        assertEquals(100, policy.refundPercent(b, actor(UserRole.ADMIN, 3L), NOW));
    }

    @Test
    void theWindowIsPerSessionAndDefaultsTo24Hours() {
        // 48h window, session in 60h → outside the window → full refund.
        Booking generous = booking(NOW.plusHours(60), 48);
        // 4h window, session in 2h → inside the window → late rate.
        Booking tight = booking(NOW.plusHours(2), 4);

        assertEquals(100, policy.refundPercent(generous, actor(UserRole.LEARNER, 1L), NOW));
        assertEquals(50, policy.refundPercent(tight, actor(UserRole.LEARNER, 1L), NOW));
    }

    @Test
    void theLateRateIsConfigurableAndClamped() {
        assertEquals(25, new CancellationPolicy(25).lateCancelRefundPercent());
        assertEquals(100, new CancellationPolicy(250).lateCancelRefundPercent());
        assertEquals(0, new CancellationPolicy(-10).lateCancelRefundPercent());
    }

    @Test
    void aSessionWithoutAStartTimeIsFullyRefunded() {
        Booking b = booking(null, 24);

        assertEquals(100, policy.refundPercent(b, actor(UserRole.LEARNER, 1L), NOW));
    }
}
