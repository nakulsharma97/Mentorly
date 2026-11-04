package com.mentorly.chat;

import com.mentorly.config.JwtStompChannelInterceptor;
import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import java.util.HashMap;
import java.util.Map;

/**
 * STOMP controller handling chat operations dispatched by STOMP frames.
 * <p>
 * Destination layout (prefixes configured in
 * {@link com.mentorly.config.StompWebSocketConfig}):
 * <ul>
 *   <li>{@code /app/chat.send} → send a text message</li>
 *   <li>{@code /app/chat.typing} → send a typing indicator</li>
 *   <li>{@code /app/chat.read} → mark messages as read</li>
 *   <li>{@code /app/chat.react} → toggle an emoji reaction</li>
 *   <li>{@code /app/chat.delete} → delete a message</li>
 *   <li>{@code /app/chat.edit} → edit a message</li>
 * </ul>
 * <p>
 * Every handler receives the frame <em>body</em> as the payload map (Spring deserializes
 * it with the configured message converter) and the authenticated sender from the STOMP
 * session principal installed by {@link JwtStompChannelInterceptor}; client-supplied
 * identity is never read.
 * <p>
 * The controller delegates to {@link ChatService}, which enforces booking/conversation
 * membership, blocked-user and enabled-user checks. Those service methods are
 * transactional themselves, so by the time control returns here the write is committed
 * and the broadcast below cannot announce a message that was later rolled back.
 * <p>
 * Authorization failures and malformed frames are reported on the sender's
 * {@code /user/queue/errors} destination and swallowed, so one bad frame does not tear
 * down the WebSocket session (which would force an unnecessary reconnect).
 * <p>
 * The existing REST controller ({@code /api/v1/chat}) continues to call the same
 * {@code ChatService}.
 *
 * @see ChatService
 * @see com.mentorly.config.StompWebSocketConfig
 */
@Slf4j
@Controller
@RequiredArgsConstructor
public class ChatStompController {

    private final ChatService chatService;
    private final SimpMessagingTemplate messagingTemplate;

    // ── Send a text message ────────────────────────────────────────────────

    /**
     * Sends a text message from the authenticated user to a booking or direct
     * conversation and broadcasts it to the matching topic.
     *
     * @param sender the authenticated user (installed on CONNECT)
     * @param payload {@code bookingId} or {@code conversationId}, plus {@code content}
     * @return the persisted message view, or {@code null} when the frame was rejected
     */
    @MessageMapping("/chat.send")
    public ChatService.ChatMessageView send(
            @AuthenticationPrincipal User sender,
            SimpMessageHeaderAccessor headerAccessor,
            @Payload Map<String, Object> payload) {

        try {
            Long bookingId = longValue(payload, "bookingId");
            Long conversationId = longValue(payload, "conversationId");
            String content = stringValue(payload, "content");

            if (bookingId != null && conversationId != null) {
                throw new IllegalArgumentException("Specify only bookingId or conversationId");
            }

            if (bookingId != null) {
                ChatService.ChatMessageView saved = chatService.createMessage(sender, bookingId, content);
                messagingTemplate.convertAndSend(
                        "/topic/booking." + bookingId,
                        frame("TEXT", saved));
                return saved;
            }
            if (conversationId != null) {
                ChatService.DirectMessageView saved =
                        chatService.sendDirectMessage(sender, conversationId, content);
                messagingTemplate.convertAndSend(
                        "/topic/conversation." + conversationId,
                        frame("TEXT", saved));
                return toChatMessageView(saved);
            }
            throw new IllegalArgumentException("Missing bookingId or conversationId in payload");
        } catch (RuntimeException ex) {
            reject(headerAccessor, sender, ex);
            return null;
        }
    }

    // ── Typing indicator ───────────────────────────────────────────────────────

    /**
     * Broadcasts a typing indicator. Ephemeral: nothing is persisted and the sender never
     * receives their own indicator.
     */
    @MessageMapping("/chat.typing")
    public void typing(
            @AuthenticationPrincipal User sender,
            SimpMessageHeaderAccessor headerAccessor,
            @Payload Map<String, Object> payload) {

        try {
            Long bookingId = longValue(payload, "bookingId");
            Long conversationId = longValue(payload, "conversationId");

            if (bookingId != null && conversationId != null) {
                throw new IllegalArgumentException("Specify only bookingId or conversationId");
            }

            Map<String, Object> indicator = new HashMap<>();
            indicator.put("type", "TYPING");
            indicator.put("typingUserEmail", sender.getEmail());
            indicator.put("typingUserName", sender.getDisplayUsername());

            if (bookingId != null) {
                // Membership is enforced here: typing frames are the one chat
                // operation that never reaches a membership-checking service method.
                chatService.ensureParticipantByBookingId(sender.getId(), bookingId);
                indicator.put("bookingId", bookingId);
                messagingTemplate.convertAndSend("/topic/booking." + bookingId + "/typing", indicator);
            } else if (conversationId != null) {
                chatService.ensureParticipantInConversation(sender.getId(), conversationId);
                indicator.put("conversationId", conversationId);
                messagingTemplate.convertAndSend(
                        "/topic/conversation." + conversationId + "/typing", indicator);
            } else {
                throw new IllegalArgumentException("Missing bookingId or conversationId in payload");
            }
        } catch (RuntimeException ex) {
            reject(headerAccessor, sender, ex);
        }
    }

