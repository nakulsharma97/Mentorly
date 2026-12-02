package com.mentorly.payment;

import com.mentorly.common.SchedulerLockService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class WebhookEventReconcilerTest {

    @Mock
    private WebhookEventRepository webhookEventRepository;

    @Mock
    private SchedulerLockService schedulerLockService;

    @InjectMocks
    private WebhookEventReconciler reconciler;

    @Test
    void reconcilesStaleProcessingEventsUnderSchedulerLock() {
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(1)).run();
            return true;
        }).when(schedulerLockService).runIfLeader(eq("webhook-event-reconcile"), any(Runnable.class));

        OffsetDateTime before = OffsetDateTime.now().minusMinutes(5);
        reconciler.reconcileStaleProcessingEvents();

        ArgumentCaptor<OffsetDateTime> cutoffCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(schedulerLockService).runIfLeader(eq("webhook-event-reconcile"), any(Runnable.class));
        verify(webhookEventRepository).failStaleProcessingEvents(cutoffCaptor.capture());
        assertTrue(cutoffCaptor.getValue().isBefore(before.plusSeconds(1)));
        assertTrue(cutoffCaptor.getValue().isAfter(before.minusSeconds(1)));
    }
}
