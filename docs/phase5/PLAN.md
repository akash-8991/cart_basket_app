# Phase 5 — Hardening

**Started:** 28 November 2026, on the project owner's go-ahead ("Continue with further phases").
**Output (plan §2):** prompt-injection evals, abuse/load/chaos/DR tests, SBOM, secret scanning, signed builds, runbooks.
**Exit gate:** audit v1.2 §22 P0 and P1 backlog closed. **Sign-off:** security.

## 1. Where Phase 4 stands

Phase 4 isn't closed. Its exit gate (one end-to-end slice per category, no payment, signed off by product and legal/policy) needs the real partner adapters (4.8), which need the device spike with team test accounts and the policy, terms and privacy reviews (R-01, R-02, R-05). None of that can be done in code. Everything else in Phase 4 is built and tested against SmartCart Test Store, and 4.7's live smoke run is waiting for the owner's key.

Phase 5 doesn't depend on partner apps, so it starts now, alongside the people-side work for 4.8.

## 2. The audit backlog (§22)

### P0 — before any external pilot

| # | Item | Status | Evidence |
|---|---|---|---|
| 1 | Backend-only Claude API key | ✅ code; CI scan in 5.2 | D-019, D-037; the key is read from the server environment only; A-04 repo and APK scan arrives with CI (5.2) |
| 2 | Password hashing, session rotation, recovery throttling | ✅ | D-018; `RegisterLoginTest`, `SessionsTokensTest`, `RecoveryTest` |
| 3 | Explicit automation consent; hard payment/OTP/CAPTCHA blocks | ✅ | D-027, D-028; `TaskRunnerTest`, `AutomationRuntimeDeviceTest` (every hazard scenario on five devices) |
| 4 | Provider allowlist and emergency stop | ✅ | Package + signing-certificate allowlist and emergency stop (4.1); `TaskRunnerTest`, device tests |
| 5 | Object-level authorization tests | ✅ | `SessionsTokensTest`, `TaskThreatsTest`, `Cr005Test`, `Cr007Test`, `DashboardFromHistoryTest` (A-15, A-17) |
| 6 | Data minimization; no raw screen upload by default | ✅ | A-10: `HistoryCaptureTest`, `DeviceHistoryRepositoryTest` (every request body inspected), `Cr007Test` |
| 7 | Signed short-lived handoff tokens | ✅ | D-032, D-033; `TaskThreatsTest` (A-08), `Cr006Test` |
| 8 | Prompt-injection and output-schema guardrails | ✅ | D-022, D-037; `GatewaySafetyTest`, `PromptInjectionSmokeTest`; live run pending the key |
| 9 | Centralized audit logging without secrets | ✅ | Append-only `audit_log` (trigger-protected); `LogRedactionTest`, `AdminApiTest` |
| 10 | Kill switch for each provider adapter | ✅ | D-021; `ProvidersTest`, `TaskRunnerTest` (kill switch before and during a task) |

### P1 — before public beta

| # | Item | Status | Slice / owner |
|---|---|---|---|
| 1 | External penetration test | Needs people | Security vendor, after 5.2–5.6 |
| 2 | Full account/device session management | ✅ | Sessions screen (S-SET), `SessionsTokensTest`: list, revoke one, revoke others, reuse detection |
| 3 | Data export/deletion workflow | ✅ 5.1 | **5.1**: deletion never reached Phase 4 stores (synced orders, tasks, quotes, handoff links); "delete my order history" reported success and deleted nothing; export left out chat and orders |
| 4 | Backup restore and disaster-recovery test | ✅ 5.4 | `RestoreDrillTest`, runbook |
| 5 | Complete comparison snapshot/auditability | ✅ 5.7 | Quotes, tasks, links and history in PostgreSQL; `DurabilityTest` (D-044) |
| 6 | Provider version compatibility and canary monitoring | Needs 4.8 | Adapters carry a version (CR-005); canaries need real adapters |
| 7 | SBOM, signing-key protection, supply-chain controls | ✅ 5.2 | CI, SBOMs, secret scan, signing from secrets |
| 8 | Cost quotas and Claude circuit breakers | ✅ 5.3 | Breaker, daily cap (D-040) |
| 9 | Accessibility/partner-policy review | Needs people | R-01, R-02 |
| 10 | Operational dashboards and alerting | ✅ 5.5 | 20 alert rules, dashboard, runbooks |

## 3. Slices (each one commit, pushed; ask before each)

