package com.mentorly.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Component
public class EndpointRateLimitFilter extends OncePerRequestFilter {

    private static final long ONE_MINUTE_MS = 60_000L;

    /**
     * The window store is swept only once it holds this many entries, so the
     * common case never walks the map.
     */
    private static final int PURGE_THRESHOLD = 1_024;

    /** Minimum time between two sweeps, so a flood cannot turn each request into an O(n) walk. */
    private static final long SWEEP_INTERVAL_MS = 1_000L;

    /**
     * Hard cap on retained windows. Beyond it, per-client windows stop being
     * meaningful (a flood of distinct addresses), so memory is bounded instead.
     */
    private static final int MAX_TRACKED_WINDOWS = 10_000;

    private final ClientIpResolver clientIpResolver;

    /** Injectable time source so window rollover can be tested without sleeping. */
    private final java.util.function.LongSupplier clock;

    @org.springframework.beans.factory.annotation.Autowired
    public EndpointRateLimitFilter(ClientIpResolver clientIpResolver) {
        this(clientIpResolver, System::currentTimeMillis);
    }

    EndpointRateLimitFilter(ClientIpResolver clientIpResolver, java.util.function.LongSupplier clock) {
        this.clientIpResolver = clientIpResolver;
        this.clock = clock;
    }

    /** Number of retained client windows — a test hook for the retention bound. */
    int trackedWindows() {
        return counters.size();
    }

    @Value("${app.rate-limit.auth.max-per-minute:25}")
    private int authMaxPerMinute;

    @Value("${app.rate-limit.payment.max-per-minute:40}")
    private int paymentMaxPerMinute;

    @Value("${app.rate-limit.api-write.max-per-minute:120}")
    private int apiWriteMaxPerMinute;

    @Value("${app.rate-limit.search.max-per-minute:60}")
    private int searchMaxPerMinute;

    private final Map<String, WindowCounter> counters = new ConcurrentHashMap<>();

    private final java.util.concurrent.atomic.AtomicLong lastSweepMs =
            new java.util.concurrent.atomic.AtomicLong();

    @Override
    protected void doFilterInternal(HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String path = request.getRequestURI();
        String method = request.getMethod();

        int limit = resolveLimit(path, method);
        if (limit <= 0 || "OPTIONS".equalsIgnoreCase(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        String bucket = resolveBucket(path);
        String ip = clientIpResolver.resolve(request);
        String key = bucket + "::" + ip;
        long now = clock.getAsLong();
        evictStaleWindows(now);
        if (counters.size() >= MAX_TRACKED_WINDOWS && !counters.containsKey(key)) {
            log.warn("rate_limit_window_store_full bucket={} ip={}", bucket, ip);
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"message\":\"Too many requests\","
                            + "\"data\":{\"error\":\"Rate limiter is saturated. Please retry later.\"}}");
            return;
        }

        WindowCounter counter = counters.compute(key, (k, existing) -> {
            if (existing == null || now - existing.windowStartMs >= ONE_MINUTE_MS) {
                WindowCounter fresh = new WindowCounter(now);
                fresh.requests.incrementAndGet();
                return fresh;
            }
            existing.requests.incrementAndGet();
            return existing;
        });

        if (counter.requests.get() > limit) {
            log.warn("rate_limit_exceeded path={} ip={} bucket={} current={} limit={}",
                    path, ip, bucket,
                    counter.requests.get(), limit);
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"message\":\"Too many requests\","
                            + "\"data\":{\"error\":\"Rate limit exceeded. Please retry in a minute.\"}}");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private int resolveLimit(String path, String method) {
        if (path.startsWith("/api/v1/payments/webhook/")
                || "/api/v1/mentor/razorpay-payout/webhook".equals(path)) {
            return -1;
        }
        if ("/api/v1/auth/refresh".equals(path)
                || "/api/v1/auth/ws-token".equals(path)) {
            return authMaxPerMinute * 3;
        }
        if (path.startsWith("/api/v1/auth/")) {
            return authMaxPerMinute;
        }
        if (path.startsWith("/api/v1/payments")) {
            return paymentMaxPerMinute;
        }
        // Public/costly search endpoints (unauthenticated-ish reads) are
        // per-IP limited to prevent scraping and heavy index scans.
        if (path.startsWith("/api/v1/search/")) {
            return searchMaxPerMinute;
        }
        boolean isWriteMethod = "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method);
        // Writes are limited across the whole API surface, not just the
        // versioned prefix: /api/message-requests and
        // /api/settings/message-privacy live outside /api/v1 and were therefore
        // completely unthrottled.
        if (isWriteMethod && path.startsWith("/api/")) {
            return apiWriteMaxPerMinute;
        }
        return -1;
    }

    /**
     * Keeps the window store bounded.
     *
     * <p>One counter is kept per {@code path::clientIp} and nothing used to remove
     * them, so every client that ever touched a limited endpoint stayed in the map
     * for the life of the process — remotely triggerable without credentials via
     * {@code /api/v1/search/**} and enough distinct source addresses, which turned
     * the rate limiter itself into a way to exhaust the heap.
     *
     * <p>A window that started more than a minute ago can never be consulted
     * again, so it is dropped. Sweeping only happens once the map is large (and at
     * most once a second), so normal traffic never pays for it. If a flood of
     * distinct clients still pushes past the hard cap, the windows are cleared: at
     * that point per-client limiting is meaningless and bounded memory wins.
     */
    private void evictStaleWindows(long now) {
        int size = counters.size();
        if (size < PURGE_THRESHOLD) {
            return;
        }

        boolean overCap = size > MAX_TRACKED_WINDOWS;
        if (!overCap && now - lastSweepMs.get() < SWEEP_INTERVAL_MS) {
            return;
        }
        if (!overCap) {
            lastSweepMs.set(now);
        }

        counters.entrySet().removeIf(entry -> now - entry.getValue().windowStartMs >= ONE_MINUTE_MS);

        if (counters.size() > MAX_TRACKED_WINDOWS) {
            log.warn("rate_limit_window_store_saturated size={} — rejecting new keys until eviction",
                    counters.size());
        }
    }

    private String buildRateLimitKey(String path, HttpServletRequest request) {
        // Resolve the client IP through the trusted-proxy-aware resolver so a
        // spoofed X-Forwarded-For header can never be used to bypass the
        // per-IP rate limit.
        return path + "::" + clientIpResolver.resolve(request);
    }

    private String resolveBucket(String path) {
        // Token refresh / ws-token are frequent, legitimate background calls. They
        // must not consume the strict login bucket, so they get their own one.
        if ("/api/v1/auth/refresh".equals(path)
                || "/api/v1/auth/ws-token".equals(path)) {
            return "auth-refresh";
        }
        if (path.startsWith("/api/v1/auth/")) return "auth";
        if (path.startsWith("/api/v1/payments")) return "payment";
        if (path.startsWith("/api/v1/search/")) return "search";
        return "api-write";
    }

    private static final class WindowCounter {
        private long windowStartMs;
        private final AtomicInteger requests = new AtomicInteger(0);

        private WindowCounter(long windowStartMs) {
            this.windowStartMs = windowStartMs;
        }
    }
}
