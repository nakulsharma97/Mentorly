package com.mentorly.auth;

import com.mentorly.common.ApiResponse;
import com.mentorly.config.ClientIpResolver;
import com.mentorly.notification.EmailDeliveryGuard;
import com.mentorly.user.User;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.mentorly.auth.AuthDtos.*;

/**
 * REST controller exposing auth endpoints.
 */
@Tag(name = "Authentication", description = "User signup, login, and token refresh operations")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final AuthCookieService authCookieService;
    private final ClientIpResolver clientIpResolver;
    private final OtpService otpService;
    private final EmailDeliveryGuard emailDeliveryGuard;

    @PostMapping("/signup")
    public ApiResponse<AuthSessionResponse> signup(@Valid @RequestBody SignupRequest request,
            HttpServletResponse response,
            HttpServletRequest httpRequest) {
        String clientIp = clientIpResolver.resolve(httpRequest);
        AuthResponse authResponse = authService.signup(request, clientIp);
        authCookieService.writeAuthCookies(response, authResponse.token(), authResponse.refreshToken());
        return new ApiResponse<>("Signup successful", sanitize(authResponse));
    }

    /**
     * Send OTP for email verification during signup.
     * Does NOT create the account yet - only sends the OTP.
     */
    @PostMapping("/send-verification-otp")
    public ApiResponse<Void> sendVerificationOtp(@Valid @RequestBody SendOtpRequest request,
            HttpServletRequest httpRequest) {
        // Refuse before touching signup state: without a working transport the
        // code can never arrive, so a 200 here would be a lie.
        emailDeliveryGuard.requireConfigured();
        String clientIp = clientIpResolver.resolve(httpRequest);
        // Validate signup information first
        authService.validateSignupRequest(request, clientIp);
        // Generate and send OTP
        otpService.generateAndSendOtp(request.email());
        return new ApiResponse<>("Verification code sent to your email", null);
    }

    /**
     * Verify OTP and complete account creation.
     */
    @PostMapping("/verify-email")
    public ApiResponse<AuthSessionResponse> verifyEmailAndSignup(@Valid @RequestBody VerifyOtpRequest request,
            HttpServletResponse response,
            HttpServletRequest httpRequest) {
        String clientIp = clientIpResolver.resolve(httpRequest);
        // Verify OTP
        otpService.verifyOtp(request.email(), request.otp());
        // Create account now that email is verified
        AuthResponse authResponse = authService.signupWithVerifiedEmail(request, clientIp);
        authCookieService.writeAuthCookies(response, authResponse.token(), authResponse.refreshToken());
        return new ApiResponse<>("Email verified and account created", sanitize(authResponse));
    }

    /**
     * Resend OTP for email verification.
     */
    @PostMapping("/resend-verification-otp")
    public ApiResponse<Void> resendVerificationOtp(@Valid @RequestBody ResendOtpRequest request) {
        otpService.resendOtp(request.email());
        return new ApiResponse<>("Verification code resent", null);
    }

    @PostMapping("/login")
    public ApiResponse<AuthSessionResponse> login(@Valid @RequestBody LoginRequest request,
            HttpServletResponse response,
            HttpServletRequest httpRequest) {
        String clientIp = clientIpResolver.resolve(httpRequest);
        AuthResponse authResponse = authService.login(request, clientIp);
        authCookieService.writeAuthCookies(response, authResponse.token(), authResponse.refreshToken());
        return new ApiResponse<>("Login successful", sanitize(authResponse));
    }

    @PostMapping("/refresh")
    public ApiResponse<AuthSessionResponse> refresh(
            @CookieValue(value = AuthCookieService.REFRESH_TOKEN_COOKIE, required = false) String refreshTokenCookie,
            HttpServletResponse response) {
        // SECURITY: the refresh token is accepted ONLY from the httpOnly
        // refresh_token cookie. Tokens sent in the request body are never
        // honored — body tokens could be exfiltrated by XSS and replayed, and
        // accepting them would undermine the cookie-only session model.
        // A missing cookie falls through to authService, which rejects with
        // "Refresh token is required".
        AuthResponse authResponse = authService.refreshToken(refreshTokenCookie);
        authCookieService.writeAuthCookies(response, authResponse.token(), authResponse.refreshToken());
        return new ApiResponse<>("Token refreshed", sanitize(authResponse));
    }

    @PostMapping("/logout")
    public ApiResponse<LogoutResponse> logout(
            @CookieValue(value = AuthCookieService.ACCESS_TOKEN_COOKIE, required = false) String accessTokenCookie,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            HttpServletRequest request,
            HttpServletResponse response) {
        String accessToken = resolveAccessToken(accessTokenCookie, authorizationHeader);
        LogoutResponse logoutResponse = accessToken == null || accessToken.isBlank()
                ? new LogoutResponse(0)
                : authService.logoutCurrentSession(accessToken);
        authCookieService.clearAuthCookies(response);
        // Invalidate the HTTP session to clear the stale SecurityContext so the
        // next request does not accidentally authenticate as the previous user
        // via SecurityContextHolderFilter restoring from the session.
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return new ApiResponse<>("Logged out", logoutResponse);
    }

    @PostMapping("/forgot-password")
    public ApiResponse<Void> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request,
            HttpServletRequest httpRequest) {
        // Same rule as signup: never claim a reset link was sent when email is
        // disabled in a production-like environment.
        emailDeliveryGuard.requireConfigured();
        String clientIp = clientIpResolver.resolve(httpRequest);
        authService.forgotPassword(request, clientIp);
        return new ApiResponse<>("If this email is registered, a reset link has been sent.", null);
    }

    @PostMapping("/reset-password")
    public ApiResponse<Void> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        authService.resetPassword(request);
        return new ApiResponse<>("Password has been reset successfully.", null);
    }

    @PostMapping("/logout-all")
    public ApiResponse<LogoutAllResponse> logoutAll(@AuthenticationPrincipal User currentUser,
            HttpServletResponse response) {
        authCookieService.clearAuthCookies(response);
        return new ApiResponse<>("Logged out from all sessions", authService.logoutAllSessions(currentUser));
    }

    /**
     * Returns a short-lived WebSocket access token for an already-authenticated
     * session. The token is valid for approximately 5 minutes and carries the
     * same claims as the REST access token (userId, role, jti, tokenType=access).
     * <p>
     * The token is used by the frontend during STOMP {@code CONNECT} so the
     * {@link JwtStompChannelInterceptor} can authenticate every STOMP frame
     * with a JWT rather than the httpOnly cookie fallback.
     * <p>
     * The token is issued with a new jti and the current refresh-token session
     * id, so a logout invalidates the WebSocket token as well.
     *
     * @param currentUser the authenticated user (Spring Security principal)
     * @return the new short-lived WebSocket access token
     */
    @PostMapping("/ws-token")
    public ApiResponse<WsTokenResponse> getWebSocketToken(
            @AuthenticationPrincipal User currentUser) {
        String wsToken = authService.generateWebSocketToken(currentUser);
        return new ApiResponse<>("WebSocket token generated", new WsTokenResponse(wsToken));
    }

    private AuthSessionResponse sanitize(AuthResponse authResponse) {
        return new AuthSessionResponse(authResponse.email(), authResponse.role(), authResponse.token(),
                authResponse.refreshToken(), authResponse.username(), authResponse.profileCompleted());
    }

    private String resolveAccessToken(String accessTokenCookie, String authorizationHeader) {
        if (accessTokenCookie != null && !accessTokenCookie.isBlank()) {
            return accessTokenCookie;
        }
        if (authorizationHeader != null && authorizationHeader.startsWith("Bearer ")) {
            return authorizationHeader.substring(7).trim();
        }
        return null;
    }
}
