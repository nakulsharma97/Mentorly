package com.mentorly.safety.dto;

import com.mentorly.common.dto.UserRefDto;
import com.mentorly.safety.UserBlock;

import java.time.OffsetDateTime;

/**
 * Read model for a blocked user. Replaces serializing {@link UserBlock}, which
 * dragged both full {@code User} rows into every response.
 */
public record UserBlockDto(
        Long id,
        UserRefDto blocked,
        String reason,
        OffsetDateTime createdAt) {

    public static UserBlockDto from(UserBlock block) {
        if (block == null) {
            return null;
        }
        return new UserBlockDto(block.getId(), UserRefDto.from(block.getBlocked()),
                block.getReason(), block.getCreatedAt());
    }
}
