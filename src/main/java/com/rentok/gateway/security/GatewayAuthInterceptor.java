package com.rentok.gateway.security;

import com.rentok.gateway.exception.GatewayException;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.repository.ApiKeyRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class GatewayAuthInterceptor implements HandlerInterceptor {

    public static final String AUTHENTICATED_KEY_ATTR = "authenticatedApiKey";
    private static final String BEARER_PREFIX = "Bearer ";

    private final ApiKeyRepository apiKeyRepository;

    public GatewayAuthInterceptor(ApiKeyRepository apiKeyRepository) {
        this.apiKeyRepository = apiKeyRepository;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || authHeader.length() <= BEARER_PREFIX.length()
                || !authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            throw unauthorized();
        }
        String rawKey = authHeader.substring(BEARER_PREFIX.length()).trim();
        if (!rawKey.startsWith(KeyCrypto.KEY_PREFIX)) {
            throw unauthorized();
        }
        String keyHash = KeyCrypto.sha256Hex(rawKey);
        ApiKey apiKey = apiKeyRepository.findByKeyHash(keyHash)
                .filter(ApiKey::active)
                .orElseThrow(this::unauthorized);

        request.setAttribute(AUTHENTICATED_KEY_ATTR, apiKey);
        return true;
    }

    private GatewayException unauthorized() {
        return new GatewayException(HttpStatus.UNAUTHORIZED, "unauthorized",
                "Missing, unknown, or inactive API key.");
    }
}
