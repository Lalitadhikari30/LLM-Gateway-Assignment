package com.rentok.gateway.provider;

import com.rentok.gateway.config.GatewayProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component("geminiLlmProvider")
public class GeminiLlmProvider extends OpenAiCompatibleProvider {

    public GeminiLlmProvider(RestClient llmRestClient, GatewayProperties properties) {
        super("gemini", llmRestClient, properties.gemini());
    }
}
