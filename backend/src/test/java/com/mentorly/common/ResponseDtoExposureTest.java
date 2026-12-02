package com.mentorly.common;

import com.mentorly.booking.Booking;
import com.mentorly.review.LearnerReview;
import com.mentorly.review.ReviewDtos;
import com.mentorly.user.User;
import com.mentorly.wallet.WalletTopUp;
import com.mentorly.wallet.WalletTopUpStatus;
import com.mentorly.wallet.dto.TopUpResponse;
import com.mentorly.watchlist.SkillWatchlist;
import com.mentorly.watchlist.SkillWatchlistDto;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * These responses used to serialize JPA entities. Each assertion pins the field
 * list so an entity (or a new internal column) cannot silently come back.
 */
class ResponseDtoExposureTest {

    private static String[] components(Class<?> type) {
        return Arrays.stream(type.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toArray(String[]::new);
    }

    @Test
    void learnerReviewResponseHasNoUserOrBookingObjects() {
        assertThat(components(ReviewDtos.LearnerReviewItemResponse.class))
                .contains("id", "bookingId", "mentor", "learner", "rating", "comment", "createdAt")
                .doesNotContain("booking", "user", "email", "phone", "passwordHash");
    }

    @Test
    void learnerReviewResponseCarriesPublicReferencesOnly() {
        User mentor = new User();
        mentor.setId(5L);
        mentor.setFullName("Mentor Five");
        mentor.setEmail("mentor@example.com");

        User learner = new User();
        learner.setId(9L);
        learner.setFullName("Learner Nine");
        learner.setEmail("learner@example.com");

        Booking booking = new Booking();
        booking.setId(77L);

        LearnerReview review = new LearnerReview();
        review.setId(3L);
        review.setBooking(booking);
        review.setMentor(mentor);
        review.setLearner(learner);
        review.setRating(5);
        review.setComment("Great session");

        ReviewDtos.LearnerReviewItemResponse dto = ReviewDtos.LearnerReviewItemResponse.from(review);

        assertThat(dto.id()).isEqualTo(3L);
        assertThat(dto.bookingId()).isEqualTo(77L);
        assertThat(dto.mentor().id()).isEqualTo(5L);
        assertThat(dto.learner().id()).isEqualTo(9L);
        assertThat(dto.rating()).isEqualTo(5);
    }

    @Test
    void topUpResponseHidesGatewayInternalsAndTheOwnerEntity() {
        assertThat(components(TopUpResponse.class))
                .contains("orderId", "amount", "currency", "status", "checkout")
                .doesNotContain("user", "gatewayPaymentId", "gatewayOrderId", "gatewayResponse");
    }

    @Test
    void topUpResponseMapsTheFieldsTheCheckoutNeeds() {
        WalletTopUp topUp = new WalletTopUp();
        topUp.setId(11L);
        topUp.setOrderId("order_abc");
        topUp.setGateway("stripe");
        topUp.setAmount(new BigDecimal("250.00"));
        topUp.setCurrency("INR");
        topUp.setStatus(WalletTopUpStatus.INITIATED);

        TopUpResponse dto = TopUpResponse.from(topUp);

        assertThat(dto.orderId()).isEqualTo("order_abc");
        assertThat(dto.amount()).isEqualByComparingTo("250.00");
        assertThat(dto.status()).isEqualTo(WalletTopUpStatus.INITIATED);
    }

    @Test
    void skillWatchlistResponseHasNoLearnerObject() {
        assertThat(components(SkillWatchlistDto.class))
                .containsExactlyInAnyOrder("id", "skillName", "createdAt");

        SkillWatchlist entry = new SkillWatchlist();
        entry.setId(4L);
        entry.setSkillName("TypeScript");
        User learner = new User();
        learner.setId(1L);
        entry.setLearner(learner);

        SkillWatchlistDto dto = SkillWatchlistDto.from(entry);

        assertThat(dto.id()).isEqualTo(4L);
        assertThat(dto.skillName()).isEqualTo("TypeScript");
    }
}
