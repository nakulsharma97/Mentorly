package com.mentorly.session;

import com.mentorly.booking.BookingRepository;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A mentor withdrawing or retiming an availability slot used to leave the
 * sessions that slot generated live and bookable. Retiring them must never
 * touch a session someone has booked.
 */
class SessionAutoCreationSlotCleanupTest {

    private static final int MONDAY = 1;
    private static final String WINDOW_START = "09:00";
    private static final String WINDOW_END = "10:00";
    private static final String ZONE = "UTC";

    private SessionRepository sessionRepository;
    private BookingRepository bookingRepository;
    private SessionAutoCreationService service;

    private final User mentor = mentor();

    @BeforeEach
    void setUp() {
        sessionRepository = mock(SessionRepository.class);
        bookingRepository = mock(BookingRepository.class);
        service = new SessionAutoCreationService(sessionRepository, bookingRepository);
    }

    @Test
    void unbookedSessionInTheWithdrawnWindowIsCancelled() {
        SkillSession session = session(LocalTime.of(9, 0), LocalTime.of(10, 0));
        when(sessionRepository.findByMentorIdAndStartTimeAfterOrderByStartTimeAsc(any(), any()))
                .thenReturn(List.of(session));
        when(bookingRepository.findBySessionId(7L)).thenReturn(List.of());

        int retired = service.cancelSessionsForWindow(mentor, MONDAY, WINDOW_START, WINDOW_END, ZONE);

        assertEquals(1, retired);
        assertEquals(SessionStatus.CANCELLED, session.getStatus());
        verify(sessionRepository).save(session);
    }

    @Test
    void bookedSessionIsKept() {
        SkillSession session = session(LocalTime.of(9, 0), LocalTime.of(10, 0));
        when(sessionRepository.findByMentorIdAndStartTimeAfterOrderByStartTimeAsc(any(), any()))
                .thenReturn(List.of(session));
        when(bookingRepository.findBySessionId(7L)).thenReturn(List.of(mock(com.mentorly.booking.Booking.class)));

        int retired = service.cancelSessionsForWindow(mentor, MONDAY, WINDOW_START, WINDOW_END, ZONE);

        assertEquals(0, retired);
        assertEquals(SessionStatus.PENDING, session.getStatus());
        verify(sessionRepository, never()).save(any(SkillSession.class));
    }

    @Test
    void sessionOutsideTheWindowIsUntouched() {
        SkillSession session = session(LocalTime.of(14, 0), LocalTime.of(15, 0));
        when(sessionRepository.findByMentorIdAndStartTimeAfterOrderByStartTimeAsc(any(), any()))
                .thenReturn(List.of(session));

        int retired = service.cancelSessionsForWindow(mentor, MONDAY, WINDOW_START, WINDOW_END, ZONE);

        assertEquals(0, retired);
        assertEquals(SessionStatus.PENDING, session.getStatus());
    }

    @Test
    void malformedWindowIsIgnoredInsteadOfFailingTheRequest() {
        assertEquals(0, service.cancelSessionsForWindow(mentor, MONDAY, "9am", WINDOW_END, ZONE));
        verify(sessionRepository, never()).save(any(SkillSession.class));
    }

    private SkillSession session(LocalTime start, LocalTime end) {
        OffsetDateTime startTime = LocalDate.now(ZoneOffset.UTC)
                .with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                .atTime(start)
                .atZone(ZoneOffset.UTC)
                .toOffsetDateTime();
        OffsetDateTime endTime = LocalDate.now(ZoneOffset.UTC)
                .with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                .atTime(end)
                .atZone(ZoneOffset.UTC)
                .toOffsetDateTime();

        SkillSession session = new SkillSession();
        session.setId(7L);
        session.setMentor(mentor);
        session.setStartTime(startTime);
        session.setEndTime(endTime);
        session.setStatus(SessionStatus.PENDING);
        return session;
    }

    private static User mentor() {
        User user = new User();
        user.setId(20L);
        user.setRole(UserRole.MENTOR);
        user.setFullName("Mentor One");
        return user;
    }
}
