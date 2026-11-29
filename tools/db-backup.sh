#!/usr/bin/env bash
# Phase 5.4: an encrypted logical backup of the SmartCart database.
#
#   PGPASSWORD=... SMARTCART_BACKUP_PASSPHRASE=... tools/db-backup.sh postgresql://user@host:5432/smartcart backup.dump.enc
#
# Writes backup.dump.enc (pg_dump custom format, AES-256-CBC with a PBKDF2-derived key) and backup.dump.enc.sha256.
# The database password comes only from PGPASSWORD and the passphrase only from SMARTCART_BACKUP_PASSPHRASE, so
# neither shows in the process list. Keep the passphrase in the backup vault, apart from the backups themselves.
# Production also keeps the managed database's own encrypted snapshots and point-in-time recovery
# (docs/runbooks/disaster-recovery.md); this logical dump is for restore drills and moving between providers.
set -euo pipefail
if [ $# -ne 2 ]; then echo "usage: $0 <postgresql://user@host:port/db> <out-file.dump.enc>" >&2; exit 2; fi
URL="$1"; OUT="$2"
if [[ "$URL" =~ ^[a-z]+://[^/@:]+:[^/@]*@ ]]; then echo "Put the password in PGPASSWORD, not in the URL." >&2; exit 2; fi
: "${SMARTCART_BACKUP_PASSPHRASE:?set SMARTCART_BACKUP_PASSPHRASE (from the backup vault)}"
[ ${#SMARTCART_BACKUP_PASSPHRASE} -ge 20 ] || { echo "SMARTCART_BACKUP_PASSPHRASE must be at least 20 characters" >&2; exit 2; }
PG_DUMP="${SMARTCART_PG_BIN:+$SMARTCART_PG_BIN/}pg_dump"

umask 077
TMP="$(mktemp)"; trap 'rm -f "$TMP"' EXIT
# The time the dump starts: after a restore, deletions completed since then are replayed (runbook, step 5).
TAKEN_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
"$PG_DUMP" --format=custom --no-owner --no-privileges --dbname="$URL" --file="$TMP"
openssl enc -aes-256-cbc -pbkdf2 -iter 600000 -salt -pass env:SMARTCART_BACKUP_PASSPHRASE -in "$TMP" -out "$OUT"
( cd "$(dirname "$OUT")" && shasum -a 256 "$(basename "$OUT")" > "$(basename "$OUT").sha256" )
echo "$TAKEN_AT" > "$OUT.taken-at"
echo "backup written: $OUT ($(wc -c < "$OUT" | tr -d ' ') bytes), taken at $TAKEN_AT; checksum in $OUT.sha256"
