package com.mentorly.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentorly.booking.BookingRepository;
import com.mentorly.common.AuditLogRepository;
import com.mentorly.notification.AppNotificationRepository;
import com.mentorly.notification.NotificationBroadcast;
import com.mentorly.notification.NotificationBroadcastRepository;
import com.mentorly.notification.NotificationService;
import com.mentorly.verification.MentorVerificationRequestRepository;
import com.mentorly.session.SessionRepository;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Resolving who a broadcast goes to only needs user ids, but the audience code
 * asked the database for {@code User} entities and mapped them to ids
 * afterwards — {@code findAll()} for the "all users" scope, i.e. every row of
 * the users table with every column hydrated, just to read {@code getId()}.
 *
 * <p>These tests pin the audience to id-only queries so a broadcast stays O(ids)
 * instead of O(users × columns), and so the unbounded "everyone" audience no
 * longer drags the full table through the persistence context.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AdminNotificationAudienceTest {

    @Mock
    private NotificationBroadcastRepository broadcastRepository;
    @Mock
    private AppNotificationRepository appNotificationRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private BookingRepository bookingRepository;
    @Mock
    private SessionRepository sessionRepository;
    @Mock
    private MentorVerificationRequestRepository verificationRepository;
    @Mock
    private NotificationService notificationService;
    @Mock
    private AuditLogRepository auditLogRepository;

    private AdminNotificationService adminNotificationService;

    @BeforeEach
    void setUp() {
        adminNotificationService = new AdminNotificationService(broadcastRepository, appNotificationRepository,
                userRepository, bookingRepository, sessionRepository, verificationRepository,
                notificationService, auditLogRepository, new ObjectMapper());
    }

    @Test
    void theEveryoneAudienceNeverLoadsUserEntities() {
        when(userRepository.findEnabledUserIds()).thenReturn(List.of(11L, 12L, 13L));

        assertEquals(List.of(11L, 12L, 13L), adminNotificationService.resolveAudience(broadcast("ALL")));
        verify(userRepository, never()).findAll();
    }

    @Test
    void aRoleAudienceUsesTheIdQuery() {
        when(userRepository.findEnabledUserIdsByRoleDesc(UserRole.MENTOR)).thenReturn(List.of(21L));

        assertEquals(List.of(21L), adminNotificationService.resolveAudience(broadcast("MENTORS")));
        verify(userRepository, never()).findByRoleAndEnabledTrueOrderByLastActiveAtDesc(any());
    }

    @Test
    void anUnknownScopeFallsBackToTheEveryoneIdQuery() {
        when(userRepository.findEnabledUserIds()).thenReturn(List.of(31L, 32L));

        assertEquals(List.of(31L, 32L), adminNotificationService.resolveAudience(broadcast("SOMETHING_NEW")));
        verify(userRepository, never()).findAll();
    }

    private static NotificationBroadcast broadcast(String scope) {
        NotificationBroadcast broadcast = new NotificationBroadcast();
        broadcast.setTargetScope(scope);
        return broadcast;
    }
}
