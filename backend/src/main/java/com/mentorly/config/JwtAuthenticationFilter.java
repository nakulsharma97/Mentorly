package com.mentorly.config;

import com.mentorly.auth.AccessTokenDenylistRepository;
import com.mentorly.auth.AuthCookieService;
import com.mentorly.auth.JwtService;
import com.mentorly.user.UserRepository;
import jakarta.servlet.FilterChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Encapsulates jwt authentication filter.
 */
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger LOG = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    private static final String HEALTH_PATH = "/api/v1/health";

    /** Methods that cannot change server state; a missing Origin is fine on these. */
    private static final java.util.Set<String> SAFE_METHODS =
            java.util.Set.of("GET", "HEAD", "OPTIONS");

    private final JwtService jwtService;
    private final AccessTokenDenylistRepository accessTokenDenylistRepository;
    private final UserDetailsService userDetailsService;
    private final UserRepository userRepository;
    private final PlatformTransactionManager transactionManager;

    /**
     * Comma-separated list of origins allowed to authenticate via the
     * access_token cookie. Used to reject cross-site cookie replay (CSRF on the
     * cookie fallback path): a request carrying an Origin header that is not in
     * this list is treated as unauthenticated even if the cookie is present.
     * Kept in sync with {@code app.cors.allowed-origins} (same default).
     */
    @org.springframework.beans.factory.annotation.Value(
            "${app.cors.allowed-origins:http://localhost:5174,http://127.0.0.1:5174}")
    private String allowedOrigins;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return HEALTH_PATH.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String jwt = resolveAccessToken(request);
        if (jwt == null || jwt.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            if (!jwtService.isAccessToken(jwt)) {
                filterChain.doFilter(request, response);
                return;
            }

            String jwtId = jwtService.extractJwtId(jwt);
            if (accessTokenDenylistRepository.existsByJtiAndExpiresAtAfter(jwtId, OffsetDateTime.now(ZoneOffset.UTC))) {
                filterChain.doFilter(request, response);
                return;
            }

            String userEmail = jwtService.extractUsername(jwt);

            if (userEmail != null) {
                UserDetails userDetails = userDetailsService.loadUserByUsername(userEmail);
                if (jwtService.isTokenValid(jwt, userDetails)) {
                    // Account state is part of authentication, not just login:
                    // an access token issued before an admin disabled the account
                    // must stop working immediately. Answering 401 here (instead
                    // of letting the request through) is what makes "disabled"
                    // real — otherwise the token stays valid until it expires.
                    if (!userDetails.isEnabled()) {
                        LOG.warn("Rejected request from disabled account: {}", userEmail);
                        writeAccountDisabled(response);
                        return;
                    }
                    UsernamePasswordAuthenticationToken authToken = new UsernamePasswordAuthenticationToken(
                            userDetails,
                            null,
                            userDetails.getAuthorities());
                    authToken.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(authToken);
                    // Lightweight last-active timestamp update.
                    // Uses a direct UPDATE query instead of loading + saving the
                    // full User entity, which avoids SELECT overhead, entity
                    // hydration, and cascading flushes on every request.
                    // Servlet filters run outside Spring's @Transactional proxy,
                    // so a bare @Modifying query would fail with a
                    // TransactionRequiredException on every request. Open the
                    // transaction explicitly with TransactionTemplate instead.
                    try {
                        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                                userRepository.updateLastActiveAt(userEmail, OffsetDateTime.now()));
                    } catch (Exception ex) {
                        // A failed activity ping must never break authentication,
                        // but it should be visible in the logs (not silently swallowed).
                        LOG.warn("Failed to update lastActiveAt for {}", userEmail, ex);
                    }
                }
            }
        } catch (RuntimeException ex) {
            SecurityContextHolder.clearContext();
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Writes the ACCOUNT_DISABLED envelope the SPA keys its forced-logout flow
     * on. Same shape as ApiClientException responses: {@code code} + {@code
     * message} at the top level of the body.
     */
    private static void writeAccountDisabled(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(
                "{\"code\":\"ACCOUNT_DISABLED\",\"message\":\"Your account has been disabled.\"}");
        response.getWriter().flush();
    }

    private String resolveAccessToken(HttpServletRequest request) {
        // The Authorization Bearer header takes priority over cookies because
        // it carries the most recently issued token (e.g. after an account switch).
        // Cookies are checked as a fallback for WebSocket connections or OAuth
        // flows that may not include an explicit Bearer header.
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")
                && !authHeader.substring(7).trim().isBlank()) {
            return authHeader.substring(7).trim();
        }

        String cookieToken = resolveTokenFromCookie(request);
        if (cookieToken != null && !cookieToken.isBlank()
                && isCookieOriginTrusted(request)) {
            return cookieToken;
        }

        return null;
    }

    /**
     * CSRF mitigation for the cookie fallback path. The access_token cookie is
     * only honored when the request is same-origin, decided by the Origin header
     * matching the configured allowlist.
     *
     * <p>A MISSING Origin is only acceptable on safe requests. Browsers attach
     * Origin to every cross-site state-changing request, so absence on a
     * POST/PUT/PATCH/DELETE is not evidence of same-origin — treating it as such
     * would let a sandboxed/non-browser client replay the cookie. For those
     * methods the Referer is used as a second, equally checked source of truth;
     * when neither header proves the origin, the cookie is ignored. GET, HEAD and
     * OPTIONS keep working without either header (navigations, the WebSocket
     * upgrade, non-browser read clients). Bearer-authenticated requests never
     * reach this method, so header-based clients are unaffected.
     */
    private boolean isCookieOriginTrusted(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank()) {
            return isAllowedOrigin(origin);
        }

        if (SAFE_METHODS.contains(request.getMethod().toUpperCase(java.util.Locale.ROOT))) {
            // Navigations and the WebSocket upgrade (a GET) arrive without an
            // Origin header; reads are not state-changing, so the cookie stands.
            return true;
        }

        // State-changing request without Origin: require the Referer to prove the
        // origin explicitly. Absent/unparsable/foreign Referer → not trusted.
        return isAllowedOrigin(originOf(request.getHeader("Referer")));
    }

    /** True when {@code origin} (scheme://host[:port]) is in the CORS allowlist. */
    private boolean isAllowedOrigin(String origin) {
        if (origin == null || origin.isBlank() || allowedOrigins == null || allowedOrigins.isBlank()) {
            return false;
        }
        String normalized = origin.trim().toLowerCase(java.util.Locale.ROOT);
        for (String entry : allowedOrigins.split(",")) {
            String candidate = entry.trim().toLowerCase(java.util.Locale.ROOT);
            if (!candidate.isBlank() && candidate.equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reduces a Referer URL to {@code scheme://host[:port]} in the same shape as
     * an Origin header (a URL parser is used so a crafted path/query can never be
     * mistaken for a host). Returns {@code null} when it cannot be parsed.
     */
    private static String originOf(String referer) {
        if (referer == null || referer.isBlank()) {
            return null;
        }
        try {
            java.net.URI uri = java.net.URI.create(referer.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            int port = uri.getPort();
            boolean defaultPort = port == -1
                    || ("http".equalsIgnoreCase(scheme) && port == 80)
                    || ("https".equalsIgnoreCase(scheme) && port == 443);
            String base = scheme.toLowerCase(java.util.Locale.ROOT) + "://"
                    + host.toLowerCase(java.util.Locale.ROOT);
            return defaultPort ? base : base + ":" + port;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private String resolveTokenFromCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (AuthCookieService.ACCESS_TOKEN_COOKIE.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
