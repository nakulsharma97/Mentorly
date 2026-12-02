package com.mentorly.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.certification.CertificationService;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.notification.NotificationService;
import com.mentorly.payment.PaymentRepository;
import com.mentorly.payment.PaymentService;
import com.mentorly.session.SessionRepository;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import com.mentorly.wallet.WalletService;
import com.mentorly.waitlist.SessionWaitlistRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Guard that runs in the default (H2) build: every state-changing entry point of
 * {@link BookingLifecycleService} must load the booking through
 * {@link BookingRepository#findByIdWithLock}, never through the unlocked {@code findById}.
 *
 * <p>The repository is stubbed to return nothing, so the method stops right after the load. That
 * makes the assertions about <em>how</em> the booking was fetched, not about the transition, and
 * keeps the test cheap. Reverting one call site to {@code findById} fails here.
 */
@ExtendWith(MockitoExtension.class)
class BookingLifecycleLockingTest {

    private static final long BOOKING_ID = 42L;

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentService paymentService;

    @Mock
    private CertificationService certificationService;

    @Mock
    private SessionWaitlistRepository sessionWaitlistRepository;

    @Mock
    private NotificationService notificationService;

    @Mock
    private EmailNotificationService emailNotificationService;

    @Mock
    private WalletService walletService;

    @Mock
    private SessionRepository sessionRepository;

    @Mock
    private BookingIdempotencyKeyRepository bookingIdempotencyKeyRepository;

    @Mock
    private MeterRegistry meterRegistry;

    @InjectMocks
    private BookingLifecycleService bookingLifecycleService;

    @BeforeEach
    void lockingLoadFindsNothing() {
        when(bookingRepository.findByIdWithLock(BOOKING_ID)).thenReturn(Optional.empty());
    }

    @Test
    void confirmBookingLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.confirmBooking(BOOKING_ID, user(2L, UserRole.MENTOR)));
    }

    @Test
    void startBookingLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.startBooking(BOOKING_ID, user(1L, UserRole.LEARNER)));
    }

    @Test
    void completeBookingLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.completeBooking(BOOKING_ID, user(4L, UserRole.ADMIN)));
    }

    @Test
    void cancelBookingLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.cancelBooking(BOOKING_ID, user(1L, UserRole.LEARNER)));
    }

    @Test
    void acceptBookingLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.acceptBooking(BOOKING_ID, user(2L, UserRole.MENTOR)));
    }

    @Test
    void recordMentorJoinLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.recordMentorJoin(BOOKING_ID, user(2L, UserRole.MENTOR)));
    }

    @Test
    void confirmSessionCompletionLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.confirmSessionCompletion(BOOKING_ID,
                user(1L, UserRole.LEARNER)));
    }

    @Test
    void disputeSessionCompletionLoadsTheBookingWithALock() {
        assertLockedLoad(() -> bookingLifecycleService.disputeSessionCompletion(BOOKING_ID,
                user(1L, UserRole.LEARNER), "Session did not happen as agreed"));
    }

    private void assertLockedLoad(Executable call) {
        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class, call);
        assertEquals("Booking not found", ex.getMessage());
        verify(bookingRepository).findByIdWithLock(BOOKING_ID);
        verify(bookingRepository, never()).findById(anyLong());
    }

    private User user(Long id, UserRole role) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setEmail("user" + id + "@test.com");
        return user;
    }
}
