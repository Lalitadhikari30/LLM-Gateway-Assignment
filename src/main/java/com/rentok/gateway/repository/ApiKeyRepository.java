package com.rentok.gateway.repository;

import com.rentok.gateway.model.ApiKey;

import java.util.Optional;
import java.util.UUID;

public interface ApiKeyRepository {

    void insert(ApiKey apiKey);

    Optional<ApiKey> findByKeyHash(String keyHash);

    Optional<ApiKey> findById(UUID id);

    boolean reserveBudget(UUID keyId, long estimateMicro);

    void settleBudget(UUID keyId, long estimateMicro, long actualMicro);
}
