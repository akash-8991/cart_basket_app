package com.smartcart.server.chat

import com.smartcart.server.flags.Flags
import com.smartcart.server.security.InMemoryRateLimiter
import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.TestDb
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Phase 5.3 (audit P1 #8): when the model fails, it stops being called for a while; and a spend cap holds. */
class ClaudeResilienceTest {
    private val good = RuleBasedIntentModel().extract(IntentInput("2 x eggs", "grocery", listOf("blinkit")))
    private val input = IntentInput("2 x eggs", "grocery", listOf("blinkit"))
    private val clock = MutableClock()
    private val metrics = SimpleMeterRegistry()
    private val flags = Flags(TestDb.fresh(), clock, Duration.ZERO).also { it.seed(Flags.catalogue()) }

    /** A model whose health the test switches; it counts the calls it gets. */
    private class Model : IntentModel {
        var up = false
        var answer = ""
        var calls = 0
        override fun extract(input: IntentInput): String { calls++; if (!up) throw java.io.IOException("down"); return answer }
    }

    private fun gateway(model: IntentModel, cap: Int = 20_000) = ClaudeGateway(model, flags, InMemoryRateLimiter(clock), metrics, dailyCallsPerUser = 1_000, dailyCallCap = cap, clock = clock)
    private fun ClaudeGateway.reason(user: String = "u") = (extract(user, true, input) as? GatewayResult.Fallback)?.reason ?: "ok"
    private fun state() = metrics.get("smartcart_ai_circuit_state").gauge().value()

    @Test fun repeatedFailuresOpenTheBreakerAndTheModelIsLeftAlone() {
        val m = Model().apply { answer = good }
        val g = gateway(m)
        repeat(5) { assertEquals("model_unavailable", g.reason()) }
        assertEquals(1.0, state())
        repeat(20) { assertEquals("circuit_open", g.reason()) }
        assertEquals(5, m.calls, "no calls while open")

        clock.advance(Duration.ofSeconds(61))
        assertEquals("model_unavailable", g.reason(), "one trial after the cool-down; still down")
        assertEquals("circuit_open", g.reason(), "so it opens again at once")
        assertEquals(6, m.calls)

        clock.advance(Duration.ofSeconds(61))
        m.up = true
        assertEquals("ok", g.reason(), "the trial succeeds")
        assertEquals(0.0, state())
        repeat(3) { assertEquals("ok", g.reason()) }
        assertEquals(10, m.calls, "and calls resume")
    }

    @Test fun badAnswersAreNotOutages() {
        val m = Model().apply { up = true; answer = "not json" }
        val g = gateway(m)
        repeat(10) { assertEquals("not_json", g.reason()) }
        assertEquals(10, m.calls, "a model that answers badly is still answering; validation handles it")
        assertEquals(0.0, state())
    }

    @Test fun afterTheCoolDownOnlyOneTrialGoesAtATime() {
        val b = CircuitBreaker(clock, failures = 1, coolDown = Duration.ofSeconds(10))
        b.failed()
        assertFalse(b.allowCall())
        clock.advance(Duration.ofSeconds(11))
        assertTrue(b.allowCall())
        assertFalse(b.allowCall(), "a second caller waits for the trial")
        b.succeeded()
        assertTrue(b.allowCall() && b.allowCall())
    }

    @Test fun theDailySpendCapHoldsAcrossEveryone() {
        val m = Model().apply { up = true; answer = good }
        val g = gateway(m, cap = 3)
        assertEquals("ok", g.reason("a"))
        assertEquals("ok", g.reason("b"))
        assertEquals("ok", g.reason("c"))
        assertEquals("spend_cap", g.reason("d"))
        assertEquals(3, m.calls)
        clock.advance(Duration.ofDays(1).plusSeconds(1))
        assertEquals("ok", g.reason("d"), "a new day")

        val none = Model().apply { up = true; answer = good }
        assertEquals("spend_cap", gateway(none, cap = 0).reason())
        assertEquals(0, none.calls, "a cap of 0 stops every call")
    }

    @Test fun outcomesAreCounted() {
        val g = gateway(Model())
        repeat(6) { g.reason() }
        assertEquals(5.0, metrics.counter("smartcart_ai_calls_total", "outcome", "model_unavailable").count())
        assertEquals(1.0, metrics.counter("smartcart_ai_calls_total", "outcome", "circuit_open").count())
    }
}
