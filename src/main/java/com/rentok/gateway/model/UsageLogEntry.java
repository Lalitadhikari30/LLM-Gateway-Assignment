package com.rentok.gateway.model;

import java.time.Instant;
import java.util.UUID;

public record UsageLogEntry(
        Long id,
        String requestId,
        UUID keyId,
        String provider,
        String model,
        int promptTokens,
        int completionTokens,
        long costMicro,
        int status,
        int latencyMs,
        Instant createdAt
) {
}
