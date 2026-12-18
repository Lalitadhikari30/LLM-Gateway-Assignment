package com.rentok.gateway.model;

import java.time.Instant;
import java.util.UUID;

public record ApiKey(
        UUID id,
        String name,
        String keyHash,
        long budgetMicro,
        long spentMicro,
        boolean active,
        Instant createdAt
) {
}
