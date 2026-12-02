package com.mentorly.safety.dto;

import com.mentorly.common.dto.UserRefDto;
import com.mentorly.safety.ReportPriority;
import com.mentorly.safety.ReportStatus;
import com.mentorly.safety.UserReport;

import java.time.OffsetDateTime;

/**
 * Read model for a {@link UserReport}.
 *
 * <p>Two shapes, because the audience differs:
 * <ul>
 *   <li>{@link #from} — the reporter's own view. Never includes moderator notes,
 *       internal notes, escalation reasoning or the assigned admin.</li>
 *   <li>{@link #fromAdmin} — the moderation view, with the internal fields.</li>
 * </ul>
 * The entity also carries the {@code reporter}/{@code reported} associations
 * that used to serialize whole user rows; they are reduced to
 * {@link UserRefDto} here.
 */
public record UserReportDto(
        Long id,
        UserRefDto reporter,
        UserRefDto reported,
        String targetType,
        Long targetId,
        String targetLabel,
        String reason,
        String details,
        ReportStatus status,
        ReportPriority priority,
        boolean escalated,
        Integer escalationLevel,
        OffsetDateTime escalatedAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        // Admin-only fields (null in the reporter view)
        String moderatorNote,
        String internalNotes,
        String escalationReason,
        UserRefDto assignedAdmin) {

    /** Reporter-facing view: no internal moderation data. */
    public static UserReportDto from(UserReport report) {
        return build(report, false);
    }

    /** Moderation view: includes internal notes, escalation and assignee. */
    public static UserReportDto fromAdmin(UserReport report) {
        return build(report, true);
    }

    private static UserReportDto build(UserReport report, boolean admin) {
        if (report == null) {
            return null;
        }
        return new UserReportDto(
                report.getId(),
                UserRefDto.from(report.getReporter()),
                UserRefDto.from(report.getReported()),
                report.getTargetType(),
                report.getTargetId(),
                report.getTargetLabel(),
                report.getReason(),
                report.getDetails(),
                report.getStatus(),
                report.getPriority(),
                report.isEscalated(),
                report.getEscalationLevel(),
                report.getEscalatedAt(),
                report.getCreatedAt(),
                report.getUpdatedAt(),
                admin ? report.getModeratorNote() : null,
                admin ? report.getInternalNotes() : null,
                admin ? report.getEscalationReason() : null,
                admin ? UserRefDto.from(report.getAssignedAdmin()) : null);
    }
}
