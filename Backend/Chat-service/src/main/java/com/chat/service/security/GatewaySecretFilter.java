package com.chat.service.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

// Rejects every request that did not come through api-gateway.
@Component
public class GatewaySecretFilter extends OncePerRequestFilter {

    static final String SECRET_HEADER = "X-Gateway-Secret";

    private final byte[] expected;

    public GatewaySecretFilter(@Value("${devpilot.gateway-secret}") String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("GATEWAY_SHARED_SECRET must be set for chat-service.");
        }
        this.expected = secret.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().equals("/actuator/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String given = request.getHeader(SECRET_HEADER);
        boolean valid = given != null
                && MessageDigest.isEqual(expected, given.getBytes(StandardCharsets.UTF_8));

        if (!valid) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"status\":401,\"detail\":\"Requests must come through api-gateway.\"}");
            return;
        }

        chain.doFilter(request, response);
    }
}