    // ── Mark read ──────────────────────────────────────────────────────────────

    /** Marks the conversation's messages as read and broadcasts a read receipt. */
    @MessageMapping("/chat.read")
    public void read(
            @AuthenticationPrincipal User sender,
            SimpMessageHeaderAccessor headerAccessor,
            @Payload Map<String, Object> payload) {

        try {
            Long bookingId = longValue(payload, "bookingId");
            Long conversationId = longValue(payload, "conversationId");

            if (bookingId != null && conversationId != null) {
                throw new IllegalArgumentException("Specify only bookingId or conversationId");
            }

            if (bookingId != null) {
                requirePositive(bookingId, "bookingId");
                chatService.markAllAsRead(bookingId, sender.getEmail());
                messagingTemplate.convertAndSend(
                        "/topic/booking." + bookingId,
                        Map.of("type", "READ_ACK", "readByEmail", sender.getEmail()));
            } else if (conversationId != null) {
                requirePositive(conversationId, "conversationId");
                chatService.markDirectMessagesAsRead(conversationId, sender.getEmail());
                messagingTemplate.convertAndSend(
                        "/topic/conversation." + conversationId,
                        Map.of("type", "READ_ACK", "readByEmail", sender.getEmail()));
            } else {
                throw new IllegalArgumentException("Missing bookingId or conversationId in payload");
            }
        } catch (RuntimeException ex) {
            reject(headerAccessor, sender, ex);
        }
    }

    // ── Reaction ───────────────────────────────────────────────────────────────

    /** Toggles an emoji reaction on a direct message and broadcasts the updated message. */
    @MessageMapping("/chat.react")
    public ChatService.DirectMessageView react(
            @AuthenticationPrincipal User sender,
            SimpMessageHeaderAccessor headerAccessor,
            @Payload Map<String, Object> payload) {

        try {
            Long conversationId = longValue(payload, "conversationId");
            Long messageId = longValue(payload, "messageId");
            String emoji = stringValue(payload, "emoji");

            if (conversationId == null || messageId == null || emoji == null || emoji.isBlank()) {
                throw new IllegalArgumentException("Missing conversationId, messageId, or emoji");
            }
            requirePositive(conversationId, "conversationId");

            ChatService.DirectMessageView updated =
                    chatService.toggleReaction(sender, conversationId, messageId, emoji);
            messagingTemplate.convertAndSend(
                    "/topic/conversation." + conversationId,
                    frame("REACTION", updated));
            return updated;
        } catch (RuntimeException ex) {
            reject(headerAccessor, sender, ex);
            return null;
        }
    }

    // ── Delete message ─────────────────────────────────────────────────────────

    /** Deletes a message (author only) and broadcasts the deletion. */
    @MessageMapping("/chat.delete")
    public void delete(
            @AuthenticationPrincipal User sender,
            SimpMessageHeaderAccessor headerAccessor,
            @Payload Map<String, Object> payload) {

        try {
            Long bookingId = longValue(payload, "bookingId");
            Long conversationId = longValue(payload, "conversationId");
            Long messageId = longValue(payload, "messageId");

            if (bookingId != null && conversationId != null) {
                throw new IllegalArgumentException("Specify only bookingId or conversationId");
            }
            if (messageId == null) {
                throw new IllegalArgumentException("Missing messageId");
            }

            if (bookingId != null) {
                requirePositive(bookingId, "bookingId");
                chatService.deleteBookingMessage(sender, bookingId, messageId);
                messagingTemplate.convertAndSend(
                        "/topic/booking." + bookingId,
                        Map.of("type", "MESSAGE_DELETED", "messageId", messageId));
                return;
            }
            if (conversationId != null) {
                requirePositive(conversationId, "conversationId");
                chatService.deleteDirectMessage(sender, conversationId, messageId);
                messagingTemplate.convertAndSend(
                        "/topic/conversation." + conversationId,
                        Map.of("type", "MESSAGE_DELETED", "messageId", messageId));
                return;
            }
            throw new IllegalArgumentException("Missing bookingId or conversationId in payload");
        } catch (RuntimeException ex) {
            reject(headerAccessor, sender, ex);
        }
    }