| # | Slice | Contents | Done when |
|---|---|---|---|
| 5.1 | **Export and deletion cover everything** | Every store that holds a person's data registers an eraser and an exporter: chat, synced history, cart tasks, quotes, handoff links, suggestion feedback. "Delete order history" deletes it; deleting the account deletes all of it; the export includes it | Tests prove each store is emptied and exported |
| 5.2 | **CI and supply chain** | GitHub Actions: backend tests, app JVM tests and lint, contract checks; secret scan of the repository and of the built APK (A-04); SBOM for both builds; release signing only from CI secrets, never in the repository; dependency update config | Pipeline green on `main`; a planted fake key fails the scan |
| 5.3 | **Claude circuit breaker and spend cap** | After repeated model failures, stop calling for a cool-down (deterministic path answers); a global daily call cap; metrics for both | Chaos test: model down → breaker opens → recovers |
| 5.4 | **Backup, restore and DR** | Scripted `pg_dump`/restore; a test that restores into a fresh database and the app works on it; runbook with RPO/RTO | Restore test passes; runbook reviewed |
| 5.5 | **Dashboards, alerts, runbooks** | Alert rules and dashboards from the metrics the server exports (auth abuse, recovery, Claude errors and spend, automation failures, wrong-cart reports, deep-link failures, imports, latency); incident runbooks | Rules load in Prometheus' checker; each alert links a runbook |
| 5.6 | **Abuse, load and chaos tests** | Load test against the main paths with the audit's latency targets; abuse tests on rate limits; chaos: Redis down, database slow, model down | Targets met or gaps recorded |
| 5.7 | **Comparison and task auditability** | Quotes, task snapshots and handoff grants stored in PostgreSQL (migrations) instead of memory; a task always links to the snapshot it was approved on | Restart keeps them; audit query shows snapshot → approval → task |

## 4. Needs people

