CREATE TABLE api_keys (
    id UUID PRIMARY KEY,
    name TEXT NOT NULL,
    key_hash TEXT NOT NULL UNIQUE,
    budget_micro BIGINT NOT NULL CHECK (budget_micro >= 0),
    spent_micro BIGINT NOT NULL DEFAULT 0 CHECK (spent_micro >= 0),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE usage_log (
    id BIGSERIAL PRIMARY KEY,
    request_id TEXT NOT NULL,
    key_id UUID NOT NULL REFERENCES api_keys(id),
    provider TEXT NOT NULL,
    model TEXT NOT NULL,
    prompt_tokens INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    cost_micro BIGINT NOT NULL DEFAULT 0,
    status INTEGER NOT NULL,
    latency_ms INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_usage_log_key_created_at ON usage_log (key_id, created_at DESC);
