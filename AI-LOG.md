# AI Usage Log

## How I Used AI in This Project
I designed the architecture, database schema (`V1__init.sql`), reserve-then-settle budget model, and fallback policy myself upfront, and used **Antigravity (Gemini 4 Hydrogen)** as a coding and debugging assistant across focused phases.

Every change followed strict rules I set at the start of the project:
- Keep the stack strictly minimal (Java 21, Spring Boot 3, `RestClient`, `JdbcTemplate`, Flyway, Neon PostgreSQL — no Spring AI, no H2/SQLite, no Docker/Testcontainers).
- Read all API keys, database credentials, and model IDs from environment variables only.
- Review SQL, transaction boundaries, and security-sensitive code before accepting changes—for example, explicitly verifying the `reserve` and `settle` queries and row-locking behavior before implementing Phase 3.

I mainly leaned on AI to speed up repetitive Spring boilerplate, help diagnose a few non-obvious runtime issues during live testing, and help write JUnit 5 test cases after verifying the logic myself.

## Where AI Assumptions Needed Correction (Caught Through Testing & Review)
1. **Gemini returning HTTP `400` instead of `401` on an invalid API key**:
   - *What happened*: The initial Phase 4 fallback check followed the standard HTTP assumption (`401`/`403`/`404` -> fall back; `400` -> client error, no fallback).
   - *How I caught and fixed it*: While testing the fallback path live with a deliberately bad `GEMINI_API_KEY`, Gemini's OpenAI-compatible endpoint returned HTTP `400` (`"Please pass a valid API key"`), which stopped fallback from firing. Checking the raw `curl` response clarified the issue; I reviewed and accepted an explicit check in `OpenAiCompatibleProvider` to classify invalid-key `400` responses as provider auth errors so failover works reliably.
2. **Model latency (`gemini-3.5-flash` thinking overhead) & timeout exception wrapping**:
   - *What happened*: Live requests to `gemini-3.5-flash` took >106 seconds due to default thinking tokens, hitting the 30s gateway read timeout. In addition, Spring `RestClient` wrapped the `IOException` inside `RestClientException` rather than `ResourceAccessException`, which logged timeouts as generic `upstream_error`.
   - *How I resolved it*: After comparing live latencies directly (`gemini-3.5-flash` at >106s vs `gemini-3.5-flash-lite` at ~1.2s, and confirming `gemini-2.5-flash` returned `404` for new keys), I switched my environment config to `gemini-3.5-flash-lite` and verified the `IOException` cause-unwrapping fix before accepting it.
3. **Test isolation & concurrency edge case**:
   - *What happened*: Running `@SpringBootTest` with Mockito's dynamic agent hung in the local sandbox, and in the 20-parallel-requests concurrency test, having `actual < estimate` meant early threads could settle and refund enough budget for a 4th thread to slip in.
   - *How it was fixed*: Kept fast unit tests free of Mockito using clean in-memory repository doubles, and isolated real database tests into `PostgresIntegrationTest` against my separate Neon test database (`TEST_DB_URL`), making sure each concurrent test request charged the full slot budget with overlap so the row-lock test strictly proved 3 successes and 17 `402`s.

## Where I Overrode AI's Suggestion (and Why)
- **Root endpoint `/` (`200 OK` vs `404`)**: When opening the deployed Railway base URL `/` initially showed `internal_error` (no `/` handler), the AI suggested mapping `NoResourceFoundException` to a `404 not_found` error. I overrode this and mapped `GET /` alongside `GET /health` in `HealthController` instead—keeping `/health` unchanged while ensuring anyone clicking the deployed link in a browser immediately sees `200 {"status":"ok"}`.
- **Keeping `README.md` concise**: Removed the AI-generated environment variable table from `README.md` since `.env.example` already documents all variables cleanly without cluttering the README.

## How I Kept Control Over Quality & Security
- **Secrets**: Kept `.env` excluded in `.gitignore`, checked `git status` and scanned tracked files for secret patterns before committing, and verified no keys, tokens, or prompts are logged.
- **Correctness**: Reviewed transaction boundaries so no DB lock or connection stays open during external LLM calls, and verified `reserve`, `settle`, fallback, and `usage_log` consistency both in unit tests and live against Neon PostgreSQL.

## What I Learned
- A single conditional PostgreSQL `UPDATE` (`WHERE active AND spent_micro + estimate <= budget_micro`) handles concurrent budget enforcement cleanly via row locks without needing Redis or distributed locks.
- Unit tests with mocked HTTP servers are not enough on their own—testing against live provider endpoints early catches real quirks like Gemini's `400` bad-key response and thinking-token latency.
