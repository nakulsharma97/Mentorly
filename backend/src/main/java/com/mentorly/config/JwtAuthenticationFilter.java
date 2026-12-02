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

    /**
     * How stale {@code last_active_at} must be before a request rewrites it.
     * Five minutes matches the "online" window used by chat presence, so an
     * active user still looks online while a busy client no longer issues an
     * UPDATE per request.
     */
    @org.springframework.beans.factory.annotation.Value(
            "${app.security.last-active-refresh-minutes:5}")
    private long lastActiveRefreshMinutes;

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
                    // Last-active timestamp, refreshed at most once per
                    // app.security.last-active-refresh-minutes. Writing it on
                    // every request made each authenticated call cost an extra
                    // UPDATE; the freshness check reads the User entity this
                    // filter already loaded, so it adds no query.
                    // Uses a direct UPDATE query instead of loading + saving the
                    // full User entity, which avoids entity hydration and
                    // cascading flushes. Servlet filters run outside Spring's
                    // @Transactional proxy, so a bare @Modifying query would fail
                    // with a TransactionRequiredException; open the transaction
                    // explicitly with TransactionTemplate instead.
                    if (isLastActiveStale(userDetails)) {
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
            }
        } catch (RuntimeException ex) {
            if (ex instanceof io.jsonwebtoken.JwtException jwtException) {
                LOG.debug("JWT validation failed", jwtException);
            } else {
                LOG.error("Unexpected runtime exception while authenticating JWT", ex);
            }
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

    /**
     * True when the account's last_active_at is old enough to be refreshed.
     *
     * <p>Deliberately NOT cached: the denylist lookup and the user load still run
     * on every request, so disabling an account or revoking a token takes effect
     * immediately. Throttling only the write keeps that guarantee intact.
     */
    private boolean isLastActiveStale(UserDetails userDetails) {
        if (!(userDetails instanceof com.mentorly.user.User user)) {
            // Unknown UserDetails implementation: keep the previous behaviour.
            return true;
        }
        OffsetDateTime lastActiveAt = user.getLastActiveAt();
        return lastActiveAt == null
                || lastActiveAt.isBefore(OffsetDateTime.now().minusMinutes(lastActiveRefreshMinutes));
    }

    private String resolveAccessToken(HttpServletRequest request) {
        // The Authorization Bearer header takes priority over cookies because
        // it carries the most recently issued token (e.g. after an account switch).
        // Cookies are checked as a fallback ONLY for the WebSocket endpoints, where
        // the browser cannot attach an Authorization header to the upgrade request.
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")
                && !authHeader.substring(7).trim().isBlank()) {
            return authHeader.substring(7).trim();
        }

        String cookieToken = resolveTokenFromCookie(request);
        if (cookieToken != null && !cookieToken.isBlank()
                && isCookieAuthPath(request)
                && isCookieOriginTrusted(request)) {
            return cookieToken;
        }

        return null;
    }

    /**
     * The httpOnly access_token cookie is a WebSocket/OAuth convenience, never an
     * API credential. CSRF protection is disabled for this JWT SPA, so honouring
     * the cookie on /api/** would turn every state-changing endpoint into a
     * cookie-replay surface (the same-origin header check is a mitigation, not a
     * CSRF token). API calls must present the Authorization header; the SPA does
     * exactly that, and refresh is a cookie-only POST to /auth/refresh.
     */
    private boolean isCookieAuthPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return false;
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return path.equals("/ws") || path.startsWith("/ws/");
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
