package com.mentorly.payment;

import com.mentorly.common.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * Makes interrupted webhook deliveries retryable after the provider retries.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WebhookEventReconciler {

    private static final String SCHEDULER_LOCK = "webhook-event-reconcile";

    private final WebhookEventRepository webhookEventRepository;
    private final SchedulerLockService schedulerLockService;

    @Scheduled(fixedDelayString = "${app.payment.webhook-reconcile-ms:60000}")
    public void reconcileStaleProcessingEvents() {
        schedulerLockService.runIfLeader(SCHEDULER_LOCK, () -> {
            int failed = webhookEventRepository.failStaleProcessingEvents(OffsetDateTime.now().minusMinutes(5));
            if (failed > 0) {
                log.warn("Marked {} stale webhook event(s) retryable", failed);
            }
        });
    }
}
