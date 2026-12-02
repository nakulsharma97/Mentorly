package com.mentorly.session.dto;

import com.mentorly.session.LiveSessionStatus;
import com.mentorly.session.MeetingProvider;
import com.mentorly.session.SessionStatus;
import com.mentorly.session.SessionType;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Public API shape for a session.
 *
 * <p>{@code SkillSession} used to be serialized directly, which exposed
 * {@code meetingLink} to every authenticated user — anyone could read a paid
 * session's Google Meet URL without booking it. The link is therefore only
 * populated when {@link com.mentorly.session.SessionController} decided the
 * caller is entitled to it (the session's mentor, an admin, or the learner with
 * a paid booking); {@code hasMeetingLink} lets the UI hide the Join button
 * without revealing the URL.
 *
 * <p>Field names match what the frontend already reads. Nested users are
 * reduced to a summary — never the full {@code User} entity (email, phone,
 * wallet address, …).
 */
public record SessionResponse(
        Long id,
        PersonSummary mentor,
        String title,
        String description,
        SessionType sessionType,
        PersonSummary targetLearner,
        String bookedByLearnerName,
        Long bookedByLearnerId,
        String bookingState,
        OffsetDateTime startTime,
        OffsetDateTime endTime,
        BigDecimal priceAmount,
        String meetingLink,
        boolean hasMeetingLink,
        Integer cancellationWindowHours,
        Integer rescheduleWindowHours,
        Integer maxParticipants,
        SessionStatus status,
        MeetingProvider meetingProvider,
        String meetingId,
        String calendarEventId,
        LiveSessionStatus liveSessionStatus,
        List<String> sessionSkills,
        long durationMinutes,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        Long version) {

    /** Non-sensitive view of the people attached to a session. */
    public record PersonSummary(
            Long id,
            String fullName,
            String username,
            String profileImageUrl,
            String skills,
            String headline) {

        public static PersonSummary from(User user) {
            if (user == null) {
                return null;
            }
            return new PersonSummary(
                    user.getId(),
                    user.getFullName(),
                    user.getDisplayUsername(),
                    user.getProfileImageUrl(),
                    user.getSkills(),
                    user.getHeadline());
        }
    }

    /**
     * @param includeMeetingLink true only when the caller is entitled to join
     *                           (mentor, admin, or learner with a paid booking)
     */
    public static SessionResponse from(SkillSession session, boolean includeMeetingLink) {
        if (session == null) {
            return null;
        }
        boolean hasLink = session.getMeetingLink() != null && !session.getMeetingLink().isBlank();
        return new SessionResponse(
                session.getId(),
                PersonSummary.from(session.getMentor()),
                session.getTitle(),
                session.getDescription(),
                session.getSessionType(),
                PersonSummary.from(session.getTargetLearner()),
                session.getBookedByLearnerName(),
                session.getBookedByLearnerId(),
                session.getBookingState(),
                session.getStartTime(),
                session.getEndTime(),
                session.getPriceAmount(),
                includeMeetingLink && hasLink ? session.getMeetingLink() : null,
                hasLink,
                session.getCancellationWindowHours(),
                session.getRescheduleWindowHours(),
                session.getMaxParticipants(),
                session.getStatus(),
                session.getMeetingProvider(),
                session.getMeetingId(),
                session.getCalendarEventId(),
                session.getLiveSessionStatus(),
                session.getSessionSkills(),
                session.getDurationMinutes(),
                session.getCreatedAt(),
                session.getUpdatedAt(),
                session.getVersion());
    }
}
