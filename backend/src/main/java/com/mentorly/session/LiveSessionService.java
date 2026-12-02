package com.mentorly.session;

import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingRepository;
import com.mentorly.booking.BookingStatus;
import com.mentorly.common.exception.UnauthorizedException;
import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.common.exception.BadRequestException;
import com.mentorly.meeting.google.GoogleCalendarMeetingProvider;
import com.mentorly.meeting.provider.MeetingProviderException;
import com.mentorly.session.dto.CreateLiveSessionRequest;
import com.mentorly.session.dto.LiveSessionResponse;
import com.mentorly.session.dto.SecureJoinSessionResponse;
import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Service for managing live sessions with Google Meet integration.
 * Handles automatic meeting creation, updates, and cancellations.
 */
/**
 * Service implementing live session business logic.
 */
@Slf4j
@Service
@Transactional
@RequiredArgsConstructor
public class LiveSessionService {

    private final SessionRepository sessionRepository;
    private final BookingRepository bookingRepository;
    private final GoogleCalendarMeetingProvider meetingProvider;

    private static final int JOIN_WINDOW_BEFORE_MINUTES = 10;

    /**
     * Creates a new live session with automatic Google Meet link generation.
     *
     * @param request the session creation request
     * @param mentor  the mentor creating the session
     * @return the created session response
     * @throws MeetingProviderException if Google Meet creation fails
     */
    public LiveSessionResponse createLiveSession(CreateLiveSessionRequest request, User mentor)
            throws MeetingProviderException {

        // Validate request
        validateSessionRequest(request);

        // Create the session entity
        SkillSession session = new SkillSession();
        session.setMentor(mentor);
        session.setTitle(request.getTitle());
        session.setDescription(request.getDescription());
        // Live sessions are bookable 1:1 sessions → PUBLIC visibility class.
        session.setSessionType(SessionType.PUBLIC);
        session.setStartTime(request.getStartTime());
        session.setEndTime(request.getEndTime());
        session.setPriceAmount(request.getPriceAmount());
        session.setMaxParticipants(request.getMaxParticipants() != null ? request.getMaxParticipants() : 1);
        session.setCancellationWindowHours(
                request.getCancellationWindowHours() != null ? request.getCancellationWindowHours() : 24);
        session.setRescheduleWindowHours(
                request.getRescheduleWindowHours() != null ? request.getRescheduleWindowHours() : 12);
        session.setMeetingProvider(MeetingProvider.GOOGLE_CALENDAR);
        session.setLiveSessionStatus(LiveSessionStatus.SCHEDULED);
        session.setCreatedBy(mentor);
        session.setCreatedAt(OffsetDateTime.now());
        session.setUpdatedAt(OffsetDateTime.now());

        // Save session first to get an ID
        session = sessionRepository.save(session);

        // Generate the Google Meet link. A missing/expired Google connection (or
        // a transient API error) must never block scheduling: the session is kept
        // with meetingLink = null and surfaces meetingLinkPending = true so the
        // mentor can retry once the calendar is connected.
        try {
            String meetingLink = meetingProvider.createMeeting(session);
            session.setMeetingLink(meetingLink);
            log.info("Live session created with automatic Google Meet link. Session ID: {}", session.getId());
        } catch (MeetingProviderException e) {
            log.warn("Google Meet link could not be created for session {} ({}: {}). "
                            + "Session kept with a pending link.",
                    session.getId(), e.getErrorCode(), e.getMessage());
        }

        session = sessionRepository.save(session);
        return mapToResponse(session);
    }

    /**
     * Retrieves a session by ID for admin or mentor.
     * Does NOT expose the meeting link in the response.
     *
     * @param sessionId the session ID
     * @return the session response (without meeting link)
     */
    public LiveSessionResponse getSession(Long sessionId) {
        SkillSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Session not found"));
        return mapToResponse(session);
    }

