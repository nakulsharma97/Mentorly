package com.mentorly.messaging;

import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The endpoint declares {@code page}/{@code size}, so it must pass them through:
 * it used to call the no-arg overload, which always served page 0 and made every
 * pending request past the first page unreachable.
 */
class MessageRequestControllerTest {

    private final MessageRequestService service = mock(MessageRequestService.class);
    private final MessageRequestController controller = new MessageRequestController(service);

    private final User user = user();

    @Test
    void listPassesTheRequestedPageAndSize() {
        when(service.listPendingRequests(user, 2, 25)).thenReturn(List.of());

        controller.listPending(user, 2, 25);

        verify(service).listPendingRequests(user, 2, 25);
        verify(service, never()).listPendingRequests(user);
    }

    private static User user() {
        User user = new User();
        user.setId(11L);
        user.setRole(UserRole.LEARNER);
        user.setFullName("Learner One");
        return user;
    }
}
