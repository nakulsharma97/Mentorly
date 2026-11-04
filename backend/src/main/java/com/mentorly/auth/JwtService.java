package com.mentorly.auth;

import com.mentorly.user.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Set;
import java.util.UUID;
import java.util.Map;
import java.util.function.Function;

/**
 * Service implementing jwt business logic.
 */
@Service
public class JwtService {

    @Value("${app.jwt.secret}")
    private String secret;

    @Value("${app.jwt.expiration-ms}")
    private long expirationMs;

    @Value("${app.jwt.refresh-expiration-ms:604800000}")
    private long refreshExpirationMs;

    /**
     * Issuer and audience identifiers added to every issued token and enforced
     * on parse. Prevents tokens minted by another service (or for a different
     * audience) from being accepted.
     */
    @Value("${app.jwt.issuer:mentorly}")
    private String issuer;

    @Value("${app.jwt.audience:mentorly-app}")
    private String audience;

    /**
     * Known default/example keys that must never be used as a signing key.
     * These values are public (they appeared in the repository or its docs),
     * so any token signed with them is forgeable. This is a denylist, not a
     * secret: rejecting these keys is defense-in-depth on top of the base
     * {@code application.yml} which no longer ships any default at all.
     */
    private static final Set<String> KNOWN_WEAK_KEYS = Set.of(
            "secure-dev-jwt-secret-for-local-development",
            "change-me-change-me-change-me-change-me");

    private SecretKey signingKey;

