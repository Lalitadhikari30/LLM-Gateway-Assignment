# Architecture & Engineering Decisions

## 1. What Was Built
I built a Spring Boot 3 (Java 21) LLM gateway that sits between callers and upstream LLM providers (Gemini primary, OpenRouter `:free` fallback). It issues `gw_` virtual API keys backed by SHA-256 hashes in PostgreSQL, enforces per-key budgets atomically in integer micro-rupees (`₹1 = 1,000,000`), logs every attempt synchronously to `usage_log`, and fails over cleanly when the primary provider errors or times out.

## 2. Moving Parts & Request Lifecycle

```mermaid
sequenceDiagram
    participant C as Client
    participant G as Gateway (Spring Boot)
    participant DB as Neon PostgreSQL
    participant P as Gemini (Primary)
    participant F as OpenRouter (Fallback)

    C->>G: POST /v1/chat/completions (Bearer gw_...)
    G->>DB: SELECT api_keys WHERE key_hash = SHA256(key)
    G->>G: Validate body, cap max_tokens, compute estimate
    G->>DB: UPDATE api_keys SET spent_micro += estimate WHERE active AND spent + estimate <= budget
    alt 0 rows updated
        G-->>C: 402 insufficient_budget
    else 1 row reserved (committed before HTTP call)
        G->>P: POST /chat/completions (3s connect, 30s read)
        alt Primary 200 OK
            G->>DB: Tx(UPDATE spent_micro = spent - estimate + actual; INSERT usage_log)
            G-->>C: 200 OK
        else Primary 400 client error
            G->>DB: Tx(refund estimate; INSERT usage_log status=400)
            G-->>C: 400 upstream_bad_request
        else Primary 429/5xx/timeout/401/403/404
            G->>F: POST /chat/completions
            alt Fallback 200 OK
                G->>DB: Tx(settle actual with OpenRouter rate; INSERT usage_log)
                G-->>C: 200 OK
            else Fallback fails
                G->>DB: Tx(refund estimate; INSERT usage_log cost=0)
                G-->>C: 502 upstream_error
            end
        end
    end
```

## 3. Key Decisions & Tradeoffs

| Decision | Options Considered | Choice | Tradeoff |
|---|---|---|---|
| **Streaming** | SSE pass-through vs non-streaming only | Non-streaming (`stream=true` -> `400`) | Simpler validation and deterministic post-call token accounting from `usage`; callers cannot stream tokens incrementally. |
| **Budget unit & pricing** | `double`/`float` INR vs `BIGINT` micro-rupees (`₹1 = 1,000,000`) + notional config prices | `BIGINT` micro-rupees + env-configurable notional rates | Eliminates floating-point rounding drift and allows testing real budget exhaustion on ₹0 free-tier models; requires configuring notional rates if real billing accuracy is needed later. |
| **Reserve-then-settle** | Post-call deduction vs single long DB transaction vs two-phase reserve-then-settle | Two-phase reserve-then-settle (no DB transaction open during HTTP) | Prevents parallel overspend without holding Postgres connections/locks across 1–30s LLM calls; leaves a stale reservation if the gateway crashes mid-request. |
| **Usage logging** | Async queue/batch vs synchronous write in settle transaction | Synchronous write in the same transaction as `spent_micro` settlement | Adds a few milliseconds of DB round-trip, but guarantees `SUM(usage_log.cost_micro) = api_keys.spent_micro` under normal operation. |
| **Fallback policy** | Retry primary + fallback vs single-attempt fallback on non-400 failures | 1 try primary, 1 try fallback (no retry on same provider; no fallback on genuine `400`) | Bounds worst-case latency and duplicate billing; transient primary blips immediately route to the fallback model. |

## 4. Why Budget Enforcement Lives on the Gateway
Callers cannot be trusted to self-report usage or enforce spend limits: a buggy loop, malicious client, or concurrent fan-out from an app server would bypass client-side checks. Enforcing virtual keys, server-side `max_tokens` caps, and atomic budget checks on the gateway ensures every caller only accesses what its `gw_` key permits, and provider API keys never leave the server.

