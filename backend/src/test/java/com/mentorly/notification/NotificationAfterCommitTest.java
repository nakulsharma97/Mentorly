package com.mentorly.notification;

import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A notification is a promise about something that has happened. When
 * {@code notifyUser} runs inside the caller's transaction (booking accepted,
 * payment escrowed, dispute filed…) the row is not committed yet, so pushing it
 * to the socket immediately means a rollback leaves both parties looking at an
 * alert for an event that never occurred — and a client that reacts by
 * refetching can read the pre-commit state.
 *
 * <p>{@code ChatService} already defers its broadcasts to
 * {@code @TransactionalEventListener(AFTER_COMMIT)}; these tests pin the same
 * rule for the notification pipeline.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NotificationAfterCommitTest {

    @Mock
    private AppNotificationRepository notificationRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private NotificationPreferenceRepository preferenceRepository;
    @Mock
    private EmailNotificationService emailNotificationService;
    @Mock
    private NotificationWebSocketHandler webSocketHandler;
    @Mock
    private ObjectProvider<SimpMessagingTemplate> messagingTemplateProvider;

    private NotificationService notificationService;
    private User user;

    @BeforeEach
    void setUp() {
        user = new User();
        user.setId(7L);
        user.setEmail("mentor@example.com");
        user.setRole(com.mentorly.user.UserRole.MENTOR);

        notificationService = new NotificationService(notificationRepository, userRepository,
                preferenceRepository, emailNotificationService, webSocketHandler, messagingTemplateProvider);

        when(userRepository.findById(7L)).thenReturn(Optional.of(user));
        when(notificationRepository.save(any(AppNotification.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(messagingTemplateProvider.getIfAvailable()).thenReturn(null);
        NotificationPreference preference = new NotificationPreference();
        preference.setUser(user);
        when(preferenceRepository.findByUserId(anyLong())).thenReturn(Optional.of(preference));
    }

    @AfterEach
    void clearTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void thePushWaitsForTheCommit() {
        TransactionSynchronizationManager.initSynchronization();

        notificationService.notifyUser(7L, "BOOKING_ACCEPTED", "Booking accepted", "Accepted", 42L);

        verify(webSocketHandler, never()).broadcastToUser(anyLong(), any());
    }

    @Test
    void thePushHappensOnceTheTransactionCommits() {
        TransactionSynchronizationManager.initSynchronization();

        notificationService.notifyUser(7L, "BOOKING_ACCEPTED", "Booking accepted", "Accepted", 42L);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        verify(webSocketHandler).broadcastToUser(eq(7L), any());
    }

    @Test
    void aRolledBackTransactionNeverPushes() {
        TransactionSynchronizationManager.initSynchronization();

        notificationService.notifyUser(7L, "BOOKING_ACCEPTED", "Booking accepted", "Accepted", 42L);
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(webSocketHandler, never()).broadcastToUser(anyLong(), any());
    }

    @Test
    void notificationsOutsideATransactionStillPushImmediately() {
        // No active transaction: there is no commit to wait for, and the row is
        // already written, so waiting would drop the notification entirely.
        notificationService.notifyUser(7L, "ADMIN_BROADCAST", "Hello", "Body", null);

        verify(webSocketHandler).broadcastToUser(eq(7L), any());
    }
}
