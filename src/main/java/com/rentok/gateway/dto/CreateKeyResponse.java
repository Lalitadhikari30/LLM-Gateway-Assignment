package com.rentok.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.UUID;

public record CreateKeyResponse(
        UUID id,
        String name,
        String key,
        @JsonProperty("budget_micro") long budgetMicro,
        boolean active,
        @JsonProperty("created_at") Instant createdAt
) {
}
