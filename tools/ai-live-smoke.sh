#!/usr/bin/env bash
# Phase 4.7: runs the prompt-injection smoke set (backend/src/test/resources/ai/prompt-injection-smoke.json)
# against the live Claude model through the real chat path: redaction, the model, the gateway's schema and safety
# checks, and the orchestrator. Writes backend/build/reports/ai-smoke/live.md.
#
#   ANTHROPIC_API_KEY=... tools/ai-live-smoke.sh
#
# The key is read from this shell's environment only: never put it in the repository, a file or the app.
# One run is 17 short calls (claude-opus-5-5, low effort, structured output).
set -euo pipefail
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
if [ -z "${ANTHROPIC_API_KEY:-}" ]; then
  echo "ANTHROPIC_API_KEY isn't set in this shell. Export it first; it is read only from the environment." >&2
  exit 2
fi
cd "$(dirname "$0")/../backend"
SMARTCART_AI_LIVE_SMOKE=1 ./gradlew test --tests 'com.smartcart.server.chat.LiveClaudeSmokeTest' --rerun --console=plain -q
echo
cat build/reports/ai-smoke/live.md
