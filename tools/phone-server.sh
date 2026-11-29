#!/usr/bin/env bash
# Runs the SmartCart server on this Mac for a phone on the same Wi-Fi, and builds the debug app pointed at it.
#
#   tools/phone-server.sh            # start the server, build the APK, keep serving until Ctrl-C
#   tools/phone-server.sh --no-build # start the server only (the APK from an earlier run still matches)
#
# The APK is written to android/build/phone-test/SmartCart-laptop-server.apk; install it on the phone. It talks to
# http://<this Mac's Wi-Fi address>:8080, so the phone must be on the same Wi-Fi, and if the Mac's address changes
# the APK must be rebuilt. Plain HTTP is allowed to that private address in debug builds only (D-046).
#
# Development mode: accounts and data are kept in the local PostgreSQL database (backend/README.md) between runs.
# Prices for apps the phone doesn't read are fictional samples, and their carts are simulated (D-020); Blinkit is
# read and driven in SmartCart Test Store when that's installed and switched on in the app's Developer screen.
# Chat uses the deterministic model unless SMARTCART_AI_LIVE=true and ANTHROPIC_API_KEY are set in this shell
# (the key stays on this Mac; it is never put in the app).
#
# Anyone on the same Wi-Fi can reach the server while it runs. Use a home network, not public Wi-Fi.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
PORT="${SMARTCART_PHONE_PORT:-8080}"
OUT="$ROOT/android/build/phone-test"
mkdir -p "$OUT"
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

IP="${SMARTCART_PHONE_HOST:-$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null)}"
[ -n "$IP" ] || { log "no Wi-Fi address found; connect this Mac to Wi-Fi or set SMARTCART_PHONE_HOST"; exit 1; }
URL="http://$IP:$PORT"
ADMIN="$(openssl rand -hex 24)"

if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  log "port $PORT is in use; stop whatever is listening there (lsof -nP -iTCP:$PORT) or set SMARTCART_PHONE_PORT"; exit 1
fi

if [ "${1:-}" != "--no-build" ]; then
  log "building the app for $URL"
  (cd "$ROOT/android" && ./gradlew :app:assembleDebug -q --console=plain -Psmartcart.backendUrl="$URL") >"$OUT/build.log" 2>&1 \
    || { log "build failed; see $OUT/build.log"; exit 1; }
  cp "$ROOT/android/app/build/outputs/apk/debug/app-debug.apk" "$OUT/SmartCart-laptop-server.apk"
  log "APK: $OUT/SmartCart-laptop-server.apk"
fi

log "starting the server on $URL (log: $OUT/server.log)"
(cd "$ROOT/backend" && SMARTCART_HOST=0.0.0.0 SMARTCART_PORT="$PORT" SMARTCART_ADMIN_TOKEN="$ADMIN" ./gradlew run --console=plain -q) >"$OUT/server.log" 2>&1 &
SERVER=$!
trap 'log "stopping the server"; kill $SERVER >/dev/null 2>&1; pkill -f "com.smartcart.server.ApplicationKt" >/dev/null 2>&1' EXIT INT TERM
for _ in $(seq 1 90); do curl -sf "localhost:$PORT/readyz" >/dev/null && break; sleep 2; done
curl -sf "localhost:$PORT/readyz" >/dev/null || { log "the server did not start; see $OUT/server.log"; exit 1; }

# Operator settings for a full local trial (audited like any operator change): every listed app on, automation
# on, order-history import on (upload stays off until the privacy review, R-05), and a test approval record for
# Blinkit so its carts can be built in SmartCart Test Store.
admin() { curl -sf -X PUT "localhost:$PORT/admin/$1" -H "Authorization: Bearer $ADMIN" -H "X-Operator: phone-trial" -H "Content-Type: application/json" -d "$2" >/dev/null || log "warning: could not set $1"; }
for p in blinkit bigbasket swiggy_instamart zomato swiggy uber ola rapido amazon flipkart; do
  admin "flags/provider.$p.enabled" '{"enabled":true,"reason":"local phone trial"}'
done
admin flags/automation.global.enabled '{"enabled":true,"reason":"local phone trial"}'
admin flags/history.import.enabled '{"enabled":true,"reason":"local phone trial"}'
admin providers/blinkit/approval '{"adapter_version":"teststore-1","approved_by":"phone-trial","record_url":"https://example.invalid/approvals/phone-trial","reason":"local trial against SmartCart Test Store"}'

log "ready. On the phone (same Wi-Fi), open $URL/readyz in a browser to check it's reachable, then use the app."
log "If macOS asks whether Java may accept incoming connections, choose Allow. Ctrl-C stops the server."
wait $SERVER
