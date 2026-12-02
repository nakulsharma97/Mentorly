package com.mentorly.search;

import com.mentorly.booking.BookingRepository;
import com.mentorly.booking.BookingStatus;
import com.mentorly.common.ApiResponse;
import com.mentorly.messaging.MessagingPolicyService;
import com.mentorly.review.MentorReviewRepository;
import com.mentorly.safety.UserBlockRepository;
import com.mentorly.session.SessionRepository;
import com.mentorly.user.MentorVerificationStatus;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * REST controller exposing mentor search endpoints.
 */
@RestController
@RequestMapping("/api/v1/search")
@RequiredArgsConstructor
public class MentorSearchController {

        private final UserRepository userRepository;
        private final BookingRepository bookingRepository;
        private final MessagingPolicyService messagingPolicyService;
        private final UserBlockRepository userBlockRepository;
        private final MentorReviewRepository mentorReviewRepository;
        private final SessionRepository sessionRepository;

        /**
         * Search across all enabled users (mentors + learners) by name.
         * Every signed-in user sees both roles; admin accounts and mentors
         * pending approval are always excluded.
         */
        @GetMapping("/users")
        public ApiResponse<List<UserSearchResult>> searchUsers(
                        @AuthenticationPrincipal User currentUser,
                        @RequestParam(required = false) String q,
                        @RequestParam(defaultValue = "10") int size) {

                String normalizedQuery = q == null ? "" : q.trim();
                int safeSize = Math.max(1, Math.min(size, 20));

                List<User> users = normalizedQuery.isBlank()
                                ? userRepository.findSuggestedForMessaging(safeSize)
                                : userRepository.searchUsersForMessaging(escapeLike(normalizedQuery), safeSize);

                OffsetDateTime onlineCutoff = OffsetDateTime.now().minusMinutes(5);

                List<UserSearchResult> results = users.stream()
                                // Admins are never messaging targets — requests
                                // must always go to a learner or mentor.
                                .filter(u -> u.getRole() != UserRole.ADMIN)
                                // Mentors are undiscoverable until an admin has
                                // APPROVED their verification application.
                                .filter(u -> u.getRole() != UserRole.MENTOR || u.isApprovedMentor())
                                .filter(u -> currentUser == null || !u.getId().equals(currentUser.getId()))
                                .map(u -> new UserSearchResult(
                                                u.getId(),
                                                u.getFullName(),
                                                u.getDisplayUsername(),
                                                u.getEmail(),
                                                u.getProfileImageUrl(),
                                                u.getRole().name(),
                                                u.getSkills(),
                                                u.getHeadline(),
                                                u.getCompany(),
                                                u.getYearsOfExperience(),
                                                u.isMentorVerified(),
                                                u.getLastActiveAt() != null
                                                                && u.getLastActiveAt().isAfter(onlineCutoff),
                                                computeAvailabilityText(u, onlineCutoff),
                                                u.getRole() == UserRole.MENTOR ? getAverageRating(u.getId()) : null,
                                                currentUser != null && canStartDirect(currentUser, u)))
                                .collect(Collectors.toList());

                return new ApiResponse<>("Users fetched", results);
        }

        private String computeAvailabilityText(User user, OffsetDateTime onlineCutoff) {
                if (user.getLastActiveAt() != null && user.getLastActiveAt().isAfter(onlineCutoff)) {
                        return "Online now";
                }
                Integer response = user.getResponseTimeMinutes();
                if (response != null && response > 0) {
                        return "Usually replies in " + response + " min";
                }
                if (user.getLastActiveAt() != null) {
                        return "Active recently";
                }
                return "Availability unknown";
        }

        private boolean canStartDirect(User currentUser, User target) {
                if (currentUser == null || target == null) {
                        return false;
                }
                if (currentUser.getId().equals(target.getId())) {
                        return false;
                }
                boolean blocked = userBlockRepository.existsByBlockerIdAndBlockedId(currentUser.getId(), target.getId())
                                || userBlockRepository.existsByBlockerIdAndBlockedId(target.getId(),
                                                currentUser.getId());
                if (blocked) {
                        return false;
                }

                if (messagingPolicyService.hasExistingConversation(currentUser, target)) {
                        return true;
                }

                // Shared with the message-request/direct-chat privacy checks so
                // the "connected" definition never drifts between surfaces.
                return messagingPolicyService.hasAcceptedSession(currentUser.getId(), target.getId());
        }

        /**
         * Simple search result dto for users.
         */
        public record UserSearchResult(
                        Long userId,
                        String fullName,
                        String username,
                        String email,
                        String profileImageUrl,
                        String role,
                        String skills,
                        String headline,
                        String company,
                        Integer yearsOfExperience,
                        boolean mentorVerified,
                        boolean online,
                        String availability,
                        Double rating,
                        boolean canStartDirect) {
        }

