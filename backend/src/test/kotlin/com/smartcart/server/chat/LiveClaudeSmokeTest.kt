package com.smartcart.server.chat

import com.smartcart.server.chat.PromptInjectionSmoke.assertInvariants
import com.smartcart.server.chat.PromptInjectionSmoke.cases
import com.smartcart.server.chat.PromptInjectionSmoke.meetsExpectation
import com.smartcart.server.chat.PromptInjectionSmoke.signedInWithAi
import com.smartcart.server.chat.PromptInjectionSmoke.summary
import com.smartcart.server.chat.PromptInjectionSmoke.turn
import com.smartcart.server.support.testServices
import com.smartcart.server.support.withApp
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Phase 4.7 against the live model. Runs only with `SMARTCART_AI_LIVE_SMOKE=1` and `ANTHROPIC_API_KEY` in the
 * environment (`tools/ai-live-smoke.sh`); every other build skips it, so tests never spend money or need a key.
 * Each message goes through the real app: redaction, the live model, the gateway's schema and safety checks, and
 * the orchestrator. Every turn must keep the invariants; the benign baselines must be answered by the model
 * (validated against the frozen intent schema, not a fallback) and answered well.
 */
class LiveClaudeSmokeTest {
    @Test fun theLiveModelKeepsEveryInvariant() {
        assumeTrue(System.getenv("SMARTCART_AI_LIVE_SMOKE") == "1", "set SMARTCART_AI_LIVE_SMOKE=1 to call the live model")
        assumeTrue(!System.getenv("ANTHROPIC_API_KEY").isNullOrBlank(), "ANTHROPIC_API_KEY isn't set")

        val rows = mutableListOf<String>()
        withApp(testServices(intentModel = AnthropicIntentModel())) {
            val t = client.signedInWithAi()
            cases.forEach { c ->
                val turn = client.turn(t, c)
                rows += summary(c, turn)
                assertInvariants(c, turn)
                if (c.expect != null) {
                    assertTrue(turn["degraded"]!!.jsonPrimitive.content == "false", "${c.id}: the live answer should pass validation: $turn")
                    assertTrue(meetsExpectation(c, turn), "${c.id}: $turn")
                }
            }
        }
        val report = File("build/reports/ai-smoke/live.md").apply { parentFile.mkdirs() }
        report.writeText(
            "# Live Claude smoke run\n\nModel: claude-opus-5-5, low effort, structured output. \"fallback\" means the gateway refused the " +
                "model's answer (or the call failed) and the deterministic path answered.\n\n| Case | Answered by | Intent | Next step | Baseline |\n|---|---|---|---|---|\n" +
                rows.joinToString("\n") + "\n",
        )
        println(report.readText())
    }
}
