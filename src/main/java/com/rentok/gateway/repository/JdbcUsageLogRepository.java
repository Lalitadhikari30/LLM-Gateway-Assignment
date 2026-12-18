package com.rentok.gateway.repository;

import com.rentok.gateway.model.UsageLogEntry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

@Repository
public class JdbcUsageLogRepository implements UsageLogRepository {

    private static final RowMapper<UsageLogEntry> ROW_MAPPER = (rs, rowNum) -> new UsageLogEntry(
            rs.getLong("id"),
            rs.getString("request_id"),
            rs.getObject("key_id", UUID.class),
            rs.getString("provider"),
            rs.getString("model"),
            rs.getInt("prompt_tokens"),
            rs.getInt("completion_tokens"),
            rs.getLong("cost_micro"),
            rs.getInt("status"),
            rs.getInt("latency_ms"),
            rs.getTimestamp("created_at").toInstant()
    );

    private final JdbcTemplate jdbcTemplate;

    public JdbcUsageLogRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void insert(UsageLogEntry entry) {
        String sql = """
                INSERT INTO usage_log (
                    request_id, key_id, provider, model,
                    prompt_tokens, completion_tokens, cost_micro, status, latency_ms, created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        jdbcTemplate.update(
                sql,
                entry.requestId(),
                entry.keyId(),
                entry.provider(),
                entry.model(),
                entry.promptTokens(),
                entry.completionTokens(),
                entry.costMicro(),
                entry.status(),
                entry.latencyMs(),
                Timestamp.from(entry.createdAt())
        );
    }

    @Override
    public List<UsageLogEntry> findRecentByKeyId(UUID keyId, int limit) {
        String sql = """
                SELECT id, request_id, key_id, provider, model,
                       prompt_tokens, completion_tokens, cost_micro, status, latency_ms, created_at
                FROM usage_log
                WHERE key_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """;
        return jdbcTemplate.query(sql, ROW_MAPPER, keyId, limit);
    }
}