    @PostConstruct
    void validateSecret() {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "app.jwt.secret is not configured. Set the JWT_SECRET environment variable "
                            + "(base64-encoded, decoding to at least 32 bytes) or create a backend/.env "
                            + "file from backend/.env.example (JWT_SECRET=...). Generate a key with "
                            + "`openssl rand -base64 48`.");
        }

        byte[] keyBytes;
        try {
            keyBytes = Decoders.BASE64.decode(secret);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("app.jwt.secret must be a valid base64-encoded HMAC key", ex);
        }

        if (keyBytes.length < 32) {
            throw new IllegalStateException("app.jwt.secret must decode to at least 32 bytes");
        }

        String decoded = new String(keyBytes, StandardCharsets.UTF_8);
        if (KNOWN_WEAK_KEYS.contains(decoded)) {
            throw new IllegalStateException(
                    "app.jwt.secret is set to a known default/example value. "
                            + "Generate a strong unique key, e.g. `openssl rand -base64 48`.");
        }

        signingKey = Keys.hmacShaKeyFor(keyBytes);
    }

    public String extractUsername(String token) {
        return extractClaim(token, Claims::getSubject);
    }

    public boolean isTokenValid(String token, UserDetails userDetails) {
        String username = extractUsername(token);
        return username.equals(userDetails.getUsername()) && !isTokenExpired(token);
    }

    public String generateToken(UserDetails userDetails) {
        return generateToken(userDetails, UUID.randomUUID().toString());
    }

    public String generateToken(UserDetails userDetails, String tokenId) {
        return generateToken(buildAccessClaims(userDetails, tokenId), userDetails);
    }

    public String generateRefreshToken(UserDetails userDetails) {
        return generateRefreshToken(userDetails, UUID.randomUUID().toString());
    }

    public String generateRefreshToken(UserDetails userDetails, String tokenId) {
        Date now = new Date();
        Date expiry = new Date(now.getTime() + refreshExpirationMs);
        Map<String, Object> claims = buildRefreshClaims(userDetails, tokenId);
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .claims(claims)
                .issuer(issuer)
                .audience().add(audience).and()
                .subject(userDetails.getUsername())
                .issuedAt(now)
                .expiration(expiry)
                .signWith(getSigningKey())
                .compact();
    }

    public String generateToken(Map<String, Object> extraClaims, UserDetails userDetails) {
        Date now = new Date();
        Date expiry = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .claims(extraClaims)
                .issuer(issuer)
                .audience().add(audience).and()
                .subject(userDetails.getUsername())
                .issuedAt(now)
                .expiration(expiry)
                .signWith(getSigningKey())
                .compact();
    }

    public boolean isAccessToken(String token) {
        try {
            String tokenType = String.valueOf(extractAllClaims(token).get("tokenType"));
            return "access".equalsIgnoreCase(tokenType) && !isTokenExpired(token);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public boolean isRefreshToken(String token) {
        try {
            String tokenType = String.valueOf(extractAllClaims(token).get("tokenType"));
            return "refresh".equalsIgnoreCase(tokenType) && !isTokenExpired(token);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public String extractTokenId(String token) {
        Object tokenId = extractAllClaims(token).get("tokenId");
        if (tokenId == null || String.valueOf(tokenId).isBlank()) {
            throw new IllegalArgumentException("Invalid refresh token");
        }
        return String.valueOf(tokenId);
    }

    public Long extractUserId(String token) {
        Object userId = extractAllClaims(token).get("userId");
        if (userId instanceof Number number) {
            return number.longValue();
        }
        if (userId != null) {
            try {
                return Long.parseLong(String.valueOf(userId));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Extracts the token expiry date from the JWT claims. The expiry is used
     * by the STOMP channel interceptor to reject SEND frames after the token
     * has expired, even if the token is not yet revoked via the denylist.
     *
     * @param token the JWT access token
     * @return the expiry date as a {@link java.time.Instant}, or null if the
     *         claim is missing
     */
    public java.time.Instant extractTokenExpiry(String token) {
        Object exp = extractAllClaims(token).get("exp");
        if (exp == null) {
            return null;
        }
        if (exp instanceof Number n) {
            return java.time.Instant.ofEpochSecond((long) n);
        }
        if (exp instanceof java.util.Date d) {
            return d.toInstant();
        }
        return null;
    }

    /**
     * Extracts the token jti (JWT ID) from the JWT claims. The jti is used by
     * the STOMP channel interceptor to store the revocation state in the
     * session, so a revoked token (via the denylist) is rejected on SEND too.
     *
     * @param token the JWT access token
     * @return the jti string, or null if the claim is missing
     */
    public String extractTokenJti(String token) {
        Object jti = extractAllClaims(token).getId();
        if (jti == null || String.valueOf(jti).isBlank()) {
            return null;
        }
        return String.valueOf(jti);
    }

    public String extractJwtId(String token) {
        String jwtId = extractAllClaims(token).getId();
        if (jwtId == null || jwtId.isBlank()) {
            throw new IllegalArgumentException("Invalid token");
        }
        return jwtId;
    }

    /**
     * Extracts the role claim (e.g. "ADMIN", "MENTOR", "LEARNER") from a token.
     * Returns {@code null} if the token predates the role claim and therefore
     * does not carry it — callers must not treat a missing claim as a failure.
     */
    public String extractRole(String token) {
        Object role = extractAllClaims(token).get("role");
        return role == null ? null : String.valueOf(role);
    }

    public Claims extractAllClaims(String token) {
        try {
            return Jwts.parser()
                    .verifyWith(getSigningKey())
                    .requireIssuer(issuer)
                    .requireAudience(audience)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        } catch (JwtException ex) {
            throw new IllegalArgumentException("Invalid token", ex);
        }
    }

    private Map<String, Object> buildAccessClaims(UserDetails userDetails, String tokenId) {
        Map<String, Object> claims = new java.util.LinkedHashMap<>();
        claims.put("tokenType", "access");
        claims.put("tokenId", tokenId);
        claims.put("userId", resolveUserId(userDetails));
        // Role claim lets clients and downstream components (admin UI, feature
        // flags) determine the user's role without a DB round-trip. It is purely
        // informational — authorization is always re-validated server-side from
        // the live User record via getAuthorities().
        claims.put("role", resolveRole(userDetails));
        return claims;
    }

    private Map<String, Object> buildRefreshClaims(UserDetails userDetails, String tokenId) {
        Map<String, Object> claims = new java.util.LinkedHashMap<>();
        claims.put("tokenType", "refresh");
        claims.put("tokenId", tokenId);
        claims.put("userId", resolveUserId(userDetails));
        claims.put("role", resolveRole(userDetails));
        return claims;
    }

    private String resolveRole(UserDetails userDetails) {
        if (userDetails instanceof User user && user.getRole() != null) {
            return user.getRole().name();
        }
        // Fallback for non-User UserDetails implementations: derive from the
        // granted authority, e.g. "ROLE_ADMIN" -> "ADMIN".
        return userDetails.getAuthorities().stream()
                .map(authority -> authority.getAuthority())
                .filter(authority -> authority != null && authority.startsWith("ROLE_"))
                .map(authority -> authority.substring("ROLE_".length()))
                .findFirst()
                .orElse(null);
    }

    private Long resolveUserId(UserDetails userDetails) {
        if (userDetails instanceof User user) {
            return user.getId();
        }
        return null;
    }

    private boolean isTokenExpired(String token) {
        return extractClaim(token, Claims::getExpiration).before(new Date());
    }

    private <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    private SecretKey getSigningKey() {
        return signingKey;
    }
}
