package com.rentok.gateway.service;

import com.rentok.gateway.model.UsageLogEntry;
import com.rentok.gateway.repository.ApiKeyRepository;
import com.rentok.gateway.repository.UsageLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class UsageSettlementService {

    private final ApiKeyRepository apiKeyRepository;
    private final UsageLogRepository usageLogRepository;

    public UsageSettlementService(ApiKeyRepository apiKeyRepository, UsageLogRepository usageLogRepository) {
        this.apiKeyRepository = apiKeyRepository;
        this.usageLogRepository = usageLogRepository;
    }

    public boolean reserve(UUID keyId, long estimateMicro) {
        return apiKeyRepository.reserveBudget(keyId, estimateMicro);
    }

    @Transactional
    public void settleAndLog(UUID keyId, long estimateMicro, long actualMicro, UsageLogEntry logEntry) {
        apiKeyRepository.settleBudget(keyId, estimateMicro, actualMicro);
        usageLogRepository.insert(logEntry);
    }
}
