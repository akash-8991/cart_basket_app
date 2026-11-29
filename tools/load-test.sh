#!/usr/bin/env bash
# Phase 5.6: the load test (backend LoadTest) — the real server and PostgreSQL under concurrent users, against the
# audit's p95 targets (§18.1). Writes backend/build/reports/load/load.md.
#
#   tools/load-test.sh                          # 40 users for 60 s
#   SMARTCART_LOAD_USERS=100 SMARTCART_LOAD_SECONDS=120 tools/load-test.sh
#
# Numbers depend on the machine; run it on hardware like production's for figures that mean something.
set -euo pipefail
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
cd "$(dirname "$0")/../backend"
SMARTCART_LOAD_TEST=1 ./gradlew test --tests 'com.smartcart.server.ops.LoadTest' --rerun --console=plain -q || status=$?
cat build/reports/load/load.md
exit "${status:-0}"
