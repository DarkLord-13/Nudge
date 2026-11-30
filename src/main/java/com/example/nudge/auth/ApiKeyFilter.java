package com.example.nudge.auth;

import com.example.nudge.ratelimit.RateLimitService;
import com.example.nudge.common.ApiErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.dao.DataAccessException;

/** Authenticates tenant requests and clears thread-local identity even when downstream handling fails. */
@RequiredArgsConstructor
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyFilter extends OncePerRequestFilter {
    private final ApiKeyService keyService;
    private final RateLimitService rateLimitService;
    private final ObjectMapper objectMapper;

    @Override
    protected boolean shouldNotFilter(@NotNull HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/v1/") || path.startsWith("/v1/provider-callbacks/");
    }

    @Override
    protected void doFilterInternal(@NotNull HttpServletRequest request,
                                    @NotNull HttpServletResponse response,
                                    @NotNull FilterChain chain)
            throws ServletException, IOException {

        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            unauthorized(request, response);
            return;
        }

        String rawKey = authorization.substring(7);
        if (!rawKey.matches("ntf_(live|test)_[A-Za-z0-9_-]{40,60}")) {
            unauthorized(request, response);
            return;
        }

        ApiKeyService.AuthenticatedKey key;
        try {
            key = keyService.authenticate(rawKey).orElse(null);
        } catch (DataAccessException exception) {
            logger.error("API key authentication storage unavailable", exception);
            writeError(request, response, 503, "UNAVAILABLE", "The service is temporarily unavailable.");
            return;
        }

        if (key == null) {
            unauthorized(request, response);
            return;
        } else if (!key.tenantActive()) {
            forbidden(request, response);
            return;
        }

        RateLimitService.Result limit = rateLimitService.consume(
                "rl:" + key.tenantId() + ":" + key.keyId(), key.ratePerMinute());
        response.setHeader("X-RateLimit-Limit", Integer.toString(key.ratePerMinute()));
        response.setHeader("X-RateLimit-Remaining", Integer.toString(limit.remaining()));

        if (!limit.allowed()) {
            response.setHeader("Retry-After", Integer.toString(Math.max(1, limit.retryAfterSeconds())));
            writeError(request, response, 429, "RATE_LIMITED", "Request rate limit exceeded.");
            return;
        }

        try {
            keyService.recordUse(key.keyId());
        } catch (DataAccessException exception) {
            logger.error("API key usage storage unavailable", exception);
            writeError(request, response, 503, "UNAVAILABLE", "The service is temporarily unavailable.");
            return;
        }

        TenantContext.set(key.tenantId());
        try {
            chain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

    private void unauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        writeError(request, response, 401, "UNAUTHORIZED", "A valid API key is required.");
    }

    private void forbidden(HttpServletRequest request, HttpServletResponse response) throws IOException {
        writeError(request, response, 403, "FORBIDDEN_PLAN", "This tenant is suspended.");
    }

    private void writeError(HttpServletRequest request, HttpServletResponse response,
                            int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        objectMapper.writeValue(response.getWriter(), ApiErrorResponse.of(code, message, request));
    }

}