    // ── Edit message ───────────────────────────────────────────────────────────

    /** Edits a message (author only) and broadcasts the updated content. */
    @MessageMapping("/chat.edit")
    public ChatService.ChatMessageView edit(
            @AuthenticationPrincipal User sender,
            SimpMessageHeaderAccessor headerAccessor,
            @Payload Map<String, Object> payload) {

        try {
            Long bookingId = longValue(payload, "bookingId");
            Long conversationId = longValue(payload, "conversationId");
            Long messageId = longValue(payload, "messageId");
            String newContent = stringValue(payload, "content");

            if (bookingId != null && conversationId != null) {
                throw new IllegalArgumentException("Specify only bookingId or conversationId");
            }
            if (messageId == null || newContent == null || newContent.isBlank()) {
                throw new IllegalArgumentException("Missing messageId or content");
            }

            if (bookingId != null) {
                requirePositive(bookingId, "bookingId");
                ChatService.ChatMessageView updated =
                        chatService.editBookingMessage(sender, bookingId, messageId, newContent);
                messagingTemplate.convertAndSend(
                        "/topic/booking." + bookingId,
                        frame("MESSAGE_EDITED", updated));
                return updated;
            }
            if (conversationId != null) {
                requirePositive(conversationId, "conversationId");
                ChatService.DirectMessageView updated =
                        chatService.editDirectMessage(sender, conversationId, messageId, newContent);
                messagingTemplate.convertAndSend(
                        "/topic/conversation." + conversationId,
                        frame("MESSAGE_EDITED", updated));
                return toChatMessageView(updated);
            }
            throw new IllegalArgumentException("Missing bookingId or conversationId in payload");
        } catch (RuntimeException ex) {
            reject(headerAccessor, sender, ex);
            return null;
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Wraps a message view in the {@code {type, message}} envelope the clients expect. */
    private Map<String, Object> frame(String type, Object message) {
        Map<String, Object> frame = new HashMap<>();
        frame.put("type", type);
        frame.put("message", message);
        return frame;
    }

    /**
     * Reports a rejected frame on the sender's error queue. The session stays open so the
     * client can show the error without reconnecting.
     */
    private void reject(SimpMessageHeaderAccessor headerAccessor, User sender, RuntimeException ex) {
        String reason = ex.getMessage() == null ? "Request rejected" : ex.getMessage();
        log.warn("STOMP chat frame rejected: userId={}, reason={}",
                sender == null ? null : sender.getId(), reason);

        String userDestination = sender != null
                ? sender.getEmail()
                : null;
        if (userDestination == null) {
            return;
        }
        try {
            messagingTemplate.convertAndSendToUser(
                    userDestination,
                    "/queue/errors",
                    Map.of("type", "ERROR", "message", reason));
        } catch (RuntimeException publishFailure) {
            log.debug("Failed to publish STOMP error: {}", publishFailure.getMessage());
        }
    }

    /** Converts a direct-message view into the unified chat message shape. */
    private ChatService.ChatMessageView toChatMessageView(ChatService.DirectMessageView directView) {
        return new ChatService.ChatMessageView(
                directView.id() != null ? directView.id() : 0L,
                0L,
                directView.senderId(),
                directView.senderEmail(),
                directView.senderName(),
                directView.senderUsername(),
                directView.senderRole(),
                directView.senderProfileImageUrl(),
                false,
                directView.content(),
                directView.readByRecipient(),
                directView.createdAt());
    }

    /** Reads an optional numeric payload field. */
    private Long longValue(Map<String, Object> payload, String key) {
        if (payload == null) {
            return null;
        }
        Object value = payload.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid " + key + " in payload");
        }
    }

    /** Reads an optional string payload field. */
    private String stringValue(Map<String, Object> payload, String key) {
        if (payload == null) {
            return null;
        }
        Object value = payload.get(key);
        return value == null ? null : value.toString();
    }

    /** Rejects non-positive ids before they reach the service layer. */
    private void requirePositive(Long id, String what) {
        if (id == null || id <= 0) {
            throw new IllegalArgumentException("Invalid " + what);
        }
    }

    /**
     * Kept for source compatibility with callers that resolved the authenticated user id
     * from the session.
     */
    static Long authenticatedUserId(SimpMessageHeaderAccessor accessor) {
        return JwtStompChannelInterceptor.getAuthenticatedUserId(accessor);
    }
}
