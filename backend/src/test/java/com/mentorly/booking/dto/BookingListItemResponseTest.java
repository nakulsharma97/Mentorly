package com.mentorly.booking.dto;

import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingStatus;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The booking read model is now also used by the action endpoints (create,
 * accept, start, cancel, …), so its entitlement and contact rules apply there
 * too: an unpaid learner must never receive the paid session's meeting link.
 */
class BookingListItemResponseTest {

    private User mentor;
    private User learner;
    private User stranger;
    private Booking booking;

    @BeforeEach
    void setUp() {
        mentor = user(2L, UserRole.MENTOR, "mentor@example.com");
        learner = user(1L, UserRole.LEARNER, "learner@example.com");
        stranger = user(3L, UserRole.LEARNER, "stranger@example.com");

        SkillSession session = new SkillSession();
        session.setId(10L);
        session.setMentor(mentor);
        session.setTitle("Paid session");
        session.setPriceAmount(new BigDecimal("100.00"));
        session.setStartTime(OffsetDateTime.now().plusDays(2));
        session.setMeetingLink("https://meet.example.com/secret");

        booking = new Booking();
        booking.setId(500L);
        booking.setSession(session);
        booking.setLearner(learner);
        booking.setBookingStatus(BookingStatus.PENDING);
        booking.setPaymentStatus(PaymentStatus.PENDING);
    }

    private static User user(Long id, UserRole role, String email) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setEmail(email);
        user.setFullName(role.name() + " " + id);
        user.setUsername("user" + id);
        return user;
    }

    @Test
    void anUnpaidLearnerDoesNotGetTheMeetingLink() {
        BookingListItemResponse response = BookingListItemResponse.from(booking, learner);

        assertNull(response.session().meetingLink());
        assertEquals("Paid session", response.session().title());
        assertNotNull(response.session().mentor());
    }

    @Test
    void aPaidLearnerGetsTheMeetingLink() {
        booking.setPaymentStatus(PaymentStatus.ESCROWED);

        BookingListItemResponse response = BookingListItemResponse.from(booking, learner);

        assertEquals("https://meet.example.com/secret", response.session().meetingLink());
    }

    @Test
    void theMentorAndAnAdminAlwaysGetTheMeetingLink() {
        assertEquals("https://meet.example.com/secret",
                BookingListItemResponse.from(booking, mentor).session().meetingLink());

        User admin = user(9L, UserRole.ADMIN, "admin@example.com");
        assertEquals("https://meet.example.com/secret",
                BookingListItemResponse.from(booking, admin).session().meetingLink());
    }

    @Test
    void anUnrelatedLearnerGetsNoLink() {
        assertNull(BookingListItemResponse.from(booking, stranger).session().meetingLink());
    }

    @Test
    void learnerContactIsOnlyIncludedForMentorAndAdminViewers() {
        assertNull(BookingListItemResponse.from(booking, learner).learner().email());

        User admin = user(9L, UserRole.ADMIN, "admin@example.com");
        assertEquals("learner@example.com",
                BookingListItemResponse.from(booking, admin).learner().email());
        assertEquals("learner@example.com",
                BookingListItemResponse.from(booking, mentor).learner().email());
    }

    @Test
    void theCancellationRefundPercentIsPassedThrough() {
        booking.setCancellationRefundPercent(50);

        assertEquals(50, BookingListItemResponse.from(booking, learner)
                .cancellationRefundPercent());
    }
}
