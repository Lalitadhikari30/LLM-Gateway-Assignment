package com.rentok.gateway.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.dto.ChatCompletionRequest;
import com.rentok.gateway.dto.ChatMessage;
import com.rentok.gateway.exception.GatewayException;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.model.UsageLogEntry;
import com.rentok.gateway.provider.LlmProvider;
import com.rentok.gateway.provider.ProviderException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class ChatGatewayService {

    private static final Logger log = LoggerFactory.getLogger(ChatGatewayService.class);

    private final LlmProvider primaryProvider;
    private final LlmProvider fallbackProvider;
    private final GatewayProperties properties;
    private final BudgetCalculator budgetCalculator;
    private final UsageSettlementService settlementService;

    public ChatGatewayService(
            @Qualifier("geminiLlmProvider") LlmProvider primaryProvider,
            @Qualifier("openRouterLlmProvider") LlmProvider fallbackProvider,
            GatewayProperties properties,
            BudgetCalculator budgetCalculator,
            UsageSettlementService settlementService
    ) {
        this.primaryProvider = primaryProvider;
        this.fallbackProvider = fallbackProvider;
        this.properties = properties;
        this.budgetCalculator = budgetCalculator;
        this.settlementService = settlementService;
    }

    public JsonNode complete(ChatCompletionRequest request, ApiKey apiKey) {
        validateRequest(request);

        int effectiveMaxTokens = resolveEffectiveMaxTokens(request.maxTokens());
        long estimateMicro = budgetCalculator.estimateCostMicro(request.messages(), effectiveMaxTokens);

        if (!settlementService.reserve(apiKey.id(), estimateMicro)) {
            throw new GatewayException(HttpStatus.PAYMENT_REQUIRED, "insufficient_budget",
                    "API key budget exceeded.");
        }

        String requestId = UUID.randomUUID().toString();
        long startNanos = System.nanoTime();

        try {
            JsonNode response = primaryProvider.chatCompletion(request.messages(), effectiveMaxTokens);
            settleSuccess(apiKey.id(), requestId, primaryProvider, estimateMicro, response, elapsedMillis(startNanos));
            return response;
        } catch (ProviderException primaryEx) {
            if (primaryEx.isBadRequest()) {
                log.warn("Primary provider {} rejected request with HTTP 400 (no fallback)", primaryProvider.name());
                safeSettleAndLog(apiKey.id(), requestId, primaryProvider, estimateMicro, 0L,
                        0, 0, primaryEx.getStatus(), elapsedMillis(startNanos));
                throw new GatewayException(HttpStatus.BAD_REQUEST, "upstream_bad_request",
                        "Upstream provider rejected the request parameters.");
            }

            logFallbackReason(primaryEx);
            return executeFallback(request, apiKey, estimateMicro, requestId, startNanos, effectiveMaxTokens);
        }
    }

    private JsonNode executeFallback(
            ChatCompletionRequest request,
            ApiKey apiKey,
            long estimateMicro,
            String requestId,
            long startNanos,
            int effectiveMaxTokens
    ) {
        try {
            JsonNode response = fallbackProvider.chatCompletion(request.messages(), effectiveMaxTokens);
            settleSuccess(apiKey.id(), requestId, fallbackProvider, estimateMicro, response, elapsedMillis(startNanos));
            return response;
        } catch (ProviderException fallbackEx) {
            log.warn("Fallback provider {} failed with status {}", fallbackProvider.name(), fallbackEx.getStatus());
            safeSettleAndLog(apiKey.id(), requestId, fallbackProvider, estimateMicro, 0L,
                    0, 0, fallbackEx.getStatus(), elapsedMillis(startNanos));
            throw new GatewayException(HttpStatus.BAD_GATEWAY, "upstream_error",
                    "Both primary and fallback providers failed.");
        }
    }

    private void logFallbackReason(ProviderException ex) {
        if (ex.isConfigError()) {
            log.error("Primary provider {} returned HTTP {} (check provider config/key); falling back to {}",
                    primaryProvider.name(), ex.getStatus(), fallbackProvider.name());
        } else {
            log.warn("Primary provider {} failed (status={}, timeout={}); falling back to {}",
                    primaryProvider.name(), ex.getStatus(), ex.isTimeoutOrConnectionError(), fallbackProvider.name());
        }
    }

    private void settleSuccess(
            UUID keyId,
            String requestId,
            LlmProvider provider,
            long estimateMicro,
            JsonNode response,
            int latencyMs
    ) {
        Optional<BudgetCalculator.TokenUsage> tokenUsage = budgetCalculator.extractTokenUsage(response);
        int promptTokens = tokenUsage.map(BudgetCalculator.TokenUsage::promptTokens).orElse(0);
        int outputTokens = tokenUsage.map(BudgetCalculator.TokenUsage::outputTokens).orElse(0);
        long actualMicro = tokenUsage
                .map(u -> budgetCalculator.calculateActualCostMicro(provider.name(), u.promptTokens(), u.outputTokens()))
                .orElse(estimateMicro);

        safeSettleAndLog(keyId, requestId, provider, estimateMicro, actualMicro,
                promptTokens, outputTokens, HttpStatus.OK.value(), latencyMs);
    }

    private void safeSettleAndLog(
            UUID keyId,
            String requestId,
            LlmProvider provider,
            long estimateMicro,
            long actualMicro,
            int promptTokens,
            int completionTokens,
            int status,
            int latencyMs
    ) {
        try {
            UsageLogEntry logEntry = new UsageLogEntry(
                    null,
                    requestId,
                    keyId,
                    provider.name(),
                    provider.model(),
                    promptTokens,
                    completionTokens,
                    actualMicro,
                    status,
                    latencyMs,
                    Instant.now()
            );
            settlementService.settleAndLog(keyId, estimateMicro, actualMicro, logEntry);
        } catch (Exception ex) {
            log.error("Failed to settle budget or write usage_log for request {}: {}",
                    requestId, ex.getClass().getSimpleName());
        }
    }

    private int elapsedMillis(long startNanos) {
        return (int) Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private void validateRequest(ChatCompletionRequest request) {
        if (request == null) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_request", "Request body is required.");
        }
        if (Boolean.TRUE.equals(request.stream())) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "streaming_not_supported",
                    "Streaming is not supported; set stream=false or omit it.");
        }
        if (request.messages() == null || request.messages().isEmpty()) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_messages",
                    "messages must be a non-empty array.");
        }
        for (ChatMessage message : request.messages()) {
            if (message == null || message.role() == null || message.role().isBlank() || message.content() == null) {
                throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_messages",
                        "Each message must include a non-empty role and content.");
            }
        }
        if (request.maxTokens() != null && request.maxTokens() <= 0) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_max_tokens",
                    "max_tokens must be a positive integer.");
        }
    }

    private int resolveEffectiveMaxTokens(Integer requestedMaxTokens) {
        int cap = Math.max(1, properties.maxTokensCap());
        int fallbackDefault = Math.min(Math.max(1, properties.defaultMaxTokens()), cap);
        if (requestedMaxTokens == null) {
            return fallbackDefault;
        }
        return Math.min(requestedMaxTokens, cap);
    }
}
