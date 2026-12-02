package com.mentorly.payment;

import com.mentorly.common.SchedulerLockService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The reconciliation job is the safety net for a payment whose gateway callback
 * never arrived: it must ask the gateway and complete the payment, and it must
 * leave the row untouched when the gateway has not captured the money.
 */
@ExtendWith(MockitoExtension.class)
class PaymentReconcilerTest {

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentService paymentService;

    @Mock
    private SchedulerLockService schedulerLockService;

    @InjectMocks
    private PaymentReconciler reconciler;

    private Payment stuckPayment() {
        return Payment.builder()
                .id(5L)
                .orderId("ORDER_STUCK")
                .gatewayOrderId("pi_stuck")
                .learnerId(1L)
                .mentorId(2L)
                .sessionId(3L)
                .amount(new BigDecimal("100.00"))
                .gateway("stripe")
                .status(PaymentStatus.INITIATED)
                .createdAt(OffsetDateTime.now().minusMinutes(30))
                .build();
    }

    private void runUnderLock(Runnable task) {
        when(schedulerLockService.runIfLeader(eq("payment-gateway-reconcile"), any()))
                .thenAnswer(invocation -> {
                    ((Runnable) invocation.getArgument(1)).run();
                    return true;
                });
    }

    @Test
    void completesStuckInitiatedPayment() {
        Payment payment = stuckPayment();
        PaymentGateway gateway = mock(PaymentGateway.class);
        runUnderLock(reconciler::reconcileInitiatedPayments);
        when(paymentRepository.findStuckInitiatedPayments(any(), any(PageRequest.class)))
                .thenReturn(List.of(payment));
        when(paymentService.resolveGateway("stripe")).thenReturn(gateway);
        when(gateway.fetchPaymentStatus("pi_stuck")).thenReturn("succeeded");
        when(paymentRepository.findByIdWithLock(5L)).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        reconciler.reconcileInitiatedPayments();

        assertEquals(PaymentStatus.ESCROWED, payment.getStatus());
        verify(paymentRepository).save(payment);
    }

    @Test
    void leavesPaymentInitiatedWhenGatewayHasNotCaptured() {
        Payment payment = stuckPayment();
        PaymentGateway gateway = mock(PaymentGateway.class);
        runUnderLock(reconciler::reconcileInitiatedPayments);
        when(paymentRepository.findStuckInitiatedPayments(any(), any(PageRequest.class)))
                .thenReturn(List.of(payment));
        when(paymentService.resolveGateway("stripe")).thenReturn(gateway);
        when(gateway.fetchPaymentStatus("pi_stuck")).thenReturn("requires_payment_method");

        reconciler.reconcileInitiatedPayments();

        assertEquals(PaymentStatus.INITIATED, payment.getStatus());
        verify(paymentRepository, never()).save(any());
    }
}