## 5. Concurrency: Two Requests on a Nearly Exhausted Key
When two requests arrive simultaneously for the same key, both execute:
```sql
UPDATE api_keys
SET spent_micro = spent_micro + :estimate
WHERE id = :id AND active = TRUE AND spent_micro + :estimate <= budget_micro;
```
PostgreSQL takes a row-level exclusive lock on that `api_keys` row. Request A evaluates the `WHERE` predicate, increments `spent_micro`, and commits. Request B blocks on the row lock until Request A commits, then PostgreSQL re-evaluates `spent_micro + :estimate <= budget_micro` against Request A's newly committed `spent_micro`. If the remaining balance is insufficient, Request B updates `0` rows and receives `402` without calling any LLM. This is verified in `PostgresIntegrationTest` by firing 20 parallel HTTP requests against a key funded for exactly 3 requests (`3` return `200`, `17` return `402`).

## 6. Fallback Policy & Rationale
- **429, 5xx, timeout, connection error**: Upstream availability/capacity issue -> log `WARN` and try OpenRouter `:free`.
- **401, 403, 404** (plus Google Gemini's OpenAI-endpoint `400` `"Please pass a valid API key"`): Server configuration or key issue -> log `ERROR` (without printing keys) and fall back to keep callers working while alerting operators.
- **Genuine 400**: Caller payload issue -> return `400` immediately and refund reservation (retrying on another provider would likely also fail and waste latency).
- **Both fail**: Return `502`, refund the reservation (`actual_micro = 0`), and record the failed attempt in `usage_log`.

## 7. Intentionally Not Built
- **Streaming (SSE)**: Rejected with `400` to keep token accounting exact.
- **Response caching**: Out of scope and risks stale or cross-key leakage if miskeyed.
- **Admin/Web UI & multi-tenant user auth**: Admin endpoints use a single `X-Admin-Token` env secret.
- **Per-minute rate limiting**: Budget caps total spend; rate limiting is left for a future iteration.

## 8. Least Confident Decision
**Byte-based upper-bound input estimation (`UTF-8 bytes + 16 per message`) + ceiling at highest notional price.**
- *Why it helps*: Because 1 token is typically ~3–4 ASCII bytes (and ~1–2 tokens per multi-byte UTF-8 sequence), counting raw UTF-8 bytes + 16 overhead per message is guaranteed to be an upper bound, preventing post-call budget overruns without bundling a heavy tokenizer.
- *Why I'm least confident*: On a nearly empty key (e.g., `₹0.005` left), a prompt with long text or high `max_tokens` can be rejected with `402` during `reserve` even though its actual cost after tokenization would have fit. Similarly, live testing showed `gemini-3.5-flash` spends significant default thinking tokens (106–119s latency, exceeding the 30s timeout), which required switching to `gemini-3.5-flash-lite` (~1.2s) and ensuring `output_tokens = total_tokens - prompt_tokens` bills thinking tokens accurately.

## 9. Failure Modes & What I Would Add With One More Week
1. **Stale reservation cleanup**: If the gateway process crashes or is killed mid-LLM call, the reserved amount remains in `spent_micro`. With another week, I would write a `PENDING` reservation row with an expiry timestamp and run a periodic reaper to refund reservations older than `read_timeout + buffer`.
2. **Timeout billing mismatch**: A request that times out at 30s refunds the caller locally (`actual_micro = 0`), even though the upstream provider may still finish and bill it.
3. **Per-key rate limits & idempotency keys**: Prevent retry storms from a misbehaving caller and ensure client retries with an `Idempotency-Key` header don't double-charge.
4. **Streaming support**: Parse SSE chunks (`stream_options: {include_usage: true}`) and settle on stream completion/abort.
