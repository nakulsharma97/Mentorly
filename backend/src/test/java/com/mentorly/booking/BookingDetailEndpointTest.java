package com.mentorly.booking;

import com.mentorly.booking.dto.BookingListItemResponse;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/v1/bookings/{id}} is what the SPA polls when it has a booking
 * but no payment id (the payment-intent call failed), so it must answer for the
 * learner, the mentor and admins — and 404 for everyone else so booking ids
 * cannot be enumerated.
 */
class BookingDetailEndpointTest {

    private BookingRepository bookingRepository;
    private BookingController controller;

    private final User learner = user(11L, UserRole.LEARNER, "Learner One");
    private final User mentor = user(20L, UserRole.MENTOR, "Mentor One");
    private final User stranger = user(99L, UserRole.LEARNER, "Stranger");
    private final User admin = user(1L, UserRole.ADMIN, "Admin");

    @BeforeEach
    void setUp() {
        bookingRepository = mock(BookingRepository.class);
        controller = new BookingController(
                bookingRepository,
                mock(EmailNotificationService.class),
                mock(BookingLifecycleService.class),
                mock(MeterRegistry.class),
                mock(ProfileCompletionGuard.class));
    }

    @Test
    void learnerReadsOwnBookingIncludingPaymentStatus() {
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking()));

        BookingListItemResponse response = controller.get(learner, 7L).data();

        assertEquals(7L, response.id());
        assertEquals(PaymentStatus.ESCROWED, response.paymentStatus());
        assertEquals(mentor.getId(), response.session().mentor().id());
    }

    @Test
    void mentorReadsBookingForTheirSession() {
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking()));

        assertEquals(7L, controller.get(mentor, 7L).data().id());
    }

    @Test
    void adminReadsAnyBooking() {
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking()));

        assertEquals(7L, controller.get(admin, 7L).data().id());
    }

    @Test
    void unrelatedUserGetsNotFound() {
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking()));

        assertThrows(ResourceNotFoundException.class, () -> controller.get(stranger, 7L));
    }

    @Test
    void missingBookingGetsNotFound() {
        when(bookingRepository.findById(7L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> controller.get(learner, 7L));
    }

    private Booking booking() {
        SkillSession session = new SkillSession();
        session.setId(3L);
        session.setMentor(mentor);
        session.setTitle("Spring Boot");
        session.setPriceAmount(new BigDecimal("49.00"));

        Booking booking = new Booking();
        booking.setId(7L);
        booking.setSession(session);
        booking.setLearner(learner);
        booking.setPaymentStatus(PaymentStatus.ESCROWED);
        return booking;
    }

    private static User user(Long id, UserRole role, String name) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setFullName(name);
        return user;
    }
}
