package com.mentorly.booking;

import com.mentorly.booking.dto.BookingListItemResponse;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.common.exception.UnauthorizedException;
import com.mentorly.notification.EmailNotificationService;
import com.mentorly.session.SessionType;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Focused tests for {@link BookingController}.
 *
 * <p>The controller now owns only the HTTP boundary — profile gate, idempotency
 * logging, role-based list routing and DTO mapping — while every state
 * transition lives in {@link BookingLifecycleService} (covered by
 * {@code BookingLifecycleServiceTest}). This suite pins that boundary, which is
 * where the parked suite drifted after the refactor.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BookingControllerServiceTest {

    @Mock
    private BookingRepository bookingRepository;
    @Mock
    private EmailNotificationService emailService;
    @Mock
    private BookingLifecycleService bookingLifecycleService;
    @Mock
    private MeterRegistry meterRegistry;
    @Mock
    private ProfileCompletionGuard profileCompletionGuard;

    @InjectMocks
    private BookingController bookingController;

    private User learner;
    private User mentor;
    private SkillSession session;

    @BeforeEach
    void setUp() {
        Counter counter = org.mockito.Mockito.mock(Counter.class);
        when(meterRegistry.counter(anyString(), any(String[].class))).thenReturn(counter);

        learner = user(10L, UserRole.LEARNER, "Learner One", "learner@example.com");
        mentor = user(20L, UserRole.MENTOR, "Mentor One", "mentor@example.com");

        session = new SkillSession();
        session.setId(100L);
        session.setMentor(mentor);
        session.setTitle("Intro to Kotlin");
        session.setDescription("Session");
        session.setSessionType(SessionType.PUBLIC);
        session.setStartTime(OffsetDateTime.now().plusDays(2));
        session.setEndTime(OffsetDateTime.now().plusDays(2).plusHours(1));
        session.setPriceAmount(new BigDecimal("500.00"));
        session.setMaxParticipants(1);
    }

    private static User user(Long id, UserRole role, String name, String email) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setFullName(name);
        user.setEmail(email);
        user.setUsername(name.toLowerCase().replace(' ', '.'));
        user.setEnabled(true);
        user.setProfileCompleted(true);
        user.setCreatedAt(OffsetDateTime.now());
        return user;
    }

    private Booking booking(BookingStatus status) {
        Booking booking = new Booking();
        booking.setId(500L);
        booking.setSession(session);
        booking.setLearner(learner);
        booking.setBookingStatus(status);
        booking.setCreatedAt(OffsetDateTime.now());
        return booking;
    }

    // ── list ─────────────────────────────────────────────

    @Test
    void listForLearnerUsesTheLearnerQueryAndHidesMentorContact() {
        when(bookingRepository.findByLearnerIdOrderByCreatedAtDesc(eq(10L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(booking(BookingStatus.CONFIRMED))));

        var response = bookingController.list(learner, 0, 20);

        assertEquals("Bookings fetched", response.message());
        assertEquals(1, response.data().getTotalElements());
        BookingListItemResponse item = response.data().getContent().get(0);
        assertEquals(500L, item.id());
        assertNull(item.learner().email(), "a learner viewing their own booking sees no contact columns");
        verify(bookingRepository).findByLearnerIdOrderByCreatedAtDesc(eq(10L), any(Pageable.class));
        verify(bookingRepository, never()).findBySessionMentorId(anyLong(), any(Pageable.class));
    }

    @Test
    void listForMentorUsesTheMentorQuery() {
        when(bookingRepository.findBySessionMentorId(eq(20L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(booking(BookingStatus.CONFIRMED))));

        var response = bookingController.list(mentor, 0, 20);

        assertEquals(1, response.data().getTotalElements());
        assertEquals("learner@example.com",
                response.data().getContent().get(0).learner().email(),
                "the mentor UI shows the learner's email");
        verify(bookingRepository).findBySessionMentorId(eq(20L), any(Pageable.class));
    }

    @Test
    void listCapsTheRequestedPageSize() {
        when(bookingRepository.findByLearnerIdOrderByCreatedAtDesc(eq(10L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        bookingController.list(learner, 0, 5_000);

        verify(bookingRepository).findByLearnerIdOrderByCreatedAtDesc(eq(10L),
                org.mockito.ArgumentMatchers.argThat(pageable -> pageable.getPageSize() == 100));
    }

    // ── create ───────────────────────────────────────────

    @Test
    void createDelegatesToTheLifecycleService() {
        when(bookingLifecycleService.createBooking(eq(learner), eq("key-12345678"), any(BookingRequest.class)))
                .thenReturn(booking(BookingStatus.PENDING));

        var response = bookingController.create(learner, "key-12345678", new BookingRequest(100L));

        assertEquals("Booking created", response.message());
        assertEquals(500L, response.data().id());
        verify(profileCompletionGuard).requireProfileCompleted(eq(learner), anyString());
        verify(bookingLifecycleService).createBooking(eq(learner), eq("key-12345678"), any(BookingRequest.class));
    }

    @Test
    void createPropagatesLifecycleFailures() {
        when(bookingLifecycleService.createBooking(any(User.class), anyString(), any(BookingRequest.class)))
                .thenThrow(new IllegalArgumentException("You already have an active booking for this session"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> bookingController.create(learner, "key-12345678", new BookingRequest(100L)));

        assertEquals("You already have an active booking for this session", error.getMessage());
    }

    @Test
    void createIsBlockedUntilTheProfileIsCompleted() {
        doThrow(new UnauthorizedException("Please complete your profile before booking sessions."))
                .when(profileCompletionGuard).requireProfileCompleted(eq(learner), anyString());

        assertThrows(UnauthorizedException.class,
                () -> bookingController.create(learner, "key-12345678", new BookingRequest(100L)));

        verify(bookingLifecycleService, never())
                .createBooking(any(User.class), anyString(), any(BookingRequest.class));
    }

    // ── transitions ──────────────────────────────────────

    @Test
    void confirmDelegatesToTheLifecycleService() {
        when(bookingLifecycleService.confirmBooking(500L, learner))
                .thenReturn(booking(BookingStatus.CONFIRMED));

        var response = bookingController.confirmBooking(learner, 500L);

        assertEquals("Booking confirmed", response.message());
        assertEquals(BookingStatus.CONFIRMED, response.data().bookingStatus());
    }

    @Test
    void startDelegatesToTheLifecycleService() {
        when(bookingLifecycleService.startBooking(500L, learner))
                .thenReturn(booking(BookingStatus.IN_PROGRESS));

        var response = bookingController.startBooking(learner, 500L);

        assertEquals("Booking started", response.message());
        assertEquals(BookingStatus.IN_PROGRESS, response.data().bookingStatus());
    }

    @Test
    void cancelDelegatesToTheLifecycleService() {
        when(bookingLifecycleService.cancelBooking(500L, learner))
                .thenReturn(booking(BookingStatus.CANCELLED));

        var response = bookingController.cancelBooking(learner, 500L);

        assertEquals("Booking cancelled", response.message());
        assertEquals(BookingStatus.CANCELLED, response.data().bookingStatus());
    }

    @Test
    void updateStatusPassesTheEmailServiceThrough() {
        when(bookingLifecycleService.handleStatusUpdate(500L, learner, BookingStatus.CANCELLED, emailService))
                .thenReturn(booking(BookingStatus.CANCELLED));

        var response = bookingController.updateStatus(learner, 500L,
                new StatusUpdateRequest(BookingStatus.CANCELLED));

        assertEquals("Status updated", response.message());
        verify(bookingLifecycleService)
                .handleStatusUpdate(500L, learner, BookingStatus.CANCELLED, emailService);
    }

    @Test
    void completeSendsTheCompletionEmailOnlyWhenTheBookingCompleted() {
        when(bookingLifecycleService.completeBooking(500L, learner))
                .thenReturn(booking(BookingStatus.COMPLETED));

        var response = bookingController.completeBooking(learner, 500L);

        assertEquals("Booking completed", response.message());
        verify(emailService).sendBookingCompleted(learner, mentor, session);
    }

    @Test
    void completeDoesNotSendTheEmailWhenCompletionIsOnlyRecorded() {
        when(bookingLifecycleService.completeBooking(500L, learner))
                .thenReturn(booking(BookingStatus.CONFIRMED));

        var response = bookingController.completeBooking(learner, 500L);

        assertEquals("Completion recorded", response.message());
        verify(emailService, never()).sendBookingCompleted(any(), any(), any());
    }
}
