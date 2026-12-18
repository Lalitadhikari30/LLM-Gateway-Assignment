package com.rentok.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record AdminUsageResponse(
        @JsonProperty("key_id") UUID keyId,
        String name,
        @JsonProperty("budget_micro") long budgetMicro,
        @JsonProperty("spent_micro") long spentMicro,
        @JsonProperty("remaining_micro") long remainingMicro,
        boolean active,
        @JsonProperty("recent_requests") List<RecentRequest> recentRequests
) {
    public record RecentRequest(
            @JsonProperty("request_id") String requestId,
            String provider,
            String model,
            @JsonProperty("prompt_tokens") int promptTokens,
            @JsonProperty("completion_tokens") int completionTokens,
            @JsonProperty("cost_micro") long costMicro,
            int status,
            @JsonProperty("latency_ms") int latencyMs,
            @JsonProperty("created_at") Instant createdAt
    ) {
    }
}
