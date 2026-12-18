package com.rentok.gateway.service;

import com.rentok.gateway.dto.AdminUsageResponse;
import com.rentok.gateway.dto.CreateKeyRequest;
import com.rentok.gateway.dto.CreateKeyResponse;
import com.rentok.gateway.exception.GatewayException;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.repository.ApiKeyRepository;
import com.rentok.gateway.repository.UsageLogRepository;
import com.rentok.gateway.security.KeyCrypto;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class AdminKeyService {

    private static final BigDecimal MICRO_PER_INR = BigDecimal.valueOf(1_000_000L);
    private static final int RECENT_LIMIT = 20;

    private final ApiKeyRepository apiKeyRepository;
    private final UsageLogRepository usageLogRepository;

    public AdminKeyService(ApiKeyRepository apiKeyRepository, UsageLogRepository usageLogRepository) {
        this.apiKeyRepository = apiKeyRepository;
        this.usageLogRepository = usageLogRepository;
    }

    public CreateKeyResponse createKey(CreateKeyRequest request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_name", "Key name is required.");
        }
        long budgetMicro = toMicroRupees(request.budgetInr());

        String rawKey = KeyCrypto.generateRawKey();
        String keyHash = KeyCrypto.sha256Hex(rawKey);
        ApiKey apiKey = new ApiKey(
                UUID.randomUUID(),
                request.name().trim(),
                keyHash,
                budgetMicro,
                0L,
                true,
                Instant.now()
        );
        apiKeyRepository.insert(apiKey);

        return new CreateKeyResponse(
                apiKey.id(),
                apiKey.name(),
                rawKey,
                apiKey.budgetMicro(),
                apiKey.active(),
                apiKey.createdAt()
        );
    }

    public AdminUsageResponse getUsage(String keyParam) {
        UUID keyId = parseKeyId(keyParam);
        ApiKey apiKey = apiKeyRepository.findById(keyId)
                .orElseThrow(() -> new GatewayException(HttpStatus.NOT_FOUND, "key_not_found",
                        "API key was not found."));

        List<AdminUsageResponse.RecentRequest> recent = usageLogRepository.findRecentByKeyId(keyId, RECENT_LIMIT)
                .stream()
                .map(entry -> new AdminUsageResponse.RecentRequest(
                        entry.requestId(),
                        entry.provider(),
                        entry.model(),
                        entry.promptTokens(),
                        entry.completionTokens(),
                        entry.costMicro(),
                        entry.status(),
                        entry.latencyMs(),
                        entry.createdAt()
                ))
                .toList();

        long remaining = Math.max(0L, apiKey.budgetMicro() - apiKey.spentMicro());
        return new AdminUsageResponse(
                apiKey.id(),
                apiKey.name(),
                apiKey.budgetMicro(),
                apiKey.spentMicro(),
                remaining,
                apiKey.active(),
                recent
        );
    }

    private UUID parseKeyId(String keyParam) {
        if (keyParam == null || keyParam.isBlank()) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_key_id",
                    "Query parameter 'key' is required.");
        }
        try {
            return UUID.fromString(keyParam.trim());
        } catch (IllegalArgumentException ex) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_key_id",
                    "Query parameter 'key' must be a valid UUID.");
        }
    }

    private long toMicroRupees(BigDecimal budgetInr) {
        if (budgetInr == null || budgetInr.compareTo(BigDecimal.ZERO) < 0) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_budget",
                    "budgetInr must be a non-negative number.");
        }
        try {
            return budgetInr.multiply(MICRO_PER_INR)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact();
        } catch (ArithmeticException ex) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_budget",
                    "budgetInr exceeds supported micro-rupee range.");
        }
    }
}
