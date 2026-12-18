package com.rentok.gateway.provider;

import com.rentok.gateway.config.GatewayProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component("openRouterLlmProvider")
public class OpenRouterLlmProvider extends OpenAiCompatibleProvider {

    public OpenRouterLlmProvider(RestClient llmRestClient, GatewayProperties properties) {
        super("openrouter", llmRestClient, properties.openrouter());
    }
}
