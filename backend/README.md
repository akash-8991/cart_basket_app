# SmartCart backend (Phase 3)

Kotlin/Ktor service implementing the frozen contract in `../contracts/openapi/openapi.yaml`. Plan: [`docs/phase3/PLAN.md`](../docs/phase3/PLAN.md); decisions D-015 – D-020 in [`docs/DECISIONS.md`](../docs/DECISIONS.md).

## Test

```bash
./gradlew test
```

Needs only JDK 21. Tests start an embedded PostgreSQL 16 (one per test JVM, a fresh database per test), so Docker is not required.

What the suite guarantees:

- **Contract:** handlers are tested with `assertContract(...)`, which validates the real response (status, content type, body) against the OpenAPI schemas with format checks on and write-only fields (passwords) forbidden. `ContractValidatorTest` proves the checker rejects bad responses.
- **Coverage:** `RouteCoverageTest` fails if a contract operation is neither routed nor listed in `src/test/resources/pending-operations.txt`, or if a `/v1` route isn't in the contract. The pending list must be empty at the end of Phase 3.
- **Errors:** `ErrorCatalogueTest` keeps `ErrorCode`, `contracts/error-codes.yaml` and the OpenAPI enum identical.
- **Logs:** `LogRedactionTest` runs the production `logback.xml` and checks that passwords, tokens, emails and API keys are masked.

## Run locally

Needs PostgreSQL 16 (Homebrew: `brew services start postgresql@16`); Redis is optional in development (`brew services start redis`). One-time setup:

```bash
createuser smartcart && createdb -O smartcart smartcart
```

Then:

```bash
./gradlew run      # http://127.0.0.1:8080 — migrations run at startup
```

| Variable | Default | Notes |
|---|---|---|
| `SMARTCART_ENV` | `dev` | `dev`, `test` or `prod`. `prod` refuses development defaults. |
| `SMARTCART_HOST` / `SMARTCART_PORT` | `127.0.0.1` / `8080` | |
| `SMARTCART_DB_URL` | `jdbc:postgresql://localhost:5432/smartcart` | |
| `SMARTCART_DB_USER` / `SMARTCART_DB_PASSWORD` | `smartcart` / empty | Password required in `prod`. |
| `SMARTCART_STUBS_PHASE4` | `true` in dev, else `false` | Fixture-backed Phase 4 endpoints (D-020); rejected in `prod`. |
| `SMARTCART_METRICS` | `true` | Prometheus text at `/metrics`. Keep it off the public network. |
| `SMARTCART_SECRET_KEY` | random per process | Base64, ≥ 32 bytes. Keys IP hashes, recovery codes, idempotency fingerprints, challenge IDs. Required in `prod`. |
| `SMARTCART_JWT_PRIVATE_KEY` / `SMARTCART_JWT_PUBLIC_KEY` | generated per process | Base64 DER (PKCS#8 / X.509) ES256 pair. Required in `prod`; dev tokens die on restart. |
| `SMARTCART_REDIS_URL` | unset → in-memory | e.g. `redis://localhost:6379`. Rate limits, lockouts, idempotency keys. Required in `prod`. |

Generate production keys:

```bash
openssl ecparam -name prime256v1 -genkey -noout -out jwt.pem
openssl pkcs8 -topk8 -nocrypt -in jwt.pem -outform DER | base64     # SMARTCART_JWT_PRIVATE_KEY
openssl ec -in jwt.pem -pubout -outform DER | base64                 # SMARTCART_JWT_PUBLIC_KEY
openssl rand -base64 48                                              # SMARTCART_SECRET_KEY
```

In development, password-reset codes and user-ID reminders are written to the `email_outbox` table instead of being emailed (no mail provider yet); the service refuses to start in `prod` with that sink:

```bash
psql -U smartcart -d smartcart -c "select recipient, template, params from email_outbox order by id desc limit 5"
```

| `SMARTCART_ADMIN_TOKEN` | unset → no admin API | ≥ 32 chars. Enables the operator API under `/admin`. |
| `SMARTCART_REQUIRE_PROVIDER_APPROVAL` | `false` in dev, else `true` | Providers need an approval record to be `enabled` (D-021). Cannot be `false` in `prod`. |
| `SMARTCART_FLAG_CACHE_SECONDS` | `5` | Longest time an instance serves a stale flag. |
| `SMARTCART_AI_LIVE` | `false` | Live Claude calls for chat intent extraction (D-022, D-037). When on, `ANTHROPIC_API_KEY` must be in the server's environment (the server won't start without it); each call gives up after 20 s and retries twice, and any failure is answered by the deterministic path. Off → a deterministic stand-in model. |
| `SMARTCART_AI_DAILY_CAP` | `20000` | Most model calls per day across all users (D-040); `0` stops every call. Each person also has a daily budget of 200. |

