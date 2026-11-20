package com.mentorly.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.mentorly.booking.Booking;
import com.mentorly.booking.BookingConcurrencyTestSupport;
import com.mentorly.support.MySqlTestSupport;
import com.mentorly.user.User;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;

/**
 * P2 on real MySQL: two simultaneous intents for the same booking, with different idempotency
 * keys, must never replace the link to an already-escrowed payment.
 *
 * <p>The gateway is a stub bean registered under its own slug, so the test exercises the
 * service, the lock and the SQL, not a network call.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=${TEST_MYSQL_URL:jdbc:mysql://localhost:3306/mentorly_perf"
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC}",
        "spring.datasource.username=${TEST_MYSQL_USER:root}",
        "spring.datasource.password=${TEST_MYSQL_PASSWORD:12345}",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.clean-disabled=true",
        "app.jwt.secret=VGhpc0lzQVRlc3RTZWNyZXRLZXlGb3JKV1RBbmRUZXN0aW5nMTIzNDU2Nzg5MA==",
        "app.jwt.expiration-ms=3600000",
        "app.jwt.refresh-expiration-ms=604800000",
        "app.auth.cookies.secure=false",
        "app.oauth2.redirect-url=http://localhost:5174/auth/callback",
        "app.polygon.rpc-url=http://localhost:8545"
})
@Tag("mysql")
class PaymentIntentConcurrencyMySqlTest extends BookingConcurrencyTestSupport {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PaymentService paymentService;

    @BeforeEach
    void assertRealMySql() {
        MySqlTestSupport.assertMySql(dataSource);
    }

    @Test
    void simultaneousIntentsCannotReplaceAnEscrowedPayment() throws Exception {
        Long bookingId = pendingBooking(new BigDecimal("100.00"));
        Booking booking = bookingRepository.findById(bookingId).orElseThrow();
        Long sessionId = booking.getSession().getId();

        Payment escrowed = paymentRepository.save(Payment.builder()
                .orderId("ORDER_RACE_" + UUID.randomUUID().toString().substring(0, 8))
                .learnerId(learner.getId())
                .mentorId(mentor.getId())
                .sessionId(sessionId)
                .amount(new BigDecimal("100.00"))
                .currency("INR")
                .status(PaymentStatus.ESCROWED)
                .gateway("stub")
                .createdAt(OffsetDateTime.now())
                .build());

        booking.setPayment(escrowed);
        booking.setPaymentStatus(PaymentStatus.ESCROWED);
        bookingRepository.save(booking);

        User payingLearner = user(learner.getId());
        String firstKey = "race-intent-a-" + UUID.randomUUID();
        String secondKey = "race-intent-b-" + UUID.randomUUID();

        List<Throwable> failures = race(
                () -> paymentService.createPaymentOrder(payingLearner, firstKey, bookingId,
                        new BigDecimal("100.00"), "stub"),
                () -> paymentService.createPaymentOrder(payingLearner, secondKey, bookingId,
                        new BigDecimal("100.00"), "stub"));

        assertThat(failures)
                .as("both intents must be rejected while an escrowed payment is linked")
                .hasSize(2);
        Booking reloaded = bookingRepository.findById(bookingId).orElseThrow();
        assertThat(reloaded.getPayment().getId()).isEqualTo(escrowed.getId());
        assertThat(paymentRepository.findBySessionId(sessionId))
                .as("no second payment row may be created for the booking")
                .hasSize(1);
    }

    @Override
    protected void cleanUpCreatedRows() {
        createdSessionIds.forEach(sessionId -> paymentRepository.findBySessionId(sessionId)
                .forEach(payment -> {
                    try {
                        paymentRepository.deleteById(payment.getId());
                    } catch (RuntimeException ignored) {
                        // best effort: a leftover row must not mask the assertion
                    }
                }));
        super.cleanUpCreatedRows();
    }

    @TestConfiguration
    static class StubGatewayConfig {

        @Bean
        PaymentGateway stubGateway() {
            return new StubGateway();
        }
    }

    /** Deterministic gateway: the intent must be refused before any call reaches it. */
    static class StubGateway implements PaymentGateway {

        @Override
        public Map<String, Object> createOrder(String orderId, BigDecimal amount, String currency) {
            return Map.of("id", "pi_stub_" + orderId);
        }

        @Override
        public boolean verifyPayment(String paymentId, String orderId, String signature,
                Map<String, String> extraParams) {
            return false;
        }

        @Override
        public String processRefund(String paymentId, BigDecimal amount, String reason) {
            return "re_stub";
        }

        @Override
        public String fetchPaymentStatus(String paymentId) {
            return "created";
        }

        @Override
        public String getGatewayName() {
            return "Stub gateway";
        }

        @Override
        public boolean verifyWebhookSignature(String rawPayload, String signatureHeader) {
            return false;
        }

        @Override
        public String getGatewaySlug() {
            return "stub";
        }
    }
}
