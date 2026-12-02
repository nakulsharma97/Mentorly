package com.mentorly.common.dto;

import com.mentorly.user.User;

/**
 * Minimal public reference to a user.
 *
 * <p>Embedded in DTOs that used to serialize a {@link User} entity (email,
 * phone, wallet address, verification internals, password-reset columns). Only
 * identity fields the UI actually renders are exposed.
 */
public record UserRefDto(Long id, String fullName, String username, String profileImageUrl) {

    public static UserRefDto from(User user) {
        if (user == null) {
            return null;
        }
        return new UserRefDto(user.getId(), user.getFullName(), user.getDisplayUsername(),
                user.getProfileImageUrl());
    }
}
