package com.invitique.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-IP, per-minute request limits for endpoints that can be brute-forced or spammed
 * (login, OTP, coupon guessing, RSVP spam). In-memory: fine for a single Render instance.
 *
 * Runs after Spring Security's filter chain, so CORS headers are already on a 429 response
 * and the browser can show the message.
 */
@Component
@Slf4j
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;

    /** POST path prefix -> max requests per IP per minute. */
    private static final Map<String, Integer> LIMITS = Map.of(
            "/api/auth/login", 15,
            "/api/auth/register", 10,
            "/api/auth/otp/send", 5,
            "/api/auth/otp/verify", 15,
            "/api/coupons/validate", 20,
            "/api/payments/order", 30,
            "/api/payments/verify", 30,
            // Generous: many guests can share one mobile-carrier IP when an invite is forwarded in a group.
            "/api/public/rsvp", 60,
            // PIN tries on a customized invite's RSVP dashboard (each invite also locks after 5 wrong PINs).
            "/api/public/custom-rsvp", 20
    );

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || limitFor(request.getRequestURI()) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String rule = limitFor(path);
        int limit = LIMITS.get(rule);
        String key = rule + "|" + clientIp(request);
        long now = System.currentTimeMillis();

        if (windows.size() > 50_000) {
            windows.entrySet().removeIf(e -> now - e.getValue().start > WINDOW_MS);
        }
        Window w = windows.compute(key, (k, cur) -> (cur == null || now - cur.start > WINDOW_MS) ? new Window(now) : cur);
        if (w.count.incrementAndGet() > limit) {
            log.warn("Rate limit hit: {} from {}", rule, clientIp(request));
            response.setStatus(429);
            response.setHeader("Retry-After", "60");
            response.setContentType("application/json");
            response.getWriter().write("{\"message\":\"Too many requests. Please wait a minute and try again.\",\"error\":\"Too many requests\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private static String limitFor(String path) {
        if (path == null) return null;
        // "/api/public/rsvp" must match the submit endpoint exactly, not the guest-list / config paths.
        if (path.equals("/api/public/rsvp") || path.equals("/api/public/rsvp/")) return "/api/public/rsvp";
        for (String prefix : LIMITS.keySet()) {
            if (!prefix.equals("/api/public/rsvp") && path.startsWith(prefix)) return prefix;
        }
        return null;
    }

    private static String clientIp(HttpServletRequest request) {
        String cf = request.getHeader("CF-Connecting-IP");
        if (cf != null && !cf.isBlank()) return cf.trim();
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) return xff.split(",")[0].trim();
        return request.getRemoteAddr();
    }

    private static final class Window {
        final long start;
        final AtomicInteger count = new AtomicInteger();

        Window(long start) {
            this.start = start;
        }
    }
}
