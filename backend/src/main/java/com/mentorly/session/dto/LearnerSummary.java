package com.mentorly.session.dto;

import com.mentorly.user.User;

/**
 * A learner as shown in the mentor's private-session learner picker.
 *
 * <p>Only the fields that picker renders are exposed. Email and username stay
 * because mentors search for a learner by email/handle and the result row
 * displays them; phone, address, bio and verification data never leave the
 * server for this endpoint.
 */
public record LearnerSummary(
        Long id,
        String fullName,
        String username,
        String profileImageUrl,
        String email) {

    public static LearnerSummary from(User user) {
        return new LearnerSummary(
                user.getId(),
                user.getFullName(),
                user.getUsername(),
                user.getProfileImageUrl(),
                user.getEmail());
    }
}
