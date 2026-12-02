package com.mentorly.payment;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.common.exception.UnauthorizedException;
import com.mentorly.notification.NotificationService;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import com.mentorly.wallet.WalletTopUpService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(MockitoExtension.class)
class PaymentVerificationServiceTest {

    @Mock
    private PaymentService paymentService;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private WebhookEventRepository webhookEventRepository;

    @Mock
    private NotificationService notificationService;

    @Mock
    private WalletTopUpService walletTopUpService;

    @InjectMocks
    private PaymentVerificationService paymentVerificationService;

    private User learner;
    private User admin;
    private Payment payment;

    @BeforeEach
    void setUp() {
        learner = new User();
        learner.setId(1L);
        learner.setRole(UserRole.LEARNER);

        admin = new User();
        admin.setId(3L);
        admin.setRole(UserRole.ADMIN);

        payment = Payment.builder()
                .id(1000L)
                .orderId("ORDER_TEST123")
                .learnerId(learner.getId())
                .mentorId(2L)
                .sessionId(10L)
                .amount(new BigDecimal("100.00"))
                .currency("INR")
                .status(PaymentStatus.INITIATED)
                .gateway("stripe")
                .createdAt(OffsetDateTime.now())
                .build();
    }

    // ── verifyPayment (authorization / IDOR prevention) ──

    @Test
    void verifyPaymentAllowsOwningLearner() {
        when(paymentRepository.findById(1000L)).thenReturn(Optional.of(payment));
        when(paymentService.verifyAndCompletePayment(1000L, "pi_123", "sig_123", Map.of()))
                .thenReturn(payment);

        Payment result = paymentVerificationService.verifyPayment(
                1000L, "pi_123", "sig_123", Map.of(), learner);

        assertEquals(1000L, result.getId());
        verify(paymentService).assertPaymentAccess(payment, learner);
        verify(paymentService).verifyAndCompletePayment(1000L, "pi_123", "sig_123", Map.of());
    }

    @Test
    void verifyPaymentAllowsAdmin() {
        when(paymentRepository.findById(1000L)).thenReturn(Optional.of(payment));
        when(paymentService.verifyAndCompletePayment(1000L, "pi_123", "sig_123", Map.of()))
                .thenReturn(payment);

        Payment result = paymentVerificationService.verifyPayment(
                1000L, "pi_123", "sig_123", Map.of(), admin);

        assertEquals(1000L, result.getId());
        verify(paymentService).assertPaymentAccess(payment, admin);
    }

    @Test
    void verifyPaymentRejectsOtherLearner() {
        User otherLearner = new User();
        otherLearner.setId(99L);
        otherLearner.setRole(UserRole.LEARNER);
        when(paymentRepository.findById(1000L)).thenReturn(Optional.of(payment));
        // PaymentService.assertPaymentAccess is the ownership gate (unit-tested in
        // PaymentServiceTest); here we verify the denial propagates before any
        // verification/completion runs.
        doThrow(new UnauthorizedException("You do not have access to this payment"))
                .when(paymentService).assertPaymentAccess(payment, otherLearner);

        UnauthorizedException ex = assertThrows(UnauthorizedException.class,
                () -> paymentVerificationService.verifyPayment(
                        1000L, "pi_123", "sig_123", Map.of(), otherLearner));

        assertEquals("You do not have access to this payment", ex.getMessage());
        verify(paymentService).assertPaymentAccess(payment, otherLearner);
        verify(paymentService, never()).verifyAndCompletePayment(anyLong(), anyString(), anyString(), any());
    }

    @Test
    void verifyPaymentRejectsMentor() {
        User mentor = new User();
        mentor.setId(2L);
        mentor.setRole(UserRole.MENTOR);
        when(paymentRepository.findById(1000L)).thenReturn(Optional.of(payment));
        doThrow(new UnauthorizedException("You do not have access to this payment"))
                .when(paymentService).assertPaymentAccess(payment, mentor);

        assertThrows(UnauthorizedException.class,
                () -> paymentVerificationService.verifyPayment(
                        1000L, "pi_123", "sig_123", Map.of(), mentor));
        verify(paymentService, never()).verifyAndCompletePayment(anyLong(), anyString(), anyString(), any());
    }

