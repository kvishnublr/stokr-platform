package com.stokr.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JwtServiceTest {

    private static final String SECRET = "test-secret-that-is-long-enough-for-hs256-signing";

    private static AuthUser user() {
        return AuthUser.builder().id(7L).email("a@b.c").passwordHash("x").role(AuthRole.TRADER).enabled(true).build();
    }

    @Test
    void refusesMissingShortOrLeakedSecret() {
        assertThrows(IllegalStateException.class, () -> new JwtService(null, 1000, 1000));
        assertThrows(IllegalStateException.class, () -> new JwtService("short", 1000, 1000));
        assertThrows(IllegalStateException.class, () ->
                new JwtService("stokr_super_secret_jwt_key_2026_production_key_fixed_12345", 1000, 1000));
    }

    @Test
    void accessAndRefreshTokensAreNotInterchangeable() {
        JwtService jwt = new JwtService(SECRET, 60_000, 60_000);
        String access = jwt.generateToken(user());
        String refresh = jwt.generateRefreshToken(user());

        assertTrue(jwt.validateToken(access));
        assertFalse(jwt.validateToken(refresh), "a refresh token must not authenticate API calls");
        assertTrue(jwt.validateRefreshToken(refresh));
        assertFalse(jwt.validateRefreshToken(access), "an access token must not mint new tokens");
    }

    @Test
    void rejectsTokenSignedWithAnotherKey() {
        JwtService other = new JwtService("another-secret-that-is-also-long-enough-for-hs256", 60_000, 60_000);
        JwtService jwt = new JwtService(SECRET, 60_000, 60_000);
        assertFalse(jwt.validateToken(other.generateToken(user())));
        assertFalse(jwt.validateToken("not-a-jwt"));
    }
}
