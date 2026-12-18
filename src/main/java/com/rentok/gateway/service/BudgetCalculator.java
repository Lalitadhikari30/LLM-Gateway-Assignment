package com.rentok.gateway.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.dto.ChatMessage;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

@Component
public class BudgetCalculator {

    private static final int PER_MESSAGE_OVERHEAD_TOKENS = 16;
    private static final BigInteger ONE_MILLION = BigInteger.valueOf(1_000_000L);
    private static final BigInteger ROUND_UP_OFFSET = BigInteger.valueOf(999_999L);

    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;

    public BudgetCalculator(GatewayProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public int estimateInputTokens(List<ChatMessage> messages) {
        long total = 0L;
        for (ChatMessage message : messages) {
            total += utf8ByteLength(message.role());
            total += utf8ByteLength(message.content());
            total += PER_MESSAGE_OVERHEAD_TOKENS;
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    public long estimateCostMicro(List<ChatMessage> messages, int cappedMaxTokens) {
        int inputTokens = estimateInputTokens(messages);
        GatewayProperties.PricingProperties pricing = properties.pricing();
        long maxInputRate = Math.max(
                pricing.gemini().inputMicroPerMillion(),
                pricing.openrouter().inputMicroPerMillion()
        );
        long maxOutputRate = Math.max(
                pricing.gemini().outputMicroPerMillion(),
                pricing.openrouter().outputMicroPerMillion()
        );
        return computeCostMicro(inputTokens, cappedMaxTokens, maxInputRate, maxOutputRate);
    }

    public long calculateActualCostMicro(String provider, int promptTokens, int outputTokens) {
        GatewayProperties.ProviderRate rate = rateForProvider(provider);
        return computeCostMicro(promptTokens, outputTokens, rate.inputMicroPerMillion(), rate.outputMicroPerMillion());
    }

    public Optional<TokenUsage> extractTokenUsage(JsonNode response) {
        if (response == null) {
            return Optional.empty();
        }
        JsonNode usage = response.get("usage");
        if (usage == null || !usage.isObject()) {
            return Optional.empty();
        }
        boolean hasPrompt = usage.hasNonNull("prompt_tokens");
        boolean hasTotal = usage.hasNonNull("total_tokens");
        boolean hasCompletion = usage.hasNonNull("completion_tokens");
        if (!hasPrompt && !hasTotal && !hasCompletion) {
            return Optional.empty();
        }
        int promptTokens = Math.max(0, usage.path("prompt_tokens").asInt(0));
        int outputTokens;
        if (hasTotal) {
            outputTokens = Math.max(0, usage.get("total_tokens").asInt(0) - promptTokens);
        } else {
            outputTokens = Math.max(0, usage.path("completion_tokens").asInt(0));
        }
        return Optional.of(new TokenUsage(promptTokens, outputTokens));
    }

    private GatewayProperties.ProviderRate rateForProvider(String provider) {
        if ("openrouter".equalsIgnoreCase(provider)) {
            return properties.pricing().openrouter();
        }
        return properties.pricing().gemini();
    }

    private long computeCostMicro(long inputTokens, long outputTokens, long inputRate, long outputRate) {
        BigInteger inputMicros = BigInteger.valueOf(Math.max(0L, inputTokens))
                .multiply(BigInteger.valueOf(Math.max(0L, inputRate)));
        BigInteger outputMicros = BigInteger.valueOf(Math.max(0L, outputTokens))
                .multiply(BigInteger.valueOf(Math.max(0L, outputRate)));
        BigInteger totalNumerator = inputMicros.add(outputMicros);
        if (totalNumerator.signum() == 0) {
            return 0L;
        }
        return totalNumerator.add(ROUND_UP_OFFSET).divide(ONE_MILLION).longValueExact();
    }

    private long utf8ByteLength(Object value) {
        if (value == null) {
            return 0L;
        }
        if (value instanceof String str) {
            return str.getBytes(StandardCharsets.UTF_8).length;
        }
        try {
            return objectMapper.writeValueAsBytes(value).length;
        } catch (JsonProcessingException ex) {
            return value.toString().getBytes(StandardCharsets.UTF_8).length;
        }
    }

    public record TokenUsage(int promptTokens, int outputTokens) {
    }
}
