package com.rentok.gateway.repository;

import com.rentok.gateway.model.UsageLogEntry;

import java.util.List;
import java.util.UUID;

public interface UsageLogRepository {

    void insert(UsageLogEntry entry);

    List<UsageLogEntry> findRecentByKeyId(UUID keyId, int limit);
}
