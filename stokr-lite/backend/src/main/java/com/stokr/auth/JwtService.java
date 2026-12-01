package com.stokr.auth;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Service
public class JwtService {

    private final SecretKey key;
    private final long expiration;
    private final long refreshExpiration;

    static final String TYPE_CLAIM = "typ";
    static final String ACCESS = "access";
    static final String REFRESH = "refresh";

    /** The secret that used to be committed in application.yml; anyone with the repo knows it. */
    private static final String LEAKED_SECRET = "stokr_super_secret_jwt_key_2026_production_key_fixed_12345";

    public JwtService(
            @Value("${jwt.secret}") String secret,
            @Value("${jwt.expiration}") long expiration,
            @Value("${jwt.refresh-expiration}") long refreshExpiration) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32 || LEAKED_SECRET.equals(secret)) {
            throw new IllegalStateException("JWT_SECRET must be set to a private value of at least 32 bytes");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expiration = expiration;
        this.refreshExpiration = refreshExpiration;
    }

    public String generateToken(AuthUser user) {
        return buildToken(user, expiration, ACCESS);
    }

    public String generateRefreshToken(AuthUser user) {
        return buildToken(user, refreshExpiration, REFRESH);
    }

    private String buildToken(AuthUser user, long expirationMs, String type) {
        Date now = new Date();
        return Jwts.builder()
                .subject(user.getEmail())
                .claim("userId", user.getId())
                .claim("role", user.getRole().name())
                .claim(TYPE_CLAIM, type)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + expirationMs))
                .signWith(key)
                .compact();
    }

    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public boolean validateToken(String token) {
        return hasType(token, ACCESS);
    }

    public boolean validateRefreshToken(String token) {
        return hasType(token, REFRESH);
    }

    private boolean hasType(String token, String type) {
        try {
            return type.equals(parseToken(token).get(TYPE_CLAIM, String.class));
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    public String extractEmail(String token) {
        return parseToken(token).getSubject();
    }

    public Long extractUserId(String token) {
        return parseToken(token).get("userId", Long.class);
    }

    public String extractRole(String token) {
        return parseToken(token).get("role", String.class);
    }
}
