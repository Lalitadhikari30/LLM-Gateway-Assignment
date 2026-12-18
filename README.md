# LLM Gateway

A lightweight Spring Boot 3 (Java 21) LLM gateway that sits between callers and LLM providers, providing virtual API keys, atomic per-key INR micro-rupee budgets, synchronous PostgreSQL usage logging, and automatic primary-to-fallback routing.

## Features
- **OpenAI-compatible proxy (`POST /v1/chat/completions`)**: Non-streaming chat completions (`messages`, `max_tokens`); server enforces model selection and caps `max_tokens`. Rejects `stream=true` with `400`.
- **Virtual API keys (`POST /admin/keys`)**: Protected by `X-Admin-Token`. Generates `gw_` keys with `SecureRandom` (32 bytes), stores only `SHA-256` hashes, and returns the raw key once.
- **Atomic per-key budget enforcement**: Reserves estimated upper-bound cost (`UTF-8 bytes + 16` per message + capped `max_tokens`) in `api_keys` using one conditional PostgreSQL `UPDATE` before calling the provider (`402` on 0 rows), then settles actual cost (`total_tokens - prompt_tokens` to include thinking tokens) and writes `usage_log` in one transaction after the call.
- **Automatic provider fallback**: Calls Gemini primary (`RestClient`, 3s connect / 30s read timeout) and falls back to OpenRouter `:free` on `429`, `5xx`, timeouts, connection errors, and provider auth/config errors (`401`, `403`, `404`, plus Gemini's `400` invalid-key response). Does not fall back on genuine `400` request errors. Returns `502` and refunds reservation if both fail.
- **Usage inspection (`GET /admin/usage?key={keyId}`)**: Returns budget, spent, remaining micro-rupees (`₹1 = 1,000,000`), and the last 20 requests.
- **Consistent JSON errors**: All `4xx`/`5xx` responses use `{"error":{"code":"...","message":"..."}}`.

## Tech Stack
- Java 21, Spring Boot 3.4.1, Maven
- Spring `RestClient` (no Spring AI)
- PostgreSQL (Neon) + Flyway (`V1__init.sql`) + `JdbcTemplate`
- JUnit 5 (unit tests + Neon `TEST_DB_URL` concurrency/fallback integration tests)
- Multi-stage `Dockerfile` for Railway

## Environment Variables

Copy `.env.example` to `.env` for local development (never commit `.env`):

| Variable | Required | Default | Description |
|---|---|---|---|
| `PORT` | No | `8080` | HTTP port |
| `DB_URL` | Yes | — | JDBC PostgreSQL URL (`jdbc:postgresql://HOST/DB?sslmode=require`) |
| `DB_USER` | Yes | — | PostgreSQL username |
| `DB_PASSWORD` | Yes | — | PostgreSQL password |
| `ADMIN_TOKEN` | Yes | — | Secret token for `X-Admin-Token` admin endpoints |
| `GEMINI_API_KEY` | Yes | — | Gemini API key |
| `GEMINI_MODEL` | Yes | — | Primary model ID (e.g. `gemini-3.5-flash-lite`) |
| `OPENROUTER_API_KEY` | Yes | — | OpenRouter API key |
| `OPENROUTER_MODEL` | Yes | — | Fallback `:free` model ID |
| `MAX_TOKENS_CAP` | No | `1024` | Server-side upper cap on `max_tokens` |
| `DEFAULT_MAX_TOKENS` | No | `256` | Default `max_tokens` when omitted |
| `GEMINI_INPUT_MICRO_PER_MILLION` | No | `10000000` | Notional input price (micro-INR per 1M tokens) |
| `GEMINI_OUTPUT_MICRO_PER_MILLION` | No | `40000000` | Notional output price (micro-INR per 1M tokens) |
| `OPENROUTER_INPUT_MICRO_PER_MILLION` | No | `15000000` | Notional fallback input price |
| `OPENROUTER_OUTPUT_MICRO_PER_MILLION` | No | `60000000` | Notional fallback output price |
| `TEST_DB_URL` | Test only | — | Separate Neon PostgreSQL JDBC URL for `PostgresIntegrationTest` |

## Local Setup & Run

1. Ensure **Java 21** and **Maven 3.9+** are available.
2. Create a `.env` file based on `.env.example` and populate your Neon Postgres, Gemini, OpenRouter, and `ADMIN_TOKEN` values. Flyway automatically creates `api_keys` and `usage_log` on startup.
3. Build and run:
   ```bash
   mvn -DskipTests package
   java -jar target/llm-gateway-0.0.1-SNAPSHOT.jar
   ```

## Tests

- **Unit & slice tests** (run anywhere without a DB):
  ```bash
  mvn test
  ```
- **Full suite including real Neon PostgreSQL concurrency & fallback tests** (requires `TEST_DB_URL`, plus `DB_USER`/`DB_PASSWORD` or `TEST_DB_USER`/`TEST_DB_PASSWORD` exported in your shell):
  ```bash
  mvn test
  ```
  `PostgresIntegrationTest` truncates `usage_log` and `api_keys` before each test—always point `TEST_DB_URL` at a dedicated test database, never your dev/prod database.

## API Examples

### Health Check
```bash
curl -s http://localhost:8080/health
```

### Create a Virtual Key (`₹0.05` = `50000` micro-rupees)
```bash
curl -s -X POST http://localhost:8080/admin/keys \
  -H "X-Admin-Token: $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"demo-key","budgetInr":0.05}'
```

### Chat Completion
```bash
curl -s -X POST http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer gw_YOUR_KEY" \
  -H "Content-Type: application/json" \
  -d '{"messages":[{"role":"user","content":"Hello"}],"max_tokens":100}'
```

### Check Key Usage
```bash
curl -s "http://localhost:8080/admin/usage?key=KEY_UUID" \
  -H "X-Admin-Token: $ADMIN_TOKEN"
```

## Deploy (Railway + Neon)
1. Create two Neon databases (`neondb` for deploy, `llm_gateway_test` for tests).
2. Connect this GitHub repo to a Railway service (Railway builds the multi-stage `Dockerfile`).
3. Set env variables in Railway: `DB_URL`, `DB_USER`, `DB_PASSWORD`, `ADMIN_TOKEN`, `GEMINI_API_KEY`, `GEMINI_MODEL`, `OPENROUTER_API_KEY`, `OPENROUTER_MODEL`, and `JAVA_TOOL_OPTIONS=-Xmx256m`.
4. Generate a Railway public domain and verify `GET /health` and `POST /v1/chat/completions`.