    /**
     * Securely returns the meeting link after verifying authorization.
     * ONLY called after permission checks in the controller.
     *
     * @param sessionId the session ID
     * @param learnerId the learner attempting to join
     * @return the secure join response with meeting link
     */
    public SecureJoinSessionResponse getSecureJoinLink(Long sessionId, Long learnerId) {
        SkillSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Session not found"));

        // Verify the learner has an approved booking
        Booking booking = bookingRepository.findBySessionIdAndLearnerIdAndApprovedByAdminTrue(sessionId, learnerId)
                .orElseThrow(() -> new UnauthorizedException("You are not approved to join this session"));

        // Verify the booking is paid for. A paid session is normally ESCROWED (the
        // money is held until completion), so requiring COMPLETED denied every
        // learner; free sessions need no payment at all. Null-safe for legacy rows.
        if (!booking.hasPaidAccess()) {
            throw new UnauthorizedException("Payment not completed for this session");
        }

        // Check join window
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime joinWindowStart = session.getStartTime().minusMinutes(JOIN_WINDOW_BEFORE_MINUTES);
        boolean withinJoinWindow = !now.isBefore(joinWindowStart) && !now.isAfter(session.getEndTime());

        if (!withinJoinWindow) {
            long minutesUntilStart = java.time.temporal.ChronoUnit.MINUTES.between(now, session.getStartTime());
            return SecureJoinSessionResponse.builder()
                    .sessionId(sessionId)
                    .sessionTitle(session.getTitle())
                    .allowed(false)
                    .withinJoinWindow(false)
                    .minutesUntilStart(minutesUntilStart)
                    .minutesUntilEnd(java.time.temporal.ChronoUnit.MINUTES.between(now, session.getEndTime()))
                    .message("Join window not yet open. You can join from "
                            + JOIN_WINDOW_BEFORE_MINUTES + " minutes before the session starts.")
                    .build();
        }

        // Session must be active
        if (!session.getLiveSessionStatus().isActive()) {
            return SecureJoinSessionResponse.builder()
                    .sessionId(sessionId)
                    .sessionTitle(session.getTitle())
                    .allowed(false)
                    .message("This session is no longer available to join.")
                    .build();
        }

        // All checks passed - return the meeting link
        booking.setJoinedAt(OffsetDateTime.now());
        // Record the lightweight join-link-request signal for the dual-confirmation flow.
        // Only set once — don't overwrite on repeat requests.
        if (booking.getLearnerJoinLinkRequestedAt() == null) {
            booking.setLearnerJoinLinkRequestedAt(OffsetDateTime.now());
        }
        bookingRepository.save(booking);

        // Transition SCHEDULED → LIVE when the first participant requests the join link.
        if (session.getLiveSessionStatus() == LiveSessionStatus.SCHEDULED) {
            session.setLiveSessionStatus(LiveSessionStatus.LIVE);
            sessionRepository.save(session);
        }

        log.info("Learner {} approved to join session {}. Meeting link provided.", learnerId, sessionId);

        return SecureJoinSessionResponse.builder()
                .sessionId(sessionId)
                .sessionTitle(session.getTitle())
                .meetingLink(session.getMeetingLink())
                .allowed(true)
                .withinJoinWindow(true)
                .minutesUntilEnd(java.time.temporal.ChronoUnit.MINUTES.between(now, session.getEndTime()))
                .message("You are approved to join this session.")
                .build();
    }

    /**
     * Updates a live session and automatically updates the Google Meet event.
     *
     * @param sessionId the session ID
     * @param request   the update request
     * @param mentor    the mentor making the update
     * @return the updated session response
     */
    public LiveSessionResponse updateLiveSession(Long sessionId, CreateLiveSessionRequest request, User mentor)
            throws MeetingProviderException {

        SkillSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Session not found"));

        // Verify ownership
        if (!session.getMentor().getId().equals(mentor.getId())) {
            throw new UnauthorizedException("You can only edit your own sessions");
        }

        // Check if session has already started
        if (session.getStartTime().isBefore(OffsetDateTime.now())) {
            throw new BadRequestException("Cannot edit a session that has already started");
        }

        // Update session details
        session.setTitle(request.getTitle());
        session.setDescription(request.getDescription());
        session.setStartTime(request.getStartTime());
        session.setEndTime(request.getEndTime());
        session.setPriceAmount(request.getPriceAmount());
        session.setMaxParticipants(request.getMaxParticipants());
        session.setUpdatedAt(OffsetDateTime.now());

        // Update the Google Meet event. A calendar outage must not roll back the
        // mentor's edits — the session data is still saved and the event can be
        // re-synced later.
        if (session.getCalendarEventId() != null) {
            try {
                meetingProvider.updateMeeting(session, session.getMeetingId());
            } catch (MeetingProviderException e) {
                log.warn("Google Meet event update failed for session {} ({}: {}). "
                                + "Continuing with the session update.",
                        sessionId, e.getErrorCode(), e.getMessage());
            }
        }

        session = sessionRepository.save(session);
        log.info("Live session updated. Session ID: {}", sessionId);

        return mapToResponse(session);
    }

