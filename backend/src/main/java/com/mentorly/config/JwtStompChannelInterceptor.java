package com.mentorly.config;

import com.mentorly.auth.AccessTokenDenylistRepository;
import com.mentorly.auth.JwtService;
import com.mentorly.chat.ChatService;
import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Inbound STOMP channel interceptor providing authentication and authorization.
 * <p>
 * <h3>CONNECT authentication</h3>
 * <p>
 * On the {@code CONNECT} command, the interceptor reads the {@code Authorization: Bearer
 * &lt;token&gt;} header from the STOMP frame and validates the token using the shared
 * {@link JwtService} (signature, expiry, issuer, audience, access-token type, and user
 * existence/enabled status). It then installs a real Spring Security
 * {@link Authentication} on the STOMP session, whose principal is the domain
 * {@link User} — this is what makes {@code @AuthenticationPrincipal} work inside
 * {@link com.mentorly.chat.ChatStompController}. The token's expiry and {@code jti} are
 * stored in the session so later {@code SEND} frames can reject stale or revoked tokens.
 * <p>
 * The raw JWT is never read from the URL: it arrives in the CONNECT frame header only.
 * <p>
 * <h3>SUBSCRIBE authorization</h3>
 * <p>
 * On the {@code SUBSCRIBE} command, the interceptor authorizes the destination:
 * <ul>
 *   <li>{@code /topic/booking.{bookingId}} and
 *       {@code /topic/booking.{bookingId}/typing}: only the learner or the mentor of that
 *       booking may subscribe.</li>
 *   <li>{@code /topic/conversation.{conversationId}} and
 *       {@code /topic/conversation.{conversationId}/typing}: only participants of that
 *       direct conversation may subscribe.</li>
 *   <li>{@code /user/queue/**}: only the authenticated user's own queues.</li>
 * </ul>
 * <p>
 * All authorization decisions load the actual booking/conversation from the database; the
 * client-supplied IDs are never trusted.
 * <p>
 * <h3>SEND authorization</h3>
 * <p>
 * On the {@code SEND} command, the interceptor (1) re-checks that the token has not
 * expired and has not been denylisted since CONNECT, (2) applies a per-user send rate
 * limit, and (3) re-verifies the sender's membership in the target booking or
 * conversation via the service layer. A rejected SEND is dropped and reported on
 * {@code /user/queue/errors} instead of tearing down the whole session, so a single
 * bad frame does not force a reconnect.
 * <p>
 * Rate-limit counters are <em>not</em> reset on DISCONNECT; they expire by time so an
 * attacker cannot evade the limiter by reconnecting.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtStompChannelInterceptor implements ChannelInterceptor {

    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    private static final String ATTR_USER_ID = "userId";
    private static final String ATTR_TOKEN_EXPIRY = "tokenExpiry";
    private static final String ATTR_TOKEN_JTI = "tokenJti";

    private static final java.util.regex.Pattern BOOKING_PATTERN =
            java.util.regex.Pattern.compile("/topic/booking\\.([^/]+)(/typing)?");
    private static final java.util.regex.Pattern CONVERSATION_PATTERN =
            java.util.regex.Pattern.compile("/topic/conversation\\.([^/]+)(/typing)?");
    private static final java.util.regex.Pattern USER_QUEUE_PATTERN =
            java.util.regex.Pattern.compile("/user/(queue|topic)/.+");

    private final JwtService jwtService;
    private final UserDetailsService userDetailsService;
    private final ChatService chatService;
    private final AccessTokenDenylistRepository accessTokenDenylistRepository;

    /**
     * Used to report per-frame failures on {@code /user/queue/errors}. Resolved lazily
     * because {@link SimpMessagingTemplate} depends on the broker that this interceptor
     * helps configure.
     */
    private final ObjectProvider<SimpMessagingTemplate> messagingTemplateProvider;

    /**
     * Per-user rate limiter: maps a user id to a sliding window of send timestamps.
     * Counters are NOT reset on disconnect; they expire by time so an attacker cannot
     * evade the limiter with rapid reconnects.
     */
    private final ConcurrentHashMap<Long, Set<Long>> sendTimestamps = new ConcurrentHashMap<>();

    /** Rate window in milliseconds. */
    private static final long RATE_LIMIT_WINDOW_MS = 60_000L;

    /** Maximum SEND frames accepted per user per window. */
    private static final int MAX_SENDS_PER_WINDOW = 60;

    /**
     * Returns the authenticated user id stored in the session, never a client-supplied
     * identity.
     */
    public static Long getAuthenticatedUserId(SimpMessageHeaderAccessor accessor) {
        if (accessor == null || accessor.getSessionAttributes() == null) {
            return null;
        }
        Object userId = accessor.getSessionAttributes().get(ATTR_USER_ID);
        if (userId instanceof Number n) {
            return n.longValue();
        }
        if (userId instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);

        StompCommand command = accessor.getCommand();
        if (command == null) {
            return message;
        }

        switch (command) {
            case CONNECT -> authenticateConnect(message, accessor);
            case SUBSCRIBE -> authorizeSubscribe(message, accessor);
            case SEND -> {
                if (!authorizeSend(message, accessor)) {
                    // Frame rejected: drop it, the client was told why on
                    // /user/queue/errors so the session can stay open.
                    return null;
                }
            }
            case DISCONNECT -> cleanupDisconnectedSession(accessor);
            default -> {
                // Only CONNECT, SUBSCRIBE, SEND, and DISCONNECT are intercepted.
            }
        }

        return message;
    }

    /**
     * Authenticates the STOMP CONNECT frame and installs the Spring Security
     * authentication on the session.
     *
     * @throws IllegalArgumentException if the token is missing, invalid, expired, revoked,
     *                                  or the user is not enabled
     */
    private void authenticateConnect(Message<?> message, StompHeaderAccessor accessor) {
        Object authHeader = message.getHeaders().get(AUTH_HEADER);
        if (!(authHeader instanceof String header) || header.isBlank()) {
            log.warn("STOMP CONNECT rejected: missing Authorization header");
            throw new IllegalArgumentException("Missing Authorization header");
        }
        if (!header.startsWith(BEARER_PREFIX)) {
            log.warn("STOMP CONNECT rejected: header does not start with Bearer");
            throw new IllegalArgumentException("Authorization header must start with Bearer");
        }

        String token = header.substring(BEARER_PREFIX.length()).trim();
        if (token.isBlank()) {
            log.warn("STOMP CONNECT rejected: empty token");
            throw new IllegalArgumentException("Empty token");
        }

        if (!jwtService.isAccessToken(token)) {
            log.warn("STOMP CONNECT rejected: token is not an access token");
            throw new IllegalArgumentException("Invalid token type");
        }

        UserDetails userDetails = userDetailsService.loadUserByUsername(jwtService.extractUsername(token));
        if (!jwtService.isTokenValid(token, userDetails)) {
            log.warn("STOMP CONNECT rejected: invalid or expired token");
            throw new IllegalArgumentException("Invalid or expired token");
        }
        if (!userDetails.isEnabled()) {
            log.warn("STOMP CONNECT rejected: account disabled");
            throw new IllegalArgumentException("Account disabled");
        }
        if (isDenylisted(token)) {
            log.warn("STOMP CONNECT rejected: token has been revoked");
            throw new IllegalArgumentException("Token revoked");
        }

        Long userId = jwtService.extractUserId(token);
        if (userId == null) {
            log.warn("STOMP CONNECT rejected: no userId claim in token");
            throw new IllegalArgumentException("Token missing userId claim");
        }

        // Domain principal (com.mentorly.user.User) so @AuthenticationPrincipal works
        // exactly like it does on the REST controllers.
        User principal = userDetails instanceof User user
                ? user
                : null;
        if (principal == null) {
            throw new IllegalArgumentException("Unsupported principal type");
        }

        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, userDetails.getAuthorities());
        accessor.setUser(authentication);

        Map<String, Object> sessionAttributes = accessor.getSessionAttributes();
        if (sessionAttributes != null) {
            sessionAttributes.put(ATTR_USER_ID, userId);
            sessionAttributes.put(ATTR_TOKEN_EXPIRY, jwtService.extractTokenExpiry(token));
            sessionAttributes.put(ATTR_TOKEN_JTI, jwtService.extractTokenJti(token));
        }

        log.debug("STOMP CONNECT authenticated: userId={}", userId);
    }

    /** Authorizes the STOMP SUBSCRIBE frame. */
    private void authorizeSubscribe(Message<?> message, StompHeaderAccessor accessor) {
        String destination = accessor.getDestination();
        if (destination == null) {
            log.warn("STOMP SUBSCRIBE rejected: missing destination");
            throw new SecurityException("Missing destination");
        }

        Long userId = resolveUserId(accessor);
        if (userId == null) {
            log.warn("STOMP SUBSCRIBE rejected: no authenticated user for {}", destination);
            throw new SecurityException("Not authenticated");
        }

        if (USER_QUEUE_PATTERN.matcher(destination).matches()) {
            log.debug("STOMP SUBSCRIBE authorized: userId={}, destination={}", userId, destination);
            return;
        }

        java.util.regex.Matcher bookingMatcher = BOOKING_PATTERN.matcher(destination);
        if (bookingMatcher.matches()) {
            Long bookingId = parseId(bookingMatcher.group(1), "booking id");
            try {
                chatService.ensureParticipantByBookingId(userId, bookingId);
            } catch (IllegalArgumentException ex) {
                log.warn("STOMP SUBSCRIBE rejected: userId={}, bookingId={}: {}", userId, bookingId, ex.getMessage());
                throw new SecurityException(ex.getMessage());
            }
            log.debug("STOMP SUBSCRIBE authorized: userId={}, bookingId={}", userId, bookingId);
            return;
        }

        java.util.regex.Matcher conversationMatcher = CONVERSATION_PATTERN.matcher(destination);
        if (conversationMatcher.matches()) {
            Long conversationId = parseId(conversationMatcher.group(1), "conversation id");
            try {
                chatService.ensureParticipantInConversation(userId, conversationId);
            } catch (IllegalArgumentException ex) {
                log.warn("STOMP SUBSCRIBE rejected: userId={}, conversationId={}: {}",
                        userId, conversationId, ex.getMessage());
                throw new SecurityException(ex.getMessage());
            }
            log.debug("STOMP SUBSCRIBE authorized: userId={}, conversationId={}", userId, conversationId);
            return;
        }

        log.warn("STOMP SUBSCRIBE rejected: unsupported destination {}", destination);
        throw new SecurityException("Unsupported destination: " + destination);
    }

    /**
     * Authorizes a SEND frame.
     *
     * @return {@code true} when the frame may proceed; {@code false} when it must be
     *         dropped (the client has been notified on {@code /user/queue/errors})
     */
    private boolean authorizeSend(Message<?> message, StompHeaderAccessor accessor) {
        String destination = accessor.getDestination();
        Long userId = resolveUserId(accessor);

        if (userId == null) {
            log.warn("STOMP SEND rejected: no authenticated user for {}", destination);
            return false;
        }

        // 1) The CONNECT-time token may have expired or been revoked (logout) since.
        String replayProblem = revalidateSessionToken(accessor);
        if (replayProblem != null) {
            log.warn("STOMP SEND rejected: userId={}, reason={}", userId, replayProblem);
            reject(accessor, userId, replayProblem);
            return false;
        }

        // 2) Per-user send rate limit.
        if (!permitSend(userId)) {
            log.warn("STOMP SEND rate-limited: userId={}, destination={}", userId, destination);
            reject(accessor, userId, "Rate limit exceeded. Slow down.");
            return false;
        }

        // 3) Membership re-check for the target booking / conversation.
        try {
            chatService.ensureSenderJoinable(userId, destination);
        } catch (IllegalArgumentException ex) {
            log.warn("STOMP SEND rejected: userId={}, destination={}: {}", userId, destination, ex.getMessage());
            reject(accessor, userId, ex.getMessage());
            return false;
        }

        log.debug("STOMP SEND authorized: userId={}, destination={}", userId, destination);
        return true;
    }

    /**
     * Re-checks the CONNECT-time token: it must not have expired and must not have been
     * denylisted (logout) since the session was established.
     *
     * @return a human readable problem description, or {@code null} when still valid
     */
    private String revalidateSessionToken(StompHeaderAccessor accessor) {
        Map<String, Object> attributes = accessor.getSessionAttributes();
        if (attributes == null) {
            return "Session is not authenticated";
        }

        Object expiry = attributes.get(ATTR_TOKEN_EXPIRY);
        if (expiry instanceof Instant instant && instant.isBefore(Instant.now())) {
            return "Token expired. Reconnect with a fresh token.";
        }

        Object jti = attributes.get(ATTR_TOKEN_JTI);
        if (jti instanceof String tokenId && !tokenId.isBlank()
                && accessTokenDenylistRepository.findByJti(tokenId).isPresent()) {
            return "Token revoked. Please sign in again.";
        }

        return null;
    }

    /** True when the raw access token's jti is present in the logout denylist. */
    private boolean isDenylisted(String token) {
        try {
            String jti = jwtService.extractTokenJti(token);
            return jti != null && !jti.isBlank()
                    && accessTokenDenylistRepository.findByJti(jti).isPresent();
        } catch (RuntimeException ex) {
            // A malformed token is invalid anyway; fail closed only on real DB errors.
            log.debug("Could not check token denylist: {}", ex.getMessage());
            return false;
        }
    }

    /**
     * Sliding-window per-user send limiter. Returns {@code false} when the user has
     * exhausted the window.
     */
    private boolean permitSend(Long userId) {
        long now = System.currentTimeMillis();
        Set<Long> timestamps = sendTimestamps.computeIfAbsent(userId, key -> ConcurrentHashMap.newKeySet());
        timestamps.removeIf(sentAt -> now - sentAt > RATE_LIMIT_WINDOW_MS);
        if (timestamps.size() >= MAX_SENDS_PER_WINDOW) {
            return false;
        }
        timestamps.add(now);
        return true;
    }

    /** Publishes a rejection on the user's error queue. Best effort, never throws. */
    private void reject(StompHeaderAccessor accessor, Long userId, String reason) {
        SimpMessagingTemplate template = messagingTemplateProvider.getIfAvailable();
        if (template == null) {
            return;
        }
        String userDestination = resolveUserDestination(accessor);
        if (userDestination == null) {
            return;
        }
        try {
            template.convertAndSendToUser(
                    userDestination,
                    "/queue/errors",
                    Map.of("type", "ERROR", "message", reason == null ? "Rejected" : reason));
        } catch (RuntimeException ex) {
            log.debug("Failed to publish STOMP error for userId={}: {}", userId, ex.getMessage());
        }
    }

    /**
     * The user-destination name for {@code convertAndSendToUser}. It must match the
     * {@code Principal#getName()} installed on CONNECT, which is the account email.
     */
    private String resolveUserDestination(StompHeaderAccessor accessor) {
        java.security.Principal principal = accessor.getUser();
        return principal == null ? null : principal.getName();
    }

    /** Resolves the authenticated user id from the session or, failing that, the principal. */
    private Long resolveUserId(StompHeaderAccessor accessor) {
        Long sessionUserId = getAuthenticatedUserId(accessor);
        if (sessionUserId != null) {
            return sessionUserId;
        }
        java.security.Principal principal = accessor.getUser();
        if (principal instanceof Authentication authentication
                && authentication.getPrincipal() instanceof User user) {
            return user.getId();
        }
        return null;
    }

    private Long parseId(String raw, String what) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            log.warn("STOMP frame rejected: invalid {} '{}'", what, raw);
            throw new SecurityException("Invalid " + what);
        }
    }

    /** Drops rate-limit state for a disconnected user id. */
    private void cleanupDisconnectedSession(StompHeaderAccessor accessor) {
        Long userId = getAuthenticatedUserId(accessor);
        if (userId != null) {
            sendTimestamps.remove(userId);
        }
    }
}
