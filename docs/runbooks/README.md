# Runbooks

Phase 5.5 (audit §15, §19.2, P1 #10). Every alert in `ops/prometheus/alerts.yml` links to one of these; the dashboard is `ops/grafana/smartcart-overview.json`.

| Runbook | For |
|---|---|
| [service-health.md](service-health.md) | Server down, server errors, slow responses |
| [account-takeover.md](account-takeover.md) | Failed sign-ins, lockouts, stolen tokens, recovery abuse, handoff-link abuse, rate-limiting spikes |
| [audit-trail-failure.md](audit-trail-failure.md) | Audit entries can't be written |
| [claude.md](claude.md) | Claude failing, cost spike, refused (unsafe) output |
| [provider-adapter-malfunction.md](provider-adapter-malfunction.md) | Cart tasks failing for a provider |
| [data-requests.md](data-requests.md) | Export or deletion requests waiting or failing |
| [credential-leak.md](credential-leak.md) | A server secret or key is exposed |
| [signing-key-compromise.md](signing-key-compromise.md) | The app's upload/signing key is exposed |
| [data-exposure.md](data-exposure.md) | Personal data may have reached someone it shouldn't |
| [disaster-recovery.md](disaster-recovery.md) | Database corruption or loss; backups and restores |

**Every incident:** open a ticket, note the time, name one person in charge, write down what you do as you do it, and finish with a short report (what happened, impact, what changed). Operator actions go through the admin API with your name (`X-Operator`) and a reason; they are audited.

**Common levers** (admin API, `PUT /admin/flags/{key}` with `{"enabled": …, "reason": "…"}`):

| Flag | Off means |
|---|---|
| `chat.ai.enabled` | No Claude calls; chat answers deterministically |
| `automation.global.enabled` | No cart task starts on any phone or server |
| `provider.<key>.kill` (on = killed) | That provider's automation stops at once, mid-task included |
| `history.import.enabled`, `history.upload.enabled` | No new imports; no orders uploaded |
| `comparison.enabled` | Comparisons stop; the app shows its manual path |

```bash
curl -sS -X PUT "$SMARTCART_URL/admin/flags/chat.ai.enabled" \
  -H "Authorization: Bearer $SMARTCART_ADMIN_TOKEN" -H "X-Operator: your.name" -H "Content-Type: application/json" \
  -d '{"enabled": false, "reason": "INC-123 Claude cost spike"}'
```
