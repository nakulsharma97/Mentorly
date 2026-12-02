package com.mentorly.session;

import org.springframework.web.bind.annotation.RequestParam;
import com.mentorly.common.ApiResponse;
import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.common.exception.UnauthorizedException;
import com.mentorly.meeting.provider.MeetingProviderException;
import com.mentorly.session.dto.CreateLiveSessionRequest;
import com.mentorly.session.dto.LiveSessionResponse;
import com.mentorly.session.dto.SecureJoinSessionResponse;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import lombok.RequiredArgsConstructor;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST controller exposing live session endpoints.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class LiveSessionController {

    private final LiveSessionService liveSessionService;
    private final SessionRepository sessionRepository;

    @PostMapping("/admin/live-sessions")
    public ApiResponse<LiveSessionResponse> createLiveSession(
            @AuthenticationPrincipal User currentUser,
            @Valid @RequestBody CreateLiveSessionRequest request) throws MeetingProviderException {

        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        if (currentUser.getRole() != UserRole.MENTOR && currentUser.getRole() != UserRole.ADMIN) {
            throw new UnauthorizedException("Only mentors and admins can create live sessions");
        }
        // Marketplace gate — only admin-APPROVED mentors may host live sessions
        // (admins are exempt). This is defense-in-depth: the route already
        // requires the ADMIN role, but the guard keeps mentor callers honest.
        if (currentUser.getRole() == UserRole.MENTOR && !currentUser.isApprovedMentor()) {
            throw new com.mentorly.common.exception.BadRequestException(
                    "Your mentor profile is awaiting verification. You cannot create live sessions "
                            + "until an admin approves your profile.");
        }

        return new ApiResponse<>("Live session created", liveSessionService.createLiveSession(request, currentUser));
    }

    @GetMapping("/admin/live-sessions")
    public ApiResponse<List<LiveSessionResponse>> listLiveSessions(@AuthenticationPrincipal User currentUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        if (currentUser.getRole() == UserRole.ADMIN) {
            return new ApiResponse<>("Live sessions fetched",
                    liveSessionService.getUpcomingSessions(currentUser.getId(), page, size));
        }
        if (currentUser.getRole() == UserRole.MENTOR) {
            return new ApiResponse<>("Live sessions fetched",
                    liveSessionService.getUpcomingSessions(currentUser.getId(), page, size));
        }
        throw new UnauthorizedException("Only mentors and admins can view live sessions");
    }

    @GetMapping("/admin/live-sessions/{sessionId}")
    public ApiResponse<LiveSessionResponse> getLiveSession(@PathVariable Long sessionId) {
        return new ApiResponse<>("Live session fetched", liveSessionService.getSession(sessionId));
    }

    @PutMapping("/admin/live-sessions/{sessionId}")
    public ApiResponse<LiveSessionResponse> updateLiveSession(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long sessionId,
            @Valid @RequestBody CreateLiveSessionRequest request) throws MeetingProviderException {

        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return new ApiResponse<>("Live session updated",
                liveSessionService.updateLiveSession(sessionId, request, currentUser));
    }

    @DeleteMapping("/admin/live-sessions/{sessionId}")
    public ApiResponse<String> cancelLiveSession(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long sessionId) throws MeetingProviderException {

        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        liveSessionService.cancelLiveSession(sessionId, currentUser);
        return new ApiResponse<>("Live session cancelled", "cancelled");
    }

    @GetMapping("/live-sessions/{sessionId}")
    public ApiResponse<LiveSessionResponse> getPublicLiveSession(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long sessionId) {
        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        // PRIVATE 1:1 sessions are never exposed through the live-session API
        // to anyone other than the mentor, the target learner, or an admin.
        SkillSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Session not found"));
        if (session.getSessionType() == SessionType.PRIVATE
                && !canViewPrivateSession(currentUser, session)) {
            throw new ResourceNotFoundException("Session not found");
        }
        return new ApiResponse<>("Live session fetched", liveSessionService.getSession(sessionId));
    }

    private static boolean canViewPrivateSession(User currentUser, SkillSession session) {
        if (currentUser.getRole() == UserRole.ADMIN) {
            return true;
        }
        if (session.getMentor() != null && session.getMentor().getId().equals(currentUser.getId())) {
            return true;
        }
        return session.getTargetLearner() != null
                && session.getTargetLearner().getId().equals(currentUser.getId());
    }

    @GetMapping("/live-sessions/{sessionId}/join")
    public ApiResponse<SecureJoinSessionResponse> joinLiveSession(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long sessionId) {

        if (currentUser == null) {
            throw new UnauthorizedException("Authentication required");
        }
        if (currentUser.getRole() != UserRole.LEARNER && currentUser.getRole() != UserRole.ADMIN) {
            throw new UnauthorizedException("Only learners can join a live session");
        }

        return new ApiResponse<>("Join status fetched",
                liveSessionService.getSecureJoinLink(sessionId, currentUser.getId()));
    }
}
