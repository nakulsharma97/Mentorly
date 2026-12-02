package com.mentorly.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The write limit used to be keyed on the {@code /api/v1/} prefix only, so the
 * two endpoints served outside it — {@code /api/message-requests} and
 * {@code /api/settings/message-privacy} — were not rate limited at all: a
 * single client could spam message requests without bound.
 *
 * <p>Reads stay unlimited, exactly as on the versioned surface.
 */
class EndpointRateLimitCoverageTest {

    private static final int WRITE_LIMIT = 120;

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private EndpointRateLimitFilter filter;

    @BeforeEach
    void setUp() {
        filter = new EndpointRateLimitFilter(new ClientIpResolver(false), now::get);
        ReflectionTestUtils.setField(filter, "authMaxPerMinute", 25);
        ReflectionTestUtils.setField(filter, "paymentMaxPerMinute", 40);
        ReflectionTestUtils.setField(filter, "apiWriteMaxPerMinute", WRITE_LIMIT);
        ReflectionTestUtils.setField(filter, "searchMaxPerMinute", 60);
    }

    @Test
    void unversionedWriteEndpointsAreLimited() throws Exception {
        int status = 200;
        for (int i = 0; i <= WRITE_LIMIT; i++) {
            status = hit("POST", "10.5.5.5", "/api/message-requests");
        }

        assertEquals(429, status,
                "the write after the quota on /api/message-requests must be rejected");
    }

    @Test
    void unversionedPutIsLimitedToo() throws Exception {
        int status = 200;
        for (int i = 0; i <= WRITE_LIMIT; i++) {
            status = hit("PUT", "10.6.6.6", "/api/settings/message-privacy");
        }

        assertEquals(429, status, "saving message privacy settings must be rate limited");
    }

    @Test
    void unversionedReadsAreNotLimited() throws Exception {
        int status = 200;
        for (int i = 0; i < WRITE_LIMIT + 30; i++) {
            status = hit("GET", "10.7.7.7", "/api/message-requests");
        }

        assertEquals(200, status, "listing message requests must not consume the write quota");
    }

    private int hit(String method, String ip, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr(ip);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }
}
