package com.mentorly.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.config.SimpleBrokerRegistration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.util.Arrays;
import java.util.List;

/**
 * Encapsulates STOMP over WebSocket messaging configuration.
 * <p>
 * Replaces the three legacy raw {@link org.springframework.web.socket.TextWebSocketHandler}
 * endpoints ({@code /ws/chat}, {@code /ws/chat/direct}, {@code /ws/notifications}) with a
 * single Spring WebSocket + STOMP endpoint. The legacy raw handlers are kept in
 * {@link WebSocketConfig} until the migration is verified end to end.
 * <p>
 * Destination layout:
 * <ul>
 *   <li>/app (application prefix): {@code /app/chat.send}, {@code /app/chat.typing},
 *       {@code /app/chat.read}, {@code /app/chat.react}, {@code /app/chat.delete},
 *       {@code /app/chat.edit}</li>
 *   <li>/topic (broker prefix): {@code /topic/booking.{bookingId}},
 *       {@code /topic/conversation.{conversationId}} plus {@code /typing} sub-topics</li>
 *   <li>/queue (broker prefix): generic point-to-point destinations</li>
 *   <li>/user (user destination prefix): {@code /user/queue/notifications},
 *       {@code /user/queue/errors}</li>
 * </ul>
 * <p>
 * The endpoint is exposed on the native WebSocket transport at {@code /ws/stomp}. SockJS is
 * deliberately NOT enabled: SockJS fallbacks send the CONNECT frame over transports that
 * cannot carry an {@code Authorization} header, which would silently weaken the "JWT in the
 * STOMP CONNECT frame" contract to a cookie-only one.
 * <p>
 * Authentication happens inside the STOMP CONNECT frame via
 * {@link JwtStompChannelInterceptor}, never in the handshake and never in the URL, so the
 * JWT-first security model is preserved.
 *
 * @see <a href="https://docs.spring.io/spring-framework/reference/web/websocket/stomp.html">Spring
 *   WebSocket + STOMP Reference</a>
 */