    @Test
    void verifyPaymentRejectsPaymentNotFound() {
        when(paymentRepository.findById(9999L)).thenReturn(Optional.empty());

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class,
                () -> paymentVerificationService.verifyPayment(
                        9999L, "pi_123", "sig_123", Map.of(), learner));
        assertEquals("Payment not found: 9999", ex.getMessage());
    }

    @Test
    void capturedWebhookFallsBackToGatewayOrderId() {
        payment.setGatewayOrderId("order_gateway_123");
        WebhookEvent event = new WebhookEvent();
        event.setGateway("razorpay");
        event.setEventId("evt_capture_1");
        when(webhookEventRepository.insertIfAbsent(eq("razorpay"), eq("evt_capture_1"),
                eq("payment.captured"), any())).thenReturn(1);
        when(webhookEventRepository.findByGatewayAndEventId("razorpay", "evt_capture_1"))
                .thenReturn(Optional.of(event));
        when(paymentRepository.findByPaymentId("pay_gateway_123")).thenReturn(Optional.empty());
        when(paymentRepository.findByGatewayOrderId("order_gateway_123")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Payment result = paymentVerificationService.processWebhookEvent(
                "razorpay", "payment.captured", "pay_gateway_123",
                Map.of("id", "evt_capture_1", "data", Map.of("payment", Map.of("entity",
                        Map.of("id", "pay_gateway_123", "order_id", "order_gateway_123")))),
                null);

        assertEquals(PaymentStatus.ESCROWED, result.getStatus());
        assertEquals("pay_gateway_123", result.getPaymentId());
        assertEquals("PROCESSED", event.getProcessingStatus());
    }

    @Test
    void failureWebhookDoesNotRegressEscrowedPayment() {
        payment.setStatus(PaymentStatus.ESCROWED);
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_late_failure");
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_late_failure"),
                eq("payment_intent.payment_failed"), any())).thenReturn(1);
        when(webhookEventRepository.findByGatewayAndEventId("stripe", "evt_late_failure"))
                .thenReturn(Optional.of(event));
        when(paymentRepository.findByPaymentId("pi_123")).thenReturn(Optional.of(payment));

        Payment result = paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.payment_failed", "pi_123",
                Map.of("id", "evt_late_failure"), null);

        assertEquals(PaymentStatus.ESCROWED, result.getStatus());
        assertEquals("PROCESSED", event.getProcessingStatus());
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void lateFailureWebhookDoesNotDowngradeReleasedPayment() {
        payment.setStatus(PaymentStatus.RELEASED);
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_released_failure");
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_released_failure"),
                eq("payment_intent.payment_failed"), any())).thenReturn(1);
        when(webhookEventRepository.findByGatewayAndEventId("stripe", "evt_released_failure"))
                .thenReturn(Optional.of(event));
        when(paymentRepository.findByPaymentId("pi_released")).thenReturn(Optional.of(payment));
        when(paymentRepository.findByIdWithLock(1000L)).thenReturn(Optional.of(payment));

        Payment result = paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.payment_failed", "pi_released",
                Map.of("id", "evt_released_failure"), null);

        assertEquals(PaymentStatus.RELEASED, result.getStatus());
        verify(paymentRepository, never()).save(any());
        assertEquals("PROCESSED", event.getProcessingStatus());
    }

    @Test
    void retriedEventAfterFailedAttemptIsProcessed() {
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_retry");
        event.setProcessingStatus("FAILED");
        // The first attempt inserted the row (0 rows inserted now) and left it FAILED.
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_retry"),
                eq("payment_intent.succeeded"), any())).thenReturn(0);
        when(webhookEventRepository.reopenUnfinishedEvent(eq("stripe"), eq("evt_retry"), any()))
                .thenReturn(1);
        when(webhookEventRepository.findByGatewayAndEventId("stripe", "evt_retry"))
                .thenReturn(Optional.of(event));
        when(paymentRepository.findByPaymentId("pi_retry")).thenReturn(Optional.of(payment));
        when(paymentRepository.findByIdWithLock(1000L)).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Payment result = paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.succeeded", "pi_retry",
                Map.of("id", "evt_retry"), null);

        assertEquals(PaymentStatus.ESCROWED, result.getStatus());
        assertEquals("PROCESSED", event.getProcessingStatus());
    }

    @Test
    void processedEventIsSkippedAsDuplicate() {
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_done");
        event.setProcessingStatus("PROCESSED");
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_done"),
                eq("payment_intent.succeeded"), any())).thenReturn(0);
        when(webhookEventRepository.reopenUnfinishedEvent(eq("stripe"), eq("evt_done"), any()))
                .thenReturn(0);

        Payment result = paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.succeeded", "pi_done",
                Map.of("id", "evt_done"), null);

        assertEquals(null, result);
        verify(paymentRepository, never()).findByPaymentId(anyString());
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void paymentNotFoundLeavesEventFailedForRetry() {
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_early");
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_early"),
                eq("payment_intent.succeeded"), any())).thenReturn(1);
        when(webhookEventRepository.findByGatewayAndEventId("stripe", "evt_early"))
                .thenReturn(Optional.of(event));
        when(paymentRepository.findByPaymentId("pi_early")).thenReturn(Optional.empty());

        Payment result = paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.succeeded", "pi_early", Map.of("id", "evt_early"), null);

        assertEquals(null, result);
        assertEquals("FAILED", event.getProcessingStatus());
    }

    @Test
    void topUpFailureMarksEventFailedAndPropagates() {
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_topup_boom");
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_topup_boom"),
                eq("payment_intent.succeeded"), any())).thenReturn(1);
        doThrow(new IllegalStateException("wallet unavailable"))
                .when(walletTopUpService).handleWebhook(anyString(), anyString(), anyString(),
                        any(), any(), any(), any());

        assertThrows(IllegalStateException.class, () -> paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.succeeded", "pi_topup",
                Map.of("id", "evt_topup_boom", "data", Map.of("object", Map.of("metadata",
                        Map.of("internal_order_id", "TOPUP_BOOM")))), null));

        verify(webhookEventRepository).markFailed("stripe", "evt_topup_boom");
    }

    @Test
    void topUpFailureWebhookCannotCreditWallet() {
        WebhookEvent event = new WebhookEvent();
        event.setGateway("stripe");
        event.setEventId("evt_topup_failed");
        when(webhookEventRepository.insertIfAbsent(eq("stripe"), eq("evt_topup_failed"),
                eq("payment_intent.payment_failed"), any())).thenReturn(1);
        when(webhookEventRepository.findByGatewayAndEventId("stripe", "evt_topup_failed"))
                .thenReturn(Optional.of(event));

        paymentVerificationService.processWebhookEvent(
                "stripe", "payment_intent.payment_failed", "pi_topup",
                Map.of("id", "evt_topup_failed", "data", Map.of("object", Map.of("metadata",
                        Map.of("internal_order_id", "TOPUP_ABC")))), null);

        verify(walletTopUpService).handleFailureWebhook("stripe", "TOPUP_ABC");
        verify(walletTopUpService, never()).handleWebhook(any(), any(), any(), any(), any(), any(), any());
        assertEquals("PROCESSED", event.getProcessingStatus());
    }
}
