package com.rentok.gateway.security;

import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.exception.GatewayException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class AdminAuthInterceptor implements HandlerInterceptor {

    public static final String ADMIN_TOKEN_HEADER = "X-Admin-Token";

    private final GatewayProperties properties;

    public AdminAuthInterceptor(GatewayProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String configuredToken = properties.adminToken();
        if (configuredToken == null || configuredToken.isBlank()) {
            throw new GatewayException(HttpStatus.INTERNAL_SERVER_ERROR, "gateway_misconfigured",
                    "ADMIN_TOKEN is not configured.");
        }
        String providedToken = request.getHeader(ADMIN_TOKEN_HEADER);
        if (providedToken == null || !KeyCrypto.constantTimeEquals(configuredToken, providedToken)) {
            throw new GatewayException(HttpStatus.UNAUTHORIZED, "unauthorized",
                    "Missing or invalid admin token.");
        }
        return true;
    }
}
