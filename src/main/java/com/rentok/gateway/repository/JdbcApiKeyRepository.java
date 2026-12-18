package com.rentok.gateway.repository;

import com.rentok.gateway.model.ApiKey;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcApiKeyRepository implements ApiKeyRepository {

    private static final RowMapper<ApiKey> ROW_MAPPER = (rs, rowNum) -> new ApiKey(
            rs.getObject("id", UUID.class),
            rs.getString("name"),
            rs.getString("key_hash"),
            rs.getLong("budget_micro"),
            rs.getLong("spent_micro"),
            rs.getBoolean("active"),
            rs.getTimestamp("created_at").toInstant()
    );

    private final JdbcTemplate jdbcTemplate;

    public JdbcApiKeyRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void insert(ApiKey apiKey) {
        String sql = """
                INSERT INTO api_keys (id, name, key_hash, budget_micro, spent_micro, active, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;
        jdbcTemplate.update(
                sql,
                apiKey.id(),
                apiKey.name(),
                apiKey.keyHash(),
                apiKey.budgetMicro(),
                apiKey.spentMicro(),
                apiKey.active(),
                Timestamp.from(apiKey.createdAt())
        );
    }

    @Override
    public Optional<ApiKey> findByKeyHash(String keyHash) {
        String sql = """
                SELECT id, name, key_hash, budget_micro, spent_micro, active, created_at
                FROM api_keys
                WHERE key_hash = ?
                """;
        return jdbcTemplate.query(sql, ROW_MAPPER, keyHash).stream().findFirst();
    }

    @Override
    public Optional<ApiKey> findById(UUID id) {
        String sql = """
                SELECT id, name, key_hash, budget_micro, spent_micro, active, created_at
                FROM api_keys
                WHERE id = ?
                """;
        return jdbcTemplate.query(sql, ROW_MAPPER, id).stream().findFirst();
    }

    @Override
    public boolean reserveBudget(UUID keyId, long estimateMicro) {
        String sql = """
                UPDATE api_keys
                SET spent_micro = spent_micro + ?
                WHERE id = ?
                  AND active = TRUE
                  AND spent_micro + ? <= budget_micro
                """;
        return jdbcTemplate.update(sql, estimateMicro, keyId, estimateMicro) > 0;
    }

    @Override
    public void settleBudget(UUID keyId, long estimateMicro, long actualMicro) {
        String sql = """
                UPDATE api_keys
                SET spent_micro = GREATEST(0, spent_micro - ? + ?)
                WHERE id = ?
                """;
        jdbcTemplate.update(sql, estimateMicro, actualMicro, keyId);
    }
}
