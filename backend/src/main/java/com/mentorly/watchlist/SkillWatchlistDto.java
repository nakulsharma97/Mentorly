package com.mentorly.watchlist;

import java.time.OffsetDateTime;

/**
 * Public shape of a watched skill. Replaces serializing {@link SkillWatchlist},
 * whose {@code learner} association dragged a full user row into every response.
 */
public record SkillWatchlistDto(Long id, String skillName, OffsetDateTime createdAt) {

    public static SkillWatchlistDto from(SkillWatchlist entry) {
        if (entry == null) {
            return null;
        }
        return new SkillWatchlistDto(entry.getId(), entry.getSkillName(), entry.getCreatedAt());
    }
}
