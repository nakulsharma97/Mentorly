package com.mentorly.sessionrequest;

import com.mentorly.common.ApiResponse;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * REST controller exposing session request endpoints.
 */
@RestController
@RequestMapping("/api/v1/session-requests")
@RequiredArgsConstructor
public class SessionRequestController {

    /** Hard ceiling for `size` on this endpoint. */
    private static final int MAX_PAGE_SIZE = 100;

    private final SessionRequestService sessionRequestService;
    private final ProfileCompletionGuard profileCompletionGuard;

    /**
     * Learner sends a session request to a mentor.
     */
    @PostMapping
    public ApiResponse<com.mentorly.sessionrequest.dto.SessionRequestDto> create(
            @AuthenticationPrincipal User currentUser,
            @Valid @RequestBody CreateRequest req) {
        profileCompletionGuard.requireProfileCompleted(currentUser,
                "Please complete your profile before requesting sessions.");
        SessionRequest created = sessionRequestService.createRequest(
                currentUser, req.mentorId(), req.message(),
                req.subject(), req.preferredDate(), req.preferredTime(),
                req.preferredDuration(), req.budget());
        return new ApiResponse<>("Session request sent",
                com.mentorly.sessionrequest.dto.SessionRequestDto.from(created));
    }

    /**
     * Get pending requests (for mentors) or own requests (for learners).
     */
    @Transactional(readOnly = true)
    @GetMapping
    public ApiResponse<Page<com.mentorly.sessionrequest.dto.SessionRequestDto>> list(
            @AuthenticationPrincipal User currentUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        // Bounded page size: this list used to return every request the user had
        // ever made in one response.
        Pageable pageable = PageRequest.of(Math.max(page, 0),
                Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        if (currentUser.getRole() == UserRole.MENTOR) {
            return new ApiResponse<>("Pending requests fetched",
                    sessionRequestService.listPendingForMentor(currentUser, pageable)
                            .map(com.mentorly.sessionrequest.dto.SessionRequestDto::from));
        }
        return new ApiResponse<>("Your requests fetched",
                sessionRequestService.listForLearner(currentUser, pageable)
                        .map(com.mentorly.sessionrequest.dto.SessionRequestDto::from));
    }

    /**
     * Mentor accepts a session request (with optional custom message).
     */
    @PostMapping("/{id}/accept")
    public ApiResponse<com.mentorly.sessionrequest.dto.SessionRequestDto> accept(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long id,
            @Valid @RequestBody(required = false) AcceptRequest body) {
        profileCompletionGuard.requireProfileCompleted(currentUser,
                "Please complete your profile before accepting session requests.");
        String message = (body != null) ? body.message() : null;
        SessionRequest accepted = sessionRequestService.acceptRequest(currentUser, id, message);
        return new ApiResponse<>("Session request accepted",
                com.mentorly.sessionrequest.dto.SessionRequestDto.from(accepted));
    }

    /**
     * Learner replies to a mentor's acceptance/decline message.
     */
    @PostMapping("/{id}/reply")
    public ApiResponse<com.mentorly.sessionrequest.dto.SessionRequestDto> reply(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long id,
            @Valid @RequestBody ReplyRequest req) {
        SessionRequest replied = sessionRequestService.replyToRequest(currentUser, id, req.message());
        return new ApiResponse<>("Reply sent to mentor",
                com.mentorly.sessionrequest.dto.SessionRequestDto.from(replied));
    }

    /**
     * Learner cancels their own pending session request.
     */
    @PostMapping("/{id}/cancel")
    public ApiResponse<com.mentorly.sessionrequest.dto.SessionRequestDto> cancel(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long id) {
        SessionRequest cancelled = sessionRequestService.cancelRequest(currentUser, id);
        return new ApiResponse<>("Session request cancelled",
                com.mentorly.sessionrequest.dto.SessionRequestDto.from(cancelled));
    }

    /**
     * Mentor declines a session request (with optional reason).
     */
    @PostMapping("/{id}/decline")
    public ApiResponse<com.mentorly.sessionrequest.dto.SessionRequestDto> decline(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long id,
            @RequestParam(required = false) String reason) {
        SessionRequest declined = sessionRequestService.declineRequest(currentUser, id, reason);
        return new ApiResponse<>("Session request declined",
                com.mentorly.sessionrequest.dto.SessionRequestDto.from(declined));
    }

    /**
     * Mentor creates a session from an accepted request (sets time, title, price, etc.)
     */
    @PostMapping("/{id}/create-session")
    public ApiResponse<com.mentorly.session.dto.SessionResponse> createSessionFromRequest(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long id,
            @Valid @RequestBody CreateSessionFromRequest req) {
        profileCompletionGuard.requireProfileCompleted(currentUser,
                "Please complete your profile before creating sessions.");
        SkillSession session = sessionRequestService.createSessionFromRequest(
                currentUser, id,
                req.title(),
                req.description(),
                req.startTime(),
                req.endTime(),
                req.priceAmount(),
                req.meetingLink());
        // The caller just created this session, so they are its mentor.
        return new ApiResponse<>("Session created from request",
                com.mentorly.session.dto.SessionResponse.from(session, true));
    }

/**
 * Immutable data carrier for create request.
 */
    public record CreateRequest(
            @NotNull Long mentorId,
            String message,
            String subject,
            String preferredDate,
            String preferredTime,
            Integer preferredDuration,
            String budget) {
    }

/**
 * Immutable data carrier for accept request.
 */
    public record AcceptRequest(String message) {
    }

/**
 * Immutable data carrier for reply request.
 */
    public record ReplyRequest(@NotBlank String message) {
    }

/**
 * Immutable data carrier for create session from request.
 */
    public record CreateSessionFromRequest(
            @NotBlank String title,
            String description,
            @NotNull @Future OffsetDateTime startTime,
            @NotNull @Future OffsetDateTime endTime,
            @DecimalMin("0") BigDecimal priceAmount,
            String meetingLink) {
    }
}
