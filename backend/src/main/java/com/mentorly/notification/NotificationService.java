package com.mentorly.notification;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;

/**
 * Service implementing notification business logic.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private final AppNotificationRepository notificationRepository;
    private final UserRepository userRepository;
    private final NotificationPreferenceRepository preferenceRepository;
    private final EmailNotificationService emailNotificationService;
    private final NotificationWebSocketHandler webSocketHandler;

    /**
     * STOMP transport for real-time delivery. The legacy raw WebSocket handler above is
     * still fed until the old clients are retired, so both transports stay in sync.
     * <p>
     * Resolved lazily: {@link SimpMessagingTemplate} depends on the message-broker
     * configuration, which itself depends on the STOMP interceptor and therefore on the
     * chat service, which depends on this service. Injecting the template directly would
     * close that cycle and fail context startup.
     */
    private final ObjectProvider<SimpMessagingTemplate> messagingTemplateProvider;

    /**
     * Sends a single notification through the full pipeline (DB persist +
     * WebSocket push + preference-gated email). Overload used by broadcast
     * campaigns passes delivery metadata (priority, action button, expiry,
     * broadcast id) through to the persisted row.
     */
    public void notifyUser(Long userId, String type, String title, String message, Long referenceId) {
        notifyUser(userId, type, title, message, referenceId, null, null, null, null, null);
    }

    public void notifyUser(Long userId, String type, String title, String message, Long referenceId,
            Long broadcastId, String priority, String actionUrl, String actionButtonText,
            java.time.OffsetDateTime expiresAt) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        AppNotification notification = new AppNotification();
        notification.setUser(user);
        notification.setType(type);
        notification.setTitle(title);
        notification.setMessage(message);
        notification.setReferenceId(referenceId);
        notification.setBroadcastId(broadcastId);
        notification.setPriority(priority == null || priority.isBlank() ? "MEDIUM" : priority);
        notification.setActionUrl(actionUrl);
        notification.setActionButtonText(actionButtonText);
        notification.setExpiresAt(expiresAt);
        notificationRepository.save(notification);

        deliverAfterCommit(userId, user, notification);

        NotificationPreference preference = getOrCreatePreference(user);
        if (shouldSendEmail(preference, user.getRole(), type)) {
            emailNotificationService.sendNotificationEmail(
                    user,
                    "Mentorly: " + title,
                    message + "\n\nType: " + type + "\nReference: " + (referenceId == null ? "n/a" : referenceId));
        }
    }

    /**
     * Pushes a persisted notification to the live transports, but only after the
     * caller's transaction commits.
     *
     * <p>{@code notifyUser} is called from inside transactional business methods
     * (booking accepted, payment escrowed, dispute filed…). The row is not
     * committed at that point, so pushing immediately could announce an event
     * that then rolls back, and a client that reacts by refetching would read the
     * pre-commit state. Deferring to {@code afterCommit} makes the push mean what
     * it says. Callers with no transaction have nothing to wait for, so the push
     * is immediate there.
     */
    private void deliverAfterCommit(Long userId, User user, AppNotification notification) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    pushToTransports(userId, user, notification);
                }
            });
            return;
        }
        pushToTransports(userId, user, notification);
    }

    /**
     * Delivers one notification over both live transports. A failing push is
     * logged and swallowed: real-time delivery must never fail the notification
     * itself, which is already persisted at this point.
     */
    private void pushToTransports(Long userId, User user, AppNotification notification) {
        // Legacy raw WebSocket handler, still fed until the old clients retire.
        try {
            webSocketHandler.broadcastToUser(userId, notification);
        } catch (RuntimeException ex) {
            log.warn("Failed to push WebSocket notification for userId={}: {}", userId, ex.getMessage());
        }

        // The same payload over STOMP. The user destination name is the account
        // email, which must match the Principal#getName() installed on the STOMP
        // CONNECT frame.
        try {
            SimpMessagingTemplate messagingTemplate = messagingTemplateProvider.getIfAvailable();
            if (messagingTemplate != null) {
                messagingTemplate.convertAndSendToUser(
                        user.getEmail(),
                        "/queue/notifications",
                        NotificationWebSocketHandler.NotificationPayload.from(notification));
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to push STOMP notification for userId={}: {}", userId, ex.getMessage());
        }
    }

    public void notifyUsers(Collection<Long> userIds, String type, String title, String message, Long referenceId) {
        userIds.stream().distinct().forEach(userId -> notifyUser(userId, type, title, message, referenceId));
    }

    /**
     * Sends a notification to all enabled admin users.
     */
    public void notifyAdmins(String type, String title, String message, Long referenceId) {
        java.util.List<Long> adminIds = userRepository.findByRoleAndEnabledTrueOrderByLastActiveAtDesc(
                        UserRole.ADMIN).stream()
                .map(User::getId)
                .toList();
        if (!adminIds.isEmpty()) {
            notifyUsers(adminIds, type, title, message, referenceId);
        }
    }

    public NotificationPreference getOrCreatePreference(User user) {
        return preferenceRepository.findByUserId(user.getId()).orElseGet(() -> {
            NotificationPreference preference = new NotificationPreference();
            preference.setUser(user);
            return preferenceRepository.save(preference);
        });
    }

    public NotificationPreference updatePreference(
            User user,
            boolean emailEnabled,
            boolean bookingUpdates,
            boolean sessionAnnouncements,
            boolean reviewAlerts,
            boolean certificationAlerts,
            boolean roleChangeAlerts) {
        NotificationPreference preference = getOrCreatePreference(user);
        preference.setEmailEnabled(emailEnabled);
        preference.setBookingUpdates(bookingUpdates);
        preference.setSessionAnnouncements(sessionAnnouncements);
        preference.setReviewAlerts(reviewAlerts);
        preference.setCertificationAlerts(certificationAlerts);
        preference.setRoleChangeAlerts(roleChangeAlerts);
        return preferenceRepository.save(preference);
    }

    private static boolean shouldSendEmail(NotificationPreference preference, UserRole role, String type) {
        if (!preference.isEmailEnabled()) {
            return false;
        }

        if ("BOOKING_CREATED".equals(type) || "BOOKING_STATUS".equals(type) || "WAITLIST_PROMOTION".equals(type)) {
            return preference.isBookingUpdates();
        }
        if ("NEW_SESSION".equals(type) && role == UserRole.LEARNER) {
            return preference.isSessionAnnouncements();
        }
        if (("REVIEW_SUBMITTED".equals(type) || "NEW_REVIEW".equals(type)) && role == UserRole.MENTOR) {
            return preference.isReviewAlerts();
        }
        if ("CERTIFICATION_EARNED".equals(type)) {
            return preference.isCertificationAlerts();
        }
        if ("ROLE_SWITCHED".equals(type)) {
            return preference.isRoleChangeAlerts();
        }
        return true;
    }
}