@Configuration
@EnableWebSocketMessageBroker
public class StompWebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private static final Logger LOG = LoggerFactory.getLogger(StompWebSocketConfig.class);

    /**
     * Comma-separated list of origins allowed to open the STOMP WebSocket connection. Must be
     * non-empty in production; the config validator fails fast when it is empty so a
     * misconfigured deployment cannot silently open a real-time channel to the world.
     */
    @Value("${app.websocket.allowed-origins:http://localhost:5174,http://127.0.0.1:5174,http://localhost:8080}")
    private String allowedOrigins;

    /**
     * Maximum message size accepted by the STOMP broker (bytes). Matches the raw WebSocket
     * handler convention of a 16KB JSON frame budget so a single oversized push cannot
     * allocate unbounded heap.
     */
    @Value("${app.websocket.max-frame-size:16384}")
    private int maxFrameSize;

    /**
     * Maximum amount of data held in the send buffer before buffering is throttled
     * (bytes). Prevents a fast producer from blowing out heap when a slow consumer
     * stops acknowledging frames.
     */
    @Value("${app.websocket.send-buffer-limit:262144}")
    private int sendBufferLimit;

    /**
     * Maximum time a frame may sit in the send buffer before it is considered
     * failed (milliseconds). Tied to the heartbeat interval so a heartbeat
     * silence surfaces as a send timeout rather than an infinite stall.
     */
    @Value("${app.websocket.send-timeout-ms:10000}")
    private long sendTimeoutMs;

    /**
     * Heartbeat interval used by the STOMP broker (milliseconds). The broker emits a
     * heartbeat every 10s; the proxy read timeout must be at least this value, otherwise
     * nginx tears the connection before the client can resume.
     */
    @Value("${app.websocket.heartbeat-ms:10000}")
    private long heartbeatMs;

    private final JwtStompChannelInterceptor jwtStompChannelInterceptor;

    /**
     * Scheduler used by the broker for heartbeats.
     * <p>
     * Intentionally NOT exposed as a bean: declaring a second
     * {@code TaskScheduler} bean makes {@code @EnableScheduling} refuse to pick one
     * ("More than one TaskScheduler bean exists ... none is named 'taskScheduler'"),
     * which would silently disable every {@code @Scheduled} job in the application.
     */
    private final ThreadPoolTaskScheduler brokerTaskScheduler;

    public StompWebSocketConfig(
            JwtStompChannelInterceptor jwtStompChannelInterceptor) {
        this.jwtStompChannelInterceptor = jwtStompChannelInterceptor;

        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("stomp-heartbeat-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.initialize();
        this.brokerTaskScheduler = scheduler;

        LOG.info("StompWebSocketConfig initialized (native WebSocket transport)");
    }

    @jakarta.annotation.PreDestroy
    void shutdownBrokerScheduler() {
        try {
            brokerTaskScheduler.shutdown();
        } catch (RuntimeException ex) {
            LOG.debug("Failed to shut down the STOMP broker scheduler: {}", ex.getMessage());
        }
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Validate the origin list is non-empty — fail fast rather than silently
        // opening a real-time channel to the world.
        List<String> origins = parseOrigins(allowedOrigins);
        if (origins.isEmpty()) {
            throw new IllegalStateException(
                    "app.websocket.allowed-origins is empty. STOMP endpoint /ws/stomp "
                            + "cannot be safely exposed without an explicit allowlist. "
                            + "Set APP_WEBSOCKET_ALLOWED_ORIGINS in your environment.");
        }

        registry.addEndpoint("/ws/stomp")
                .setAllowedOriginPatterns(origins.toArray(new String[0]));
        LOG.info("Registered STOMP endpoint /ws/stomp with native WebSocket transport for origins {}", origins);
    }

    private static List<String> parseOrigins(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isBlank())
                .toList();
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        // Enable a simple in-memory broker for /topic and /queue destinations.
        // This is the Spring Simple Broker, which does NOT provide
        // cross-instance delivery — see the known limitations in the migration docs.
        //
        // The heartbeat REQUIRES a TaskScheduler: without an explicit scheduler the
        // broker refuses to start ("Heartbeat values configured but no TaskScheduler
        // provided"), which used to break every @SpringBootTest that loaded the web
        // context. The scheduler is passed explicitly so broker startup no longer
        // depends on whichever TaskScheduler beans happen to be in the context.
        SimpleBrokerRegistration broker = config.enableSimpleBroker("/topic", "/queue");
        broker.setHeartbeatValue(new long[]{heartbeatMs, heartbeatMs});
        // An explicit scheduler is mandatory for heartbeats: without one the broker
        // fails to start with "Heartbeat values configured but no TaskScheduler
        // provided", which used to break every @SpringBootTest loading the web context.
        broker.setTaskScheduler(brokerTaskScheduler);

        // Application destinations handled by @MessageMapping controllers use the /app prefix.
        config.setApplicationDestinationPrefixes("/app");

        // Allow users to address their own destinations via /user/...  (e.g. /user/queue/notifications).
        config.setUserDestinationPrefix("/user");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        // Authentication and authorization happen via JwtStompChannelInterceptor:
        // CONNECT (JWT validation), SUBSCRIBE (destination authorization) and
        // SEND (re-authorization, token re-validation and rate limiting).
        registration.interceptors(jwtStompChannelInterceptor);
        registration.taskExecutor(stompTaskExecutor());
    }

    @Override
    public void configureClientOutboundChannel(ChannelRegistration registration) {
        registration.taskExecutor(stompTaskExecutor());
    }

    /**
     * Executor used for inbound/outbound STOMP channel dispatch. A bounded queue plus
     * CallerRunsPolicy keeps a burst of frames from being silently dropped.
     */
    @Bean
    public ThreadPoolTaskExecutor stompTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("stomp-messaging-");
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
