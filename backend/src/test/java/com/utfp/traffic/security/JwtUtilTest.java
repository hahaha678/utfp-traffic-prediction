package com.utfp.traffic.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JwtUtilTest {
    private static final String TEST_SECRET = "UTFP_Unit_Test_Secret_Key_At_Least_32_Bytes_Long!";

    @Test
    void generateAndParseTokenRoundTrip() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 24);
        String token = jwtUtil.generateToken(42L, "admin", "ADMIN");

        assertNotNull(token);
        assertFalse(token.isBlank());

        Claims claims = jwtUtil.parseToken(token);
        assertEquals("admin", claims.getSubject());
        assertEquals(42L, ((Number) claims.get("userId")).longValue());
        assertEquals("ADMIN", claims.get("role", String.class));
        assertNotNull(claims.getIssuedAt());
        assertNotNull(claims.getExpiration());
        assertTrue(claims.getExpiration().after(claims.getIssuedAt()));
    }

    @Test
    void tamperedTokenIsRejected() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 24);
        String token = jwtUtil.generateToken(7L, "dispatcher", "DISPATCHER");
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("aa") ? "bb" : "aa");

        assertThrows(JwtException.class, () -> jwtUtil.parseToken(tampered));
    }

    @Test
    void tokenSignedWithDifferentKeyIsRejected() {
        JwtUtil issuer = new JwtUtil(TEST_SECRET, 24);
        JwtUtil verifier = new JwtUtil("Another_Different_Secret_Key_At_Least_32_Bytes!!", 24);
        String token = issuer.generateToken(1L, "admin", "ADMIN");

        assertThrows(JwtException.class, () -> verifier.parseToken(token));
    }
}
