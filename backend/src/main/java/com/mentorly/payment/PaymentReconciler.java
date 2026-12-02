package com.mentorly.payment;

import com.mentorly.common.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentReconciler {

    private final PaymentRepository paymentRepository;
    private final PaymentService paymentService;
    private final SchedulerLockService schedulerLockService;

    @Scheduled(fixedDelayString = "${app.payment.reconcile-ms:300000}")
    public void reconcileInitiatedPayments() {
        schedulerLockService.runIfLeader("payment-gateway-reconcile", () ->
                reconcileBatch());
    }

    @Transactional
    void reconcileBatch() {
        var payments = paymentRepository.findStuckInitiatedPayments(
                OffsetDateTime.now().minusMinutes(10), PageRequest.of(0, 100));
        for (Payment payment : payments) {
            try {
                PaymentGateway gateway = paymentService.resolveGateway(payment.getGateway());
                String gatewayId = payment.getPaymentId();
                if ((gatewayId == null || gatewayId.isBlank())
                        && "stripe".equalsIgnoreCase(payment.getGateway())) {
                    gatewayId = payment.getGatewayOrderId();
                }
                if (gatewayId == null || gatewayId.isBlank()) {
                    continue;
                }
                String status = gateway.fetchPaymentStatus(gatewayId);
                if ("captured".equalsIgnoreCase(status)
                        || "succeeded".equalsIgnoreCase(status)
                        || "completed".equalsIgnoreCase(status)) {
                    Payment locked = paymentRepository.findByIdWithLock(payment.getId()).orElse(payment);
                    if (locked.getStatus() == PaymentStatus.INITIATED) {
                        locked.setStatus(PaymentStatus.ESCROWED);
                        paymentRepository.save(locked);
                        log.info("Reconciled initiated payment {} as ESCROWED", locked.getId());
                    }
                }
            } catch (Exception ex) {
                log.warn("Failed to reconcile payment {}", payment.getId(), ex);
            }
        }
    }
}
