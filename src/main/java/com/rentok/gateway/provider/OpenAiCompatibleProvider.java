package com.rentok.gateway.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.dto.ChatMessage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public abstract class OpenAiCompatibleProvider implements LlmProvider {

    private final String name;
    private final RestClient restClient;
    private final GatewayProperties.ProviderProperties config;

    protected OpenAiCompatibleProvider(
            String name,
            RestClient restClient,
            GatewayProperties.ProviderProperties config
    ) {
        this.name = name;
        this.restClient = restClient;
        this.config = config;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String model() {
        return config != null && config.model() != null ? config.model() : "";
    }

    @Override
    public JsonNode chatCompletion(List<ChatMessage> messages, int maxTokens) {
        if (config == null || isBlank(config.apiKey()) || isBlank(config.model()) || isBlank(config.url())) {
            throw new ProviderException(HttpStatus.INTERNAL_SERVER_ERROR.value(), false,
                    "provider_misconfigured", name + " provider configuration is incomplete.");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.model());
        body.put("messages", messages);
        body.put("max_tokens", maxTokens);
        body.put("stream", false);

        try {
            JsonNode response = restClient.post()
                    .uri(config.url())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + config.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            if (response == null) {
                throw new ProviderException(HttpStatus.BAD_GATEWAY.value(), false,
                        "upstream_empty_response", name + " returned an empty response.");
            }
            return response;
        } catch (RestClientResponseException ex) {
            int statusCode = ex.getStatusCode().value();
            if (statusCode == HttpStatus.BAD_REQUEST.value() && isInvalidApiKeyResponse(ex.getResponseBodyAsString())) {
                throw new ProviderException(HttpStatus.UNAUTHORIZED.value(), false, "provider_auth_error",
                        name + " rejected the configured API key.");
            }
            String code = statusCode == HttpStatus.BAD_REQUEST.value() ? "upstream_bad_request" : "upstream_error";
            throw new ProviderException(statusCode, false, code,
                    name + " returned HTTP " + statusCode + ".");
        } catch (ResourceAccessException ex) {
            throw new ProviderException(HttpStatus.GATEWAY_TIMEOUT.value(), true,
                    "upstream_timeout", name + " timed out or was unreachable.");
        } catch (RestClientException ex) {
            if (isIoCause(ex)) {
                throw new ProviderException(HttpStatus.GATEWAY_TIMEOUT.value(), true,
                        "upstream_timeout", name + " timed out or was unreachable.");
            }
            throw new ProviderException(HttpStatus.BAD_GATEWAY.value(), false,
                    "upstream_error", "Failed to communicate with " + name + ".");
        }
    }

    private boolean isInvalidApiKeyResponse(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String lower = body.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("api_key_invalid")
                || lower.contains("valid api key")
                || lower.contains("invalid_api_key");
    }

    private boolean isIoCause(Throwable ex) {
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof IOException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
