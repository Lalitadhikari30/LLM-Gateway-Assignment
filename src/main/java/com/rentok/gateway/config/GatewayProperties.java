package com.rentok.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(
        String adminToken,
        int maxTokensCap,
        int defaultMaxTokens,
        int connectTimeoutMs,
        int readTimeoutMs,
        ProviderProperties gemini,
        ProviderProperties openrouter,
        PricingProperties pricing
) {
    public record ProviderProperties(
            String apiKey,
            String model,
            String url
    ) {
    }

    public record PricingProperties(
            ProviderRate gemini,
            ProviderRate openrouter
    ) {
    }

    public record ProviderRate(
            long inputMicroPerMillion,
            long outputMicroPerMillion
    ) {
    }
}
