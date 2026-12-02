package com.mentorly.sessionrequest.dto;

import com.mentorly.common.dto.UserRefDto;
import com.mentorly.sessionrequest.SessionRequest;
import com.mentorly.sessionrequest.SessionRequestStatus;

import java.time.OffsetDateTime;

/**
 * Read model for a session request.
 *
 * <p>The entity used to be returned directly, with {@code @JsonIgnore} hiding
 * the learner/mentor associations — which also hid the participants the pages
 * need. This DTO exposes exactly the request fields plus public participant
 * references.
 */
public record SessionRequestDto(
        Long id,
        String message,
        String subject,
        String preferredDate,
        String preferredTime,
        Integer preferredDuration,
        String budget,
        String declineReason,
        SessionRequestStatus status,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        OffsetDateTime resolvedAt,
        Long sessionId,
        String replyMessage,
        UserRefDto mentor,
        UserRefDto learner) {

    public static SessionRequestDto from(SessionRequest request) {
        if (request == null) {
            return null;
        }
        return new SessionRequestDto(
                request.getId(),
                request.getMessage(),
                request.getSubject(),
                request.getPreferredDate(),
                request.getPreferredTime(),
                request.getPreferredDuration(),
                request.getBudget(),
                request.getDeclineReason(),
                request.getStatus(),
                request.getCreatedAt(),
                request.getUpdatedAt(),
                request.getResolvedAt(),
                request.getSessionId(),
                request.getReplyMessage(),
                UserRefDto.from(request.getMentor()),
                UserRefDto.from(request.getLearner()));
    }
}
