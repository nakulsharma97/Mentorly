package com.mentorly.safety;

import com.mentorly.safety.dto.UserBlockDto;
import com.mentorly.safety.dto.UserReportDto;
import com.mentorly.user.User;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Report and block responses used to serialize the entities, which carried the
 * internal moderation columns into every response — including the one the
 * reporter sees. These assertions pin the two shapes apart.
 */
class SafetyDtoPrivacyTest {

    private User user(long id, String name) {
        User user = new User();
        user.setId(id);
        user.setFullName(name);
        user.setUsername(name.toLowerCase());
        return user;
    }

    private UserReport report() {
        UserReport report = new UserReport();
        report.setId(7L);
        report.setReporter(user(1L, "Reporter"));
        report.setReported(user(2L, "Reported"));
        report.setTargetType("MENTOR");
        report.setTargetId(2L);
        report.setReason("SPAM");
        report.setStatus(ReportStatus.OPEN);
        report.setModeratorNote("internal moderator note");
        report.setInternalNotes("staff only");
        report.setEscalationReason("legal hold");
        report.setAssignedAdmin(user(3L, "Admin"));
        return report;
    }

    @Test
    void reporterViewHidesInternalModerationFields() {
        UserReportDto dto = UserReportDto.from(report());

        assertThat(dto.id()).isEqualTo(7L);
        assertThat(dto.reporter().id()).isEqualTo(1L);
        assertThat(dto.reported().id()).isEqualTo(2L);
        assertThat(dto.moderatorNote()).isNull();
        assertThat(dto.internalNotes()).isNull();
        assertThat(dto.escalationReason()).isNull();
        assertThat(dto.assignedAdmin()).isNull();
    }

    @Test
    void adminViewKeepsInternalModerationFields() {
        UserReportDto dto = UserReportDto.fromAdmin(report());

        assertThat(dto.moderatorNote()).isEqualTo("internal moderator note");
        assertThat(dto.internalNotes()).isEqualTo("staff only");
        assertThat(dto.escalationReason()).isEqualTo("legal hold");
        assertThat(dto.assignedAdmin().id()).isEqualTo(3L);
    }

    @Test
    void blockResponseExposesTheBlockedUserReferenceTheUiReads() {
        UserBlock block = new UserBlock();
        block.setId(11L);
        block.setBlocked(user(2L, "Blocked"));
        block.setReason("harassment");

        UserBlockDto dto = UserBlockDto.from(block);

        assertThat(dto.id()).isEqualTo(11L);
        assertThat(dto.blocked().id()).isEqualTo(2L);
        assertThat(dto.reason()).isEqualTo("harassment");
    }
}