### Live Claude in development (Phase 4.7)

```bash
export ANTHROPIC_API_KEY=...          # from your own environment; never in the repo, a file or the app
SMARTCART_AI_LIVE=true ./gradlew run  # chat now calls claude-opus-5-5 for intent extraction
tools/ai-live-smoke.sh                # the prompt-injection smoke set against the live model (17 calls)
```

A chat turn uses the model only with `chat.ai.enabled` on, the person's AI-processing consent, within their daily budget (200 calls) and the daily cap across everyone, and while the circuit breaker is closed: after 5 failed calls in a row the model isn't called for 60 s (`smartcart_ai_circuit_state` is 1 while open). Turning `chat.ai.enabled` off through the operator API sends everyone to the deterministic path at once.

### Operator API (feature flags, kill switches, provider approvals)

Not part of the public contract; keep it on an internal network. Every call needs the admin token and an `X-Operator` name; every change needs a reason and is written to the audit log.

```bash
A="Authorization: Bearer $SMARTCART_ADMIN_TOKEN"; O="X-Operator: your.name"; J="Content-Type: application/json"
curl -H "$A" -H "$O" localhost:8080/admin/flags
# Kill switch (takes effect on every instance within SMARTCART_FLAG_CACHE_SECONDS):
curl -X PUT -H "$A" -H "$O" -H "$J" localhost:8080/admin/flags/provider.blinkit.kill -d '{"enabled":true,"reason":"INC-123"}'
# Record a completed provider approval (docs/phase0/provider-matrix.md template):
curl -X PUT -H "$A" -H "$O" -H "$J" localhost:8080/admin/providers/blinkit/approval \
  -d '{"adapter_version":"1.0.0","approved_by":"product, security, legal","record_url":"https://…","reason":"approval complete"}'
```

### Phase 4 stubs (development only)

With `SMARTCART_STUBS_PHASE4=true` (the dev default), comparison, cart tasks, deep links, history, dashboard and recommendations answer from `contracts/fixtures` (D-020), marked `X-SmartCart-Stub: phase4`. The data is canned, but the rules are real: to start a cart task, the operator API must turn on `automation.global.enabled` and `provider.<key>.enabled` (plus an approval record unless approvals are waived in dev), and the user must grant `automation.<key>`; history import needs `history.import.enabled` and `history.<key>`. Reading a running task or import advances it one step. In production every one of these endpoints answers `service_unavailable`.

### Running the app against this backend

```bash
./gradlew run                                                     # backend on :8080
cd ../android && ./gradlew installDebug -Psmartcart.backendUrl=http://10.0.2.2:8080   # emulator → host
```

Without `-Psmartcart.backendUrl` the app keeps using the fixture fakes. With it, auth, account, providers and chat use this backend (D-023). Chat answers deterministically until the user grants `ai_processing` (there is no consent screen for it yet; Phase 3 contract gap 12), and providers stay `disabled` until enabled through the operator API.

`tools/backend-integration.sh` starts a fresh backend and runs the app's HTTP layer against it (JVM); add `device` to also run the full journey on an API 36 emulator.

Operational endpoints (not in the public contract): `/healthz` (process up), `/readyz` (database reachable), `/metrics`.

Every response carries `X-Correlation-Id` (the client's UUID, or a generated one) and `Cache-Control: no-store`. Logs are one JSON object per line with the correlation ID.

### Monitoring (Phase 5.5)

`GET /metrics` (Prometheus format; scrape job `smartcart`). Alert rules: `ops/prometheus/alerts.yml`; dashboard: `ops/grafana/smartcart-overview.json`; runbooks: `docs/runbooks/`.
