# Runbook — database backup, restore and disaster recovery

**Owner:** on-call engineer, with the project owner for production. **Since:** Phase 5.4 (D-041).
**Covers:** audit v1.2 §19.2 and P1 #4 — encrypted backups, point-in-time recovery, separate backup credentials, a quarterly restore test, RPO/RTO, deletions not coming back after a restore, and the "database corruption" incident.

## 1. Targets (proposed; confirm before the pilot)

| | Target | How |
|---|---|---|
| **RPO** (data that may be lost) | ≤ 5 minutes | The managed PostgreSQL's continuous archiving and point-in-time recovery (PITR) |
| **RTO** (time to be serving again) | ≤ 4 hours | Restore to a new instance, point the server at it, replay deletions, verify |
| Backup retention | 30 days | Managed snapshots and PITR window; logical dumps kept as long |
| Restore drill | Every quarter, and after every schema-changing release | Section 5; automated in CI on every push (`RestoreDrillTest`) |

## 2. What is and isn't in a backup

| Data | Where it lives | Backed up? |
|---|---|---|
| Accounts, sessions, refresh-token hashes, consents and their history, activity, data requests, chat (redacted), flags, provider approvals, mail outbox, **audit trail** | PostgreSQL | Yes |
| Rate-limit counters, idempotency keys | Redis (D-017) | No: nothing durable is kept there. After a restore, limits start fresh and a client retry within the outage may be treated as new |
| Comparisons, cart tasks, handoff links, synced order history (development stubs) | Server memory | No: they go to PostgreSQL in slice 5.7, and are then covered |
| Delivery addresses, order history kept on the phone, tokens | The phone only (CR-004, D-035) | Not by the server, by design |
| `SMARTCART_SECRET_KEY`, JWT keys, admin token, `ANTHROPIC_API_KEY`, app signing key | The secret manager | **Separately**, never with the database backups |

The restored database must run with the **same** `SMARTCART_SECRET_KEY` and JWT keys. Refresh tokens are stored as plain SHA-256 and survive either way; with different JWT keys every access token is rejected and apps refresh (if the refresh token is still valid) or sign in again.

## 3. Production setup

- Use the managed PostgreSQL's encrypted storage, automated snapshots and PITR (30 days), copied to a second region.
- Backups are readable only by a **separate backup role** that the application doesn't have; the application's credentials can't delete or read backups.
- Logical dumps for drills and for moving providers: `tools/db-backup.sh` (pg_dump custom format, AES-256 with a PBKDF2-derived key; the passphrase lives in the backup vault, never next to the dumps). Each dump has a `.sha256` checksum and a `.taken-at` time.
- Passwords are passed in `PGPASSWORD`, never in URLs or on the command line (the scripts refuse URLs with passwords).

## 4. Restore (database corruption, lost instance, bad migration)

1. **Declare an incident** and stop writes: scale the server to zero, or turn on maintenance at the load balancer. Note the time.
2. **Choose the restore point.** With PITR: just before the damage (from logs and the audit trail). Without PITR: the newest good logical dump.
3. **Restore into a new, empty database** — never over the damaged one, which may still be needed (step 5).
   - PITR: the provider's console or CLI, to a new instance.
   - Logical dump: `PGPASSWORD=… SMARTCART_BACKUP_PASSPHRASE=… tools/db-restore.sh backup.dump.enc postgresql://admin@new-host:5432/smartcart`. It checks the checksum, refuses a database that has tables, and restores in one transaction.
4. **Start one server** against the new database with the same secrets (section 2). Flyway validates the schema history at start-up; it applies nothing to a restored database of the same release.
5. **Replay deletions made after the restore point**, so no deleted account or history comes back. With a logical dump (or a PITR point well before the failure):
   - `PGPASSWORD=… tools/db-deletions-since.sh postgresql://reader@old-host:5432/smartcart "$(cat backup.dump.enc.taken-at)" > deletions.json` reads the old database's audit trail, read-only.
   - Add the incident ticket to `reason` in `deletions.json`, then `POST /admin/data/replay-deletions` with it (admin token, `X-Operator`). The answer says how many were carried out; the call itself is audited.
   - An account is erased only if it was created before its deletion, so someone who has since registered the same user ID keeps their account. Replaying twice is harmless.
   - If the old database can't be read at all, use its PITR copy as the source, or the deletion entries in the shipped server logs.
6. **Verify** (section 5's checks), then scale back up and end maintenance.
7. **Afterwards:** write the incident report, including the actual RPO and RTO, and tell affected people if any of their data was lost.

## 5. Quarterly drill

Run the steps above against a copy of production in a separate project, and record:

- the backup's time and size, and the restore's start and end times (RTO);
- a known account signs in and sees its consents, activity and chat;
- `select count(*) from audit_log` matches, and `update audit_log …` is refused (the trail is still append-only);
- a test account deleted after the backup stays deleted after the replay;
- what went wrong or was slow, and the fix.

`RestoreDrillTest` runs the same drill on every CI run against throwaway databases: back up, restore, start the app, sign in, find the data, check the audit trail, refuse a non-empty target, a wrong passphrase, a damaged file, a short passphrase and a password in the URL, and replay a deletion made after the backup.

## 6. Deletion and backups

Deleted data stays in encrypted backups until they expire (30 days), and is never brought back into service: every restore replays the deletions made since (step 5). The privacy notice should say so; that wording is for the privacy review (R-05) to approve.
