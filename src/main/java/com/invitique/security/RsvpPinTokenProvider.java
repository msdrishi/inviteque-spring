package com.invitique.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/**
 * View-only passes for one custom invite's RSVP dashboard, given out after a correct PIN.
 * Signed with a key of their own, so a pass can never work as a user login and a login never as a pass.
 */
@Component
public class RsvpPinTokenProvider {

    static final Duration LIFETIME = Duration.ofHours(24);

    private final SecretKey key;

    public RsvpPinTokenProvider(@Value("${app.jwt.secret}") String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            this.key = Keys.hmacShaKeyFor(mac.doFinal("custom-rsvp-pin".getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not prepare the RSVP pass key", e);
        }
    }

    public String generate(String code, int pinVersion) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(code)
                .claim("pv", pinVersion)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(LIFETIME)))
                .signWith(key)
                .compact();
    }

    public boolean isValid(String token, String code, int pinVersion) {
        if (token == null || token.isBlank()) return false;
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            return code.equals(claims.getSubject()) && Integer.valueOf(pinVersion).equals(claims.get("pv", Integer.class));
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }
}
