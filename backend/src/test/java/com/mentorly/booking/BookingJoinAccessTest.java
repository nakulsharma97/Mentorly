package com.mentorly.booking;

import com.mentorly.payment.PaymentStatus;
import com.mentorly.session.SkillSession;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Escrow is the normal paid state (funds are held until completion); no flow
 * ever assigns {@code COMPLETED}. Requiring it made {@code canJoin} permanently
 * false, so access is now driven by the shared
 * {@link PaymentStatus#grantsSessionAccess()} rule, plus an explicit free-session
 * rule.
 */
class BookingJoinAccessTest {

    private Booking booking(PaymentStatus status, String price) {
        SkillSession session = new SkillSession();
        session.setId(10L);
        session.setPriceAmount(new BigDecimal(price));
        Booking booking = new Booking();
        booking.setId(1L);
        booking.setSession(session);
        booking.setApprovedByAdmin(true);
        booking.setPaymentStatus(status);
        return booking;
    }

    @Test
    void escrowedBookingCanJoin() {
        assertTrue(booking(PaymentStatus.ESCROWED, "100.00").isApprovedForJoin());
        assertTrue(booking(PaymentStatus.ESCROWED, "100.00").hasPaidAccess());
    }

    @Test
    void releasedAndCompletedBookingsCanJoin() {
        assertTrue(booking(PaymentStatus.RELEASED, "100.00").isApprovedForJoin());
        assertTrue(booking(PaymentStatus.COMPLETED, "100.00").isApprovedForJoin());
    }

    @Test
    void unpaidStatusesCannotJoin() {
        for (PaymentStatus status : new PaymentStatus[] {
                PaymentStatus.PENDING, PaymentStatus.INITIATED,
                PaymentStatus.FAILED, PaymentStatus.REFUNDED }) {
            assertFalse(booking(status, "100.00").isApprovedForJoin(),
                    status + " must not grant access to a paid session");
        }
    }

    @Test
    void legacyNullPaymentStatusCannotJoinAPaidSession() {
        assertFalse(booking(null, "100.00").isApprovedForJoin());
    }

    @Test
    void freeSessionWithoutPaymentCanJoin() {
        assertTrue(booking(null, "0.00").isApprovedForJoin());
        assertTrue(booking(PaymentStatus.PENDING, "0.00").isApprovedForJoin());
    }

    @Test
    void adminApprovalStillRequired() {
        Booking notApproved = booking(PaymentStatus.ESCROWED, "100.00");
        notApproved.setApprovedByAdmin(false);

        assertFalse(notApproved.isApprovedForJoin());
    }
}
