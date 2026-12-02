package com.mentorly.booking.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingStatus;
import com.mentorly.booking.CompletionReviewStatus;
import com.mentorly.booking.ConfirmationStatus;
import com.mentorly.payment.PaymentStatus;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * Read model for {@code GET /api/v1/bookings}.
 *
 * <p>Replaces serialising the {@link Booking} entity, which dragged the learner
 * and mentor {@link User} rows (email, phone number, wallet address, password
 * reset columns, verification internals) and the {@link com.mentorly.payment.Payment}
 * row (gateway order id, gateway payment id, signature, raw gateway response)
 * into every list response.
 *
 * <p>The shape matches what the SPA already reads — nested {@code session},
 * {@code session.mentor} and {@code learner} objects with the same field names —
 * so no frontend change was needed. Only fields actually consumed by
 * {@code LearnerSessionsPage}, {@code LearnerPages}, {@code LearnerDashboard},
 * {@code MentorStudentsPage}, {@code TeachingPage} and
 * {@code AdminSessionDisputesPage} are included.
 *
 * <p>Contact details are viewer-dependent: a mentor (or an admin resolving a
 * dispute) gets the learner's email because the UI shows it, while a learner
 * reading their own bookings gets no contact columns at all. The mentor's
 * email/phone are never exposed here. {@code @JsonInclude(NON_NULL)} keeps the
 * withheld fields out of the payload entirely rather than sending nulls.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingListItemResponse(
        Long id,
        BookingStatus bookingStatus,
        PaymentStatus paymentStatus,
        CompletionReviewStatus completionReviewStatus,
        ConfirmationStatus learnerConfirmationStatus,
        ConfirmationStatus mentorConfirmationStatus,
        OffsetDateTime learnerConfirmedAt,
        OffsetDateTime mentorConfirmedAt,
        String learnerDisputeReason,
        String mentorDisputeReason,
        OffsetDateTime createdAt,
        SessionSummary session,
        UserSummary learner,
        /** Refund percentage applied by the cancellation that produced this response. */
        Integer cancellationRefundPercent) {

    /**
     * Maps one booking for {@code viewer}. Role decides which contact details
     * are included; nothing else in the payload depends on the viewer.
     */
    public static BookingListItemResponse from(Booking booking, User viewer) {
        boolean includeLearnerContact = viewer != null
                && (viewer.getRole() == UserRole.MENTOR || viewer.getRole() == UserRole.ADMIN);
        return new BookingListItemResponse(
                booking.getId(),
                booking.getBookingStatus(),
                booking.getPaymentStatus(),
                booking.getCompletionReviewStatus(),
                booking.getLearnerConfirmationStatus(),
                booking.getMentorConfirmationStatus(),
                booking.getLearnerConfirmedAt(),
                booking.getMentorConfirmedAt(),
                booking.getLearnerDisputeReason(),
                booking.getMentorDisputeReason(),
                booking.getCreatedAt(),
                SessionSummary.from(booking.getSession(), canSeeMeetingLink(booking, viewer)),
                UserSummary.from(booking.getLearner(), includeLearnerContact),
                booking.getCancellationRefundPercent());
    }

    /**
     * The meeting link is entitlement-gated here too: an unpaid or cancelled
     * booking must not hand the learner the paid session's link, while the
     * session's mentor and admins always see it.
     */
    private static boolean canSeeMeetingLink(Booking booking, User viewer) {
        if (viewer == null || viewer.getId() == null || booking.getSession() == null) {
            return false;
        }
        if (viewer.getRole() == UserRole.ADMIN) {
            return true;
        }
        SkillSession session = booking.getSession();
        if (session.getMentor() != null && viewer.getId().equals(session.getMentor().getId())) {
            return true;
        }
        return booking.getLearner() != null
                && viewer.getId().equals(booking.getLearner().getId())
                && booking.hasPaidAccess();
    }

    /** The session fields the booking screens render. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionSummary(
            Long id,
            String title,
            String description,
            OffsetDateTime startTime,
            OffsetDateTime endTime,
            BigDecimal priceAmount,
            String meetingLink,
            UserSummary mentor) {

        public static SessionSummary from(SkillSession session) {
            return from(session, true);
        }

        public static SessionSummary from(SkillSession session, boolean includeMeetingLink) {
            if (session == null) {
                return null;
            }
            return new SessionSummary(
                    session.getId(),
                    session.getTitle(),
                    session.getDescription(),
                    session.getStartTime(),
                    session.getEndTime(),
                    session.getPriceAmount(),
                    includeMeetingLink ? session.getMeetingLink() : null,
                    UserSummary.from(session.getMentor(), false));
        }
    }

    /**
     * Player card for a participant. Deliberately excludes password/reset
     * columns, wallet address, phone number, address fields and verification
     * internals; email is included only when the viewer needs it.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UserSummary(
            Long id,
            String fullName,
            String username,
            String profileImageUrl,
            String headline,
            String aboutMe,
            String skills,
            OffsetDateTime createdAt,
            OffsetDateTime lastActiveAt,
            String email) {

        public static UserSummary from(User user, boolean includeEmail) {
            if (user == null) {
                return null;
            }
            return new UserSummary(
                    user.getId(),
                    user.getFullName(),
                    user.getUsername(),
                    user.getProfileImageUrl(),
                    user.getHeadline(),
                    user.getAboutMe(),
                    user.getSkills(),
                    user.getCreatedAt(),
                    user.getLastActiveAt(),
                    includeEmail ? user.getEmail() : null);
        }
    }
}
