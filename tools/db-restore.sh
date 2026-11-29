#!/usr/bin/env bash
# Phase 5.4: restores a backup made by tools/db-backup.sh into an EMPTY database.
#
#   PGPASSWORD=... SMARTCART_BACKUP_PASSPHRASE=... tools/db-restore.sh backup.dump.enc postgresql://user@host:5432/smartcart_restore
#
# Checks the checksum, decrypts, and restores in a single transaction (all or nothing). Refuses a database that
# already has tables, so it can't overwrite a live one by mistake. Then start the server against it with the same
# SMARTCART_SECRET_KEY and JWT keys as before (docs/runbooks/disaster-recovery.md).
set -euo pipefail
if [ $# -ne 2 ]; then echo "usage: $0 <backup.dump.enc> <postgresql://user@host:port/empty-db>" >&2; exit 2; fi
IN="$1"; URL="$2"
if [[ "$URL" =~ ^[a-z]+://[^/@:]+:[^/@]*@ ]]; then echo "Put the password in PGPASSWORD, not in the URL." >&2; exit 2; fi
: "${SMARTCART_BACKUP_PASSPHRASE:?set SMARTCART_BACKUP_PASSPHRASE (from the backup vault)}"
BIN="${SMARTCART_PG_BIN:+$SMARTCART_PG_BIN/}"

if [ -f "$IN.sha256" ]; then
  ( cd "$(dirname "$IN")" && shasum -a 256 -c "$(basename "$IN").sha256" >/dev/null ) || { echo "checksum mismatch: $IN is damaged or not the file that was backed up" >&2; exit 1; }
else
  echo "no $IN.sha256 next to the backup; can't check it" >&2; exit 1
fi
TABLES="$("${BIN}psql" --dbname="$URL" -Atc "select count(*) from information_schema.tables where table_schema = 'public'")"
# A newer pg_restore writes settings an older server rejects (e.g. transaction_timeout on 16): use the server's version.
SERVER_MAJOR="$(( $("${BIN}psql" --dbname="$URL" -Atc "show server_version_num") / 10000 ))"
CLIENT_MAJOR="$("${BIN}pg_restore" --version | grep -oE '[0-9]+' | head -1)"
[ "$CLIENT_MAJOR" -le "$SERVER_MAJOR" ] || { echo "refusing: pg_restore $CLIENT_MAJOR is newer than the server ($SERVER_MAJOR); use the $SERVER_MAJOR client tools (SMARTCART_PG_BIN)" >&2; exit 1; }
[ "$TABLES" = "0" ] || { echo "refusing: the target database already has $TABLES tables; restore into an empty database" >&2; exit 1; }

umask 077
TMP="$(mktemp)"; trap 'rm -f "$TMP"' EXIT
openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -pass env:SMARTCART_BACKUP_PASSPHRASE -in "$IN" -out "$TMP" || { echo "can't decrypt: wrong passphrase?" >&2; exit 1; }
"${BIN}pg_restore" --no-owner --no-privileges --exit-on-error --single-transaction --dbname="$URL" "$TMP"
echo "restored $IN into $(echo "$URL" | sed 's#.*/##')"
if [ -f "$IN.taken-at" ]; then
  echo "Next: replay the deletions completed since the backup was taken ($(cat "$IN.taken-at")):"
  echo "  tools/db-deletions-since.sh <old database URL> $(cat "$IN.taken-at") > deletions.json"
  echo "  then POST deletions.json (with your reason) to /admin/data/replay-deletions on the restored server"
fi
