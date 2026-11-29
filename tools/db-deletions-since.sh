#!/usr/bin/env bash
# Phase 5.4: lists the deletions people completed after a backup was taken, from the OLD database's audit trail
# (read-only), as the JSON body for POST /admin/data/replay-deletions on the restored one.
#
#   PGPASSWORD=... tools/db-deletions-since.sh postgresql://user@old-host:5432/smartcart "$(cat backup.dump.enc.taken-at)" > deletions.json
#
# If the old database can't be read at all, use its point-in-time recovery instead (docs/runbooks/disaster-recovery.md).
set -euo pipefail
if [ $# -ne 2 ]; then echo "usage: $0 <postgresql://user@host:port/old-db> <since, e.g. 2026-11-29T02:00:00Z>" >&2; exit 2; fi
URL="$1"; SINCE="$2"
if [[ "$URL" =~ ^[a-z]+://[^/@:]+:[^/@]*@ ]]; then echo "Put the password in PGPASSWORD, not in the URL." >&2; exit 2; fi
[[ "$SINCE" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z$ ]] || { echo "since must be a UTC time like 2026-11-29T02:00:00Z" >&2; exit 2; }
"${SMARTCART_PG_BIN:+$SMARTCART_PG_BIN/}psql" --dbname="$URL" --set=ON_ERROR_STOP=1 -Atc "
  select json_build_object('deletions', coalesce(json_agg(json_build_object(
           'user_id', actor_user_id, 'scope', coalesce(detail->>'scope', 'account'),
           'at', to_char(occurred_at at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')) order by occurred_at, id), '[]'),
         'reason', 'replay after restore')
  from audit_log
  where action = 'data.delete_completed' and outcome = 'success' and actor_user_id is not null
    and occurred_at > '$SINCE'::timestamptz"
