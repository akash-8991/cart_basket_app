# Claude

The server alone calls Claude, with the key from its environment (D-019, D-037). Every answer is checked; when the model fails or is refused, chat answers deterministically (`degraded: true`), so these alerts are about cost and quality, not outages for the person.

## Circuit open

**Alert:** `SmartCartClaudeCircuitOpen` (warn). 5 calls failed in a row; the gateway stops calling for 60 s at a time (D-040).

1. Dashboard: "Claude calls by outcome": `model_unavailable` before the breaker opened. Check the Anthropic status page and the logs (`intent model unavailable: <exception type>`).
2. Timeouts: the call gives up after 20 s per try. A 401 or 403 means the key was revoked or rotated: see [credential-leak.md](credential-leak.md).
3. Nothing to do for users. If it lasts, turn `chat.ai.enabled` off so the breaker stops probing, and on again when it's fixed.

## Cost spike

**Alerts:** `SmartCartClaudeCallVolumeHigh`, `SmartCartClaudeSpendCapReached` (warn).

1. Dashboard: calls by outcome over 24 hours. Compare with active users: one account at its 200-a-day budget many times over (`budget` outcomes) is a script; many accounts suggests real growth or an app bug sending messages twice.
2. The cap (`SMARTCART_AI_DAILY_CAP`, default 20,000 a day) already stops spending; chat keeps working without the model. Raise the cap only knowingly; lower it, or turn `chat.ai.enabled` off, to stop spending at once.
3. Check the Anthropic console's usage for the same period; the counts should match. If they don't, the key is being used elsewhere: [credential-leak.md](credential-leak.md).

## Refused output

**Alert:** `SmartCartClaudeOutputRefused` (warn). The gateway refused more than 10 answers in an hour for unsafe claims, links, sensitive data or quoting its instructions (D-022, D-037).

1. These answers were never shown. Many at once usually means people are trying prompt injection; the outcome counts by reason show which kind.
2. Check that the refused answers didn't reach chat history: stored turns are the deterministic replies (`degraded: true`).
3. Add the new attack to the smoke set (`backend/src/test/resources/ai/prompt-injection-smoke.json`) and run `tools/ai-live-smoke.sh`. If a pattern gets through the checks, turn `chat.ai.enabled` off until the gateway is fixed.
