package com.auth.service.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

// Rejects every request that did not come through api-gateway.
// Requests without the correct secret get 401 before any login or session code runs.
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class GatewaySecretFilter extends OncePerRequestFilter {
    static final String SECRET_HEADER = "X-Gateway-Secret";

    // The expected secret as bytes, stored once so each request only compares.
    private final byte[] expected;

    public GatewaySecretFilter(@Value("${devpilot.gateway-secret}") String secret) {
        // Fail at startup, not on the first request, if the secret is missing or blank.
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("GATEWAY_SHARED_SECRET must be set for auth-service.");
        }
        this.expected = secret.getBytes(StandardCharsets.UTF_8);
    }

    // The health check stays open, so you can see the service is running without the secret.
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().equals("/actuator/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String given = request.getHeader(SECRET_HEADER);

        // MessageDigest.isEqual compares in constant time, so timing reveals nothing about the secret.
        boolean valid = given != null
                && MessageDigest.isEqual(expected, given.getBytes(StandardCharsets.UTF_8));

        if (!valid) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"status\":401,\"detail\":\"Requests must come through api-gateway.\"}");
            return;
        }

        filterChain.doFilter(request, response);
    }
}