| What | Who | Blocks |
|---|---|---|
| Penetration test (P1 #1) | Security vendor | Phase 5 exit |
| Play AccessibilityService policy (R-01) and provider terms (R-02) (P1 #9) | Policy / legal | Phase 5 exit, release builds with the service |
| Live Claude smoke run (4.7) | Project owner with `ANTHROPIC_API_KEY` | 4.7 done |
| Device spike Q1–Q9, then adapters and canaries (P1 #6) | Owner / QA with test accounts | 4.8, Phase 4 exit |
| GitHub repository secrets for release signing (5.2) | Project owner | Signed release builds in CI |

## 5. Progress

| Slice | Status | Notes |
|---|---|---|
| 5.1 Export and deletion cover everything | ✅ 28 Nov 2026 | D-038. Erasers and exporters for chat, synced history, cart tasks, handoff links, quotes and suggestion feedback. Two bugs closed: "delete my order history" deleted nothing while saying it had, and account deletion left Phase 4 data behind. 3 new tests (history deletion leaves the account and other people's data; account deletion leaves nothing for someone who later takes the same user ID; the export holds chats, orders and tasks, never the password). Backend 197 tests |
| 5.2 CI and supply chain | ✅ 28 Nov 2026 | D-039. GitHub Actions: secret scan (self-test, repository, both APKs), wrapper checksums, contract checks, backend tests + SBOM, app tests + lint + debug and release builds + SBOM, and a signed-release job that runs once the signing secrets exist. Release signing from the environment only, tested locally with a throwaway key (deleted). Dependabot for Gradle, npm and actions |

### Notes from 5.2

- **Adding the signing secrets (project owner).** Create the upload key on your own machine, never in the repository:
  `keytool -genkeypair -keystore upload.jks -alias upload -keyalg RSA -keysize 3072 -validity 10000`.
  Then, in GitHub → Settings → Secrets and variables → Actions, add `SMARTCART_KEYSTORE_BASE64` (the output of `base64 -i upload.jks`), `SMARTCART_KEYSTORE_PASSWORD`, `SMARTCART_KEY_ALIAS` and `SMARTCART_KEY_PASSWORD`. Keep `upload.jks` and its passwords in a password manager; with Play App Signing, Google holds the app signing key and this one can be reset if lost.
- **What CI doesn't run:** the device matrix (emulators) and the backend-against-device journeys. They stay local steps before each slice is committed.
- **Secret scan scope:** known key formats (Anthropic, AWS, GitHub, Google, Slack, Stripe live, private keys) and long secrets assigned in code. GitHub's own secret scanning and push protection also apply to this public repository.
- **CI's first run found a real bug** (fixed): when the phone finished before its first progress report, the reporter sent the RUNNING bridge and then waited for a change that never came, so the server never got CART_READY. `DeviceReports.catchUp` now returns every report needed and they are sent together. Two test races also fixed (active task cleared just after cart-ready; progress observed on a zero-latency store).
| 5.3 Claude circuit breaker and spend cap | ✅ 29 Nov 2026 | D-040. Breaker (5 failures → 60 s open → one trial), daily cap across users, state gauge. 5 chaos tests: model down → breaker opens, the model isn't called, a failed trial reopens it, a good one closes it; bad answers don't count as outages; one trial at a time; the cap holds across users and resets daily, 0 stops all calls. Backend 202 tests |
| 5.4 Backup, restore and DR | ✅ 29 Nov 2026 | D-041; runbook `docs/runbooks/disaster-recovery.md`. Encrypted backup and checked restore scripts; deletion replay after a restore (from the old database's audit trail, through an audited operator endpoint). 3 drill tests, run in CI with the PostgreSQL tools required: a backup restores into a copy the app runs on (sign-in, data, append-only audit trail); a deletion made after the backup stays deleted, and a later re-registration of the same user ID survives a second replay; the scripts refuse a non-empty target, a wrong passphrase, a damaged file, a weak passphrase and passwords in URLs. Backend 205 tests |
| 5.5 Dashboards, alerts, runbooks | ✅ 29 Nov 2026 | D-042. Metrics for audited actions, audit write failures, cart-task outcomes, handoff redemptions, history batches and the data-request backlog; latency histograms. 18 alert rules, a 20-panel Grafana dashboard, ten runbooks (`docs/runbooks/README.md`). `MonitoringRulesTest` (2 tests) proves the rules and dashboard only name what exists — checked by breaking an action name on purpose — and CI runs `promtool check rules`. Found on the way: Gradle didn't rerun tests when files outside the backend changed (rules, runbooks, scripts); now declared as test inputs |
| 5.6 Abuse, load and failure tests | ✅ 29 Nov 2026 | D-043. `RateLimitMatrixTest` (9): each row of the audit's rate-limit table at its boundary. `ChaosTest` (3): Redis down, database unreachable, mail failing — each found a real problem, now fixed (every rate-limited request would have failed with Redis down; a database outage answered 401 and would have signed everyone out; a mail outage revealed which accounts exist and broke registration half-way). Two new alerts with runbook sections (Redis fallback, mail failing). `LoadTest` via `tools/load-test.sh`: all four p95 targets met on this machine. Backend 220 tests (+2 on demand: live Claude, load) |

### Notes from 5.6

- **Load figures are from a laptop** (8 CPUs, everything on one machine, deterministic chat model). They show the server's own share and that nothing breaks under load; rerun `tools/load-test.sh` on hardware like production's before the pilot, and add Claude's latency to chat.
- **Sign-in is the expensive path** by design (Argon2id, D-018): about 40 a second on this machine at p95 458 ms. At pilot scale that is far above need; at larger scale, add instances rather than weaken hashing.
- **The load test first ran without a connection pool** and every request soon failed with 503 as Postgres ran out of connections. Production always uses the pool; the overload answered 503 with a retry time rather than 500, as 5.6 intended.
- **Not covered here, and why:** the audit's §17.5 phone-side cases (app killed or device rebooted mid-task, network loss during automation, partner app not installed or on the wrong screen, duplicate approval taps) are covered by the runtime and device tests of 4.1–4.5 (`TaskRunnerTest`, `AutomationRuntimeDeviceTest`, the device journeys). Database failover is the managed database's; its client-side effect (connections drop, then 503s, then recovery) is what `ChaosTest` checks.
| 5.7 Comparison and task auditability | ✅ 29 Nov 2026 | D-044. Migration V8; quotes, cart tasks, handoff links, history imports and orders, and suggestion feedback in PostgreSQL, changed under row locks. `DurabilityTest` (4): a restart keeps everything (a link made before it still works, once); two instances racing give one approval and one redemption; one query shows snapshot → approval → outcome; 90-day retention. Found on the way: `jsonb` reordered keys, so a replayed task report wasn't byte-identical; state columns are `json`. Backend 224 tests |

## 6. Where Phase 5 stands

Every slice is done. The P0 list was already covered; of P1, items 2, 3, 4, 5, 7, 8 and 10 are closed by code and tests. What remains needs people:

- **P1 #1, external penetration test.** Brief: `docs/security/pentest-brief.md` (scope, prerequisites, priority areas mapped to the threat model, what's already tested, known limitations, rules of engagement). Before it can start: a staging environment, and a decision on mail (see below).
- **A mail-provider integration** (found while writing the brief): the server's only sender is the development outbox, and production refuses to start with it. Recovery, verification and export emails need a real provider; choosing one is the owner's call.
- **P1 #9, Play AccessibilityService policy and partner terms (R-01, R-02).**
- **P1 #6, provider version compatibility and canaries:** needs the real adapters (4.8), which need the device spike.
- **Owner actions:** the live Claude smoke run (`tools/ai-live-smoke.sh`), the release-signing secrets, confirming the proposed RPO/RTO and alert thresholds, and the privacy-notice wording on backups (R-05).