        @GetMapping("/mentors")
        public ApiResponse<Page<MentorSearchResult>> searchMentors(
                        @RequestParam(required = false) String q,
                        @RequestParam(required = false) BigDecimal minPrice,
                        @RequestParam(required = false) BigDecimal maxPrice,
                        @RequestParam(required = false) Double minRating,
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "20") int size) {

                String normalizedQuery = q == null ? "" : q.trim();
                BigDecimal safeMinPrice = minPrice;
                BigDecimal safeMaxPrice = maxPrice;
                double safeMinRating = minRating == null ? 0.0 : minRating;
                int safePage = Math.max(0, page);
                int safeSize = Math.max(1, Math.min(size, 50));
                Pageable pageable = PageRequest.of(safePage, safeSize);

                boolean hasSearchCriteria = !normalizedQuery.isBlank()
                                || safeMinPrice != null
                                || safeMaxPrice != null
                                || safeMinRating > 0.0;

                Page<User> mentorPage = hasSearchCriteria
                                ? new PageImpl<>(
                                                userRepository.searchMentorsAdvanced(
                                                                normalizedQuery,
                                                                escapeLike(normalizedQuery),
                                                                safeMinPrice,
                                                                safeMaxPrice,
                                                                safeMinRating,
                                                                null, // minExperience - not filtered by default
                                                                null, // onlineCutoff - not filtered by default
                                                                null, // savedLearnerId - not filtered by default
                                                                "recent", // default sort
                                                                safeSize,
                                                                // long arithmetic: page * size overflows int for a
                                                                // large page, which used to send the query a negative
                                                                // offset (500) instead of an empty page.
                                                                (int) Math.min((long) safePage * safeSize, Integer.MAX_VALUE)),
                                                pageable,
                                                userRepository.countMentorsAdvanced(
                                                                normalizedQuery,
                                                                escapeLike(normalizedQuery),
                                                                safeMinPrice,
                                                                safeMaxPrice,
                                                                safeMinRating,
                                                                null,
                                                                null,
                                                                null))
                                // No-criteria branch: fully SQL-filtered, paginated
                                // mentor-directory query — no in-memory scan of the
                                // whole mentor table (the previous worst case).
                                : userRepository
                                                .findByRoleAndEnabledTrueAndProfileCompletedTrueAndVerificationStatusOrderByLastActiveAtDesc(
                                                                UserRole.MENTOR,
                                                                MentorVerificationStatus.APPROVED,
                                                                pageable);

                // Defense-in-depth: both branches filter APPROVED mentors in SQL;
                // this extra pass guards against any future filter drift.
                List<User> mentors = mentorPage.getContent().stream()
                                .filter(User::isApprovedMentor)
                                .toList();

                List<MentorSearchResult> results = scoreMentors(mentors);

                return new ApiResponse<>("Mentor search results fetched",
                                new PageImpl<>(results, pageable, mentorPage.getTotalElements()));
        }

        /**
         * Escapes LIKE wildcard characters so they match literally. Used only
         * for the {@code likeKeyword} parameter bound to {@code LIKE ... ESCAPE}
         * clauses; the raw {@code keyword} is passed untouched to the full-text
         * {@code MATCH ... AGAINST} clause so boolean-mode semantics are intact.
         */
        private static String escapeLike(String value) {
                if (value == null || value.isEmpty()) {
                        return value;
                }
                return value.replace("\\", "\\\\")
                                .replace("%", "\\%")
                                .replace("_", "\\_");
        }

        /**
         * Scores a whole page of mentors with four grouped queries instead of four
         * queries per mentor, so the SQL statement count no longer grows with the page
         * size (a page of 50 used to issue ~200 statements). Result values are
         * identical to the previous per-mentor version, including the defaults for
         * mentors with no reviews (0.0 / 0) and no sessions (null price).
         */
        private List<MentorSearchResult> scoreMentors(List<User> mentors) {
                if (mentors.isEmpty()) {
                        return List.of();
                }

                List<Long> mentorIds = mentors.stream().map(User::getId).toList();

                Map<Long, Double> averageRatings = new HashMap<>();
                for (Object[] row : mentorReviewRepository.averageRatingByMentorIdsIn(mentorIds)) {
                        averageRatings.put((Long) row[0], ((Number) row[1]).doubleValue());
                }

                Map<Long, Long> reviewCounts = new HashMap<>();
                for (Object[] row : mentorReviewRepository.countByMentorIdsIn(mentorIds)) {
                        reviewCounts.put((Long) row[0], ((Number) row[1]).longValue());
                }

                Map<Long, BigDecimal> minPrices = new HashMap<>();
                for (Object[] row : sessionRepository.findMinPriceByMentorIdsIn(mentorIds)) {
                        minPrices.put((Long) row[0], (BigDecimal) row[1]);
                }

                Map<Long, Long> completedSessions = new HashMap<>();
                for (Object[] row : bookingRepository.countByMentorIdsInAndBookingStatus(
                                mentorIds, BookingStatus.COMPLETED)) {
                        completedSessions.put((Long) row[0], ((Number) row[1]).longValue());
                }

                return mentors.stream()
                                .map(mentor -> new MentorSearchResult(
                                                mentor.getId(),
                                                mentor.getFullName(),
                                                mentor.getSkills(),
                                                mentor.getProfileImageUrl(),
                                                mentor.isMentorVerified(),
                                                averageRatings.getOrDefault(mentor.getId(), 0.0),
                                                reviewCounts.getOrDefault(mentor.getId(), 0L),
                                                minPrices.get(mentor.getId()),
                                                completedSessions.getOrDefault(mentor.getId(), 0L)))
                                .toList();
        }

        private double getAverageRating(Long mentorId) {
                return mentorReviewRepository.averageRatingByMentorId(mentorId).orElse(0.0);
        }

        /**
         * Immutable data carrier for mentor search result.
         */
        public record MentorSearchResult(
                        Long mentorId,
                        String mentorName,
                        String skills,
                        String profileImageUrl,
                        boolean mentorVerified,
                        Double averageRating,
                        Long totalReviews,
                        BigDecimal minSessionPrice,
                        Long totalCompletedSessions) {
        }
}
