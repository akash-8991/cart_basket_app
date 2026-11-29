# Audit trail failing

**Alert:** `SmartCartAuditTrailFailing` (page). Audit entries couldn't be written in the last 5 minutes.

The audit trail (table `audit_log`, append-only by trigger) records sign-ins, consent changes, approvals, data requests and every operator action. Requests still succeed when a write fails, so failures are only visible here and in the logs (`audit write failed for action=…`).

1. Logs: the exception says why — the database is down or full, the connection pool is exhausted, or the table's trigger rejected an update (something tried to change history: treat that as a security incident).
2. Database full or failing: [service-health.md](service-health.md), [disaster-recovery.md](disaster-recovery.md).
3. While entries are being lost, stop operator changes (flags, approvals, deletion replays) until it's fixed, and record in the incident report which period has gaps.
