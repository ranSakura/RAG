package io.github.ransakura.rag.auth.security;

import io.github.ransakura.rag.auth.config.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JwtServiceTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void shouldGenerateAndParseToken() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret(SECRET);
        properties.setExpire(Duration.ofHours(2));
        JwtService jwtService = new JwtService(properties);

        String token = jwtService.generateToken(7L, "alice");

        assertNotNull(token);
        assertEquals("alice", jwtService.extractUsername(token));
        Claims claims = jwtService.parse(token);
        assertEquals(7L, ((Number) claims.get("uid")).longValue());
        assertNotNull(claims.getIssuedAt());
        assertNotNull(claims.getExpiration());
    }

    @Test
    void shouldRejectShortSecret() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("too-short");

        assertThrows(IllegalStateException.class, () -> new JwtService(properties));
    }

    @Test
    void shouldRejectExpiredToken() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret(SECRET);
        JwtService jwtService = new JwtService(properties);
        String expired = Jwts.builder()
                .setSubject("alice")
                .setIssuedAt(Date.from(Instant.now().minusSeconds(120)))
                .setExpiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();

        assertThrows(ExpiredJwtException.class, () -> jwtService.parse(expired));
    }
}
