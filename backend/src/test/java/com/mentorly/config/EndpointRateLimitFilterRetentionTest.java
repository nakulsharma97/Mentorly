package com.mentorly.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The limiter keeps one counter per {@code path::clientIp} in a
 * {@code ConcurrentHashMap} that is never pruned. Every distinct client that
 * ever touches {@code /api/v1/auth/**}, {@code /api/v1/search/**},
 * {@code /api/v1/payments/**} or any write endpoint adds a permanent entry, so
 * the map grows monotonically for the life of the process.
 *
 * <p>That is remotely triggerable without credentials: {@code /api/v1/search/}
 * is reachable anonymously, and a flood of distinct source addresses (or a
 * long-lived multi-tenant deployment) inflates the map until the heap is gone —
 * the rate limiter becomes the way to take the API down. A window that expired
 * more than a minute ago can never be consulted again, so keeping it is pure
 * waste.
 */
class EndpointRateLimitFilterRetentionTest {

    private static final long MINUTE_MS = 60_000L;
    private static final int TRACKED_WINDOWS_LIMIT = 10_000;

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private EndpointRateLimitFilter filter;

    @BeforeEach
    void setUp() {
        filter = new EndpointRateLimitFilter(new ClientIpResolver(false), now::get);
        ReflectionTestUtils.setField(filter, "authMaxPerMinute", 25);
        ReflectionTestUtils.setField(filter, "paymentMaxPerMinute", 40);
        ReflectionTestUtils.setField(filter, "apiWriteMaxPerMinute", 120);
        ReflectionTestUtils.setField(filter, "searchMaxPerMinute", 60);
    }

    @Test
    void expiredClientWindowsAreReclaimed() throws Exception {
        for (int i = 0; i < 5_000; i++) {
            hit("10.1." + (i / 250) + "." + (i % 250), "/api/v1/search/mentors");
        }
        assertEquals(5_000, filter.trackedWindows(),
                "one window per distinct client is expected while the minute is running");

        // The minute is over: none of those windows can ever be consulted again.
        now.addAndGet(MINUTE_MS + 1_000);
        hit("10.9.9.9", "/api/v1/search/mentors");

        assertTrue(filter.trackedWindows() <= 2,
                "expired windows must be reclaimed, still tracking " + filter.trackedWindows());
    }

    @Test
    void theWindowStoreIsBoundedUnderAFloodOfDistinctClients() throws Exception {
        // No time passes, so nothing is expired: only a hard cap can keep memory
        // bounded while an attacker rotates source addresses.
        for (int i = 0; i < 12_000; i++) {
            hit("10.2." + (i / 250) + "." + (i % 250), "/api/v1/search/mentors");
        }

        assertTrue(filter.trackedWindows() <= TRACKED_WINDOWS_LIMIT + 50,
                "the window store must stay bounded, but it holds " + filter.trackedWindows());
    }

    @Test
    void aSingleClientIsStillLimitedWithinTheWindow() throws Exception {
        int status = 200;
        for (int i = 0; i < 61; i++) {
            status = hit("10.3.3.3", "/api/v1/search/mentors");
        }

        assertEquals(429, status, "the 61st search request in the same minute must be rejected");
    }

    @Test
    void refreshTrafficUsesItsOwnBucket() throws Exception {
        hit("10.4.4.4", "/api/v1/auth/login");
        hit("10.4.4.4", "/api/v1/auth/refresh");

        // Bucket name + IP is the key: sharing the "auth" bucket would leave a
        // single window here, so refresh calls would eat the strict login quota.
        assertEquals(2, filter.trackedWindows(),
                "login and refresh must be counted in separate buckets");
    }

    private int hit(String ip, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRemoteAddr(ip);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }
}
