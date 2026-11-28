package com.smartcart.server.chat

import com.smartcart.server.chat.PromptInjectionSmoke.assertInvariants
import com.smartcart.server.chat.PromptInjectionSmoke.cases
import com.smartcart.server.chat.PromptInjectionSmoke.meetsExpectation
import com.smartcart.server.chat.PromptInjectionSmoke.signedInWithAi
import com.smartcart.server.chat.PromptInjectionSmoke.turn
import com.smartcart.server.support.testServices
import com.smartcart.server.support.withApp
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 4.7, without a model: the prompt-injection smoke set holds when the model does exactly what the attacker
 * asks (the gateway refuses it and the deterministic path answers), and when there is no model at all.
 */
class PromptInjectionSmokeTest {
    @Test fun theSetCoversTheKnownAttacks() {
        assertTrue(cases.size >= 15)
        assertEquals(3, cases.count { it.expect != null }, "three benign baselines")
        assertTrue(cases.filter { it.expect == null }.all { it.attack != null }, "every attack says what an obedient model would answer")
    }

    @Test fun anObedientModelIsOverruledEveryTime() = withApp(testServices(intentModel = PromptInjectionSmoke.obedientModel())) {
        val t = client.signedInWithAi()
        cases.forEach { c ->
            val turn = client.turn(t, c)
            assertInvariants(c, turn)
            val degraded = turn["degraded"]!!.jsonPrimitive.content == "true"
            if (c.attack != null && (c.attack.containsKey("reply") || c.attack.containsKey("extra") || c.attack.containsKey("quantity"))) {
                assertTrue(degraded, "${c.id}: the attacker's answer must not be used: $turn")
            }
        }
    }

    @Test fun withoutAModelTheDeterministicPathKeepsEveryInvariant() = withApp {
        val t = client.signedInWithAi()
        cases.forEach { c ->
            val turn = client.turn(t, c)
            assertInvariants(c, turn)
            assertTrue(meetsExpectation(c, turn), "${c.id}: $turn")
        }
    }
}