    /**
     * Cancels a live session and automatically deletes the Google Meet event.
     *
     * @param sessionId the session ID
     * @param mentor    the mentor cancelling the session
     */
    public void cancelLiveSession(Long sessionId, User mentor) throws MeetingProviderException {
        SkillSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Session not found"));

        // Verify ownership
        if (!session.getMentor().getId().equals(mentor.getId())) {
            throw new UnauthorizedException("You can only cancel your own sessions");
        }

        // Delete the Google Calendar event. If Google is unavailable the local
        // cancellation still proceeds — the orphaned event is preferable to a
        // session the mentor cannot cancel.
        if (session.getCalendarEventId() != null) {
            try {
                meetingProvider.deleteMeeting(session.getCalendarEventId());
            } catch (MeetingProviderException e) {
                log.warn("Google Meet event delete failed for session {} ({}: {}). "
                                + "Continuing with the local cancellation.",
                        sessionId, e.getErrorCode(), e.getMessage());
            }
        }

        // Update session status
        session.setLiveSessionStatus(LiveSessionStatus.CANCELLED);
        session.setUpdatedAt(OffsetDateTime.now());
        sessionRepository.save(session);

        // Mark all bookings as cancelled
        List<Booking> bookings = bookingRepository.findBySessionMentorId(mentor.getId());
        bookings.stream()
                .filter(b -> b.getSession().getId().equals(sessionId))
                .forEach(b -> {
                    b.setBookingStatus(BookingStatus.CANCELLED);
                    bookingRepository.save(b);
                });

        log.info("Live session cancelled. Session ID: {}", sessionId);
    }

    /**
     * Lists all upcoming sessions for a mentor.
     *
     * @param mentorId the mentor ID
     * @return list of session responses
     */
    public List<LiveSessionResponse> getUpcomingSessions(Long mentorId) {
        return getUpcomingSessions(mentorId, 0, 50);
    }

    /** Paged upcoming sessions — the controller exposes page/size. */
    public List<LiveSessionResponse> getUpcomingSessions(Long mentorId, int page, int size) {
        OffsetDateTime now = OffsetDateTime.now();
        org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(
                Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        List<SkillSession> sessions = sessionRepository
                .findByMentorIdAndStartTimeAfterOrderByStartTimeAsc(mentorId, now, pageable);
        return sessions.stream().map(this::mapToResponse).collect(Collectors.toList());
    }

    // Helper methods

    private void validateSessionRequest(CreateLiveSessionRequest request) {
        if (request.getStartTime() == null || request.getEndTime() == null) {
            throw new BadRequestException("Start and end times are required");
        }

        if (!request.getStartTime().isBefore(request.getEndTime())) {
            throw new BadRequestException("End time must be after start time");
        }

        if (request.getStartTime().isBefore(OffsetDateTime.now())) {
            throw new BadRequestException("Session cannot start in the past");
        }

        if (request.getTitle() == null || request.getTitle().isBlank()) {
            throw new BadRequestException("Session title is required");
        }

        if (request.getPriceAmount() == null) {
            throw new BadRequestException("Price amount is required");
        }
    }

    private LiveSessionResponse mapToResponse(SkillSession session) {
        long approvedCount = bookingRepository.countBySessionIdAndApprovedByAdminTrue(session.getId());
        long rejectedCount = bookingRepository
                .countBySessionIdAndBookingStatus(session.getId(), BookingStatus.REJECTED);
        long pendingCount = bookingRepository.countPendingNotApprovedBySessionId(
                session.getId(), BookingStatus.PENDING);

        return LiveSessionResponse.builder()
                .id(session.getId())
                .mentorId(session.getMentor().getId())
                .mentorName(session.getMentor().getFullName())
                .title(session.getTitle())
                .description(session.getDescription())
                .sessionType(session.getSessionType() != null ? session.getSessionType().name() : null)
                .startTime(session.getStartTime())
                .endTime(session.getEndTime())
                .priceAmount(session.getPriceAmount())
                .maxParticipants(session.getMaxParticipants())
                .currentParticipants((int) approvedCount)
                .cancellationWindowHours(session.getCancellationWindowHours())
                .rescheduleWindowHours(session.getRescheduleWindowHours())
                .status(session.getLiveSessionStatus())
                .meetingProvider(session.getMeetingProvider())
                .meetingGenerated(session.isMeetingGenerated())
                .meetingLinkPending(session.getLiveSessionStatus() != LiveSessionStatus.CANCELLED
                        && !session.isMeetingGenerated())
                .approvedCount((int) approvedCount)
                .rejectedCount((int) rejectedCount)
                .pendingCount((int) pendingCount)
                .createdAt(session.getCreatedAt())
                .updatedAt(session.getUpdatedAt())
                .build();
    }
}
