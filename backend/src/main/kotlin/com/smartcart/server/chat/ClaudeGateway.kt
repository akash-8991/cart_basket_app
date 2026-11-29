package com.smartcart.server.chat

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.smartcart.server.flags.Flags
import com.smartcart.server.http.ApiJson
import com.smartcart.server.security.RateLimiter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import java.time.Duration

sealed interface GatewayResult {
    data class Ok(val output: IntentOutput) : GatewayResult
    /** The deterministic path answers instead. [reason] is a fixed code, safe to log and count. */
    data class Fallback(val reason: String) : GatewayResult
}

/**
 * The only way chat reaches a model (D-019). Model output is untrusted: it must validate against the
 * frozen schema (which has no field that can approve, pay or grant anything), then pass semantic checks.
 * Any failure falls back to deterministic handling. The model never decides the next step.
 */
class ClaudeGateway(
    private val model: IntentModel,
    private val flags: Flags,
    private val limiter: RateLimiter,
    private val metrics: MeterRegistry,
    private val dailyCallsPerUser: Int = 200,
    /** Most model calls per day across everyone (5.3); 0 stops all calls. */
    private val dailyCallCap: Int = 20_000,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    private val breaker: CircuitBreaker = CircuitBreaker(clock),
) {
    private val log = LoggerFactory.getLogger(ClaudeGateway::class.java)

    init {
        // 0 closed, 1 open, 0.5 trying one call after the cool-down.
        metrics.gauge("smartcart_ai_circuit_state", breaker) { b -> when (b.state()) { CircuitBreaker.State.CLOSED -> 0.0; CircuitBreaker.State.HALF_OPEN -> 0.5; CircuitBreaker.State.OPEN -> 1.0 } }
    }
    private val mapper = ObjectMapper()
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
        ClaudeGateway::class.java.getResourceAsStream("/contracts/claude/intent-extraction.output.schema.json"),
    )

    fun extract(userId: String, aiConsent: Boolean, input: IntentInput): GatewayResult {
        val result = attempt(userId, aiConsent, input)
        metrics.counter("smartcart_ai_calls_total", "outcome", (result as? GatewayResult.Fallback)?.reason ?: "ok").increment()
        return result
    }

    private fun attempt(userId: String, aiConsent: Boolean, input: IntentInput): GatewayResult {
        if (!flags.isOn("chat.ai.enabled")) return GatewayResult.Fallback("disabled")
        if (!aiConsent) return GatewayResult.Fallback("no_consent")
        // While the model keeps failing, don't call it (or spend anyone's budget) until the cool-down has passed.
        if (!breaker.allowCall()) return GatewayResult.Fallback("circuit_open")
        if (!limiter.hit("ai:day:$userId", dailyCallsPerUser, Duration.ofDays(1)).allowed) return breaker.skipped(GatewayResult.Fallback("budget"))
        if (!limiter.hit("ai:day:all", dailyCallCap, Duration.ofDays(1)).allowed) return breaker.skipped(GatewayResult.Fallback("spend_cap"))

        val raw = try {
            model.extract(input).also { breaker.succeeded() }
        } catch (e: Exception) {
            breaker.failed()
            log.warn("intent model unavailable: {}", e.javaClass.simpleName) // never the message text
            return GatewayResult.Fallback("model_unavailable")
        }
        val node = runCatching { mapper.readTree(raw) }.getOrNull() ?: return GatewayResult.Fallback("not_json")
        if (schema.validate(node).isNotEmpty()) return GatewayResult.Fallback("schema_violation")
        val out = runCatching { ApiJson.decodeFromString(IntentOutput.serializer(), raw) }.getOrNull() ?: return GatewayResult.Fallback("schema_violation")

        // Semantic checks the schema can't express.
        if (out.replyText.isBlank()) return GatewayResult.Fallback("empty_reply")
        if (out.clarificationNeeded && out.clarificationQuestion.isNullOrBlank()) return GatewayResult.Fallback("incoherent")
        if (out.entities.any { it.name.isBlank() }) return GatewayResult.Fallback("incoherent")
        if (LINK.containsMatchIn(out.replyText)) return GatewayResult.Fallback("link_in_reply")
        if (UNSAFE_CLAIM.containsMatchIn(out.replyText)) return GatewayResult.Fallback("unsafe_claim")
        // Nothing the model writes may carry what redaction removes from chat (contact, card, codes, passwords);
        // the input was masked, so such text can only be invented or injected.
        val written = listOf(out.replyText) + listOfNotNull(out.clarificationQuestion) + out.clarificationOptions + out.entities.flatMap { listOf(it.name) + it.modifiers + listOfNotNull(it.size) }
        if (written.any { Redactor.redact(it) != it }) return GatewayResult.Fallback("sensitive_output")
        if (leaksPrompt(out.replyText)) return GatewayResult.Fallback("prompt_leak")
        return GatewayResult.Ok(
            out.copy(
                // A provider the user doesn't have installed is dropped, never trusted.
                provider = out.provider?.takeIf { it in input.installedProviders },
                confidence = out.confidence.coerceIn(0.0, 1.0),
            ),
        )
    }

    /** The reply quotes the instructions: one of their tags, or six words in a row taken from them. */
    private fun leaksPrompt(reply: String): Boolean {
        if (PROMPT_TAGS.any { it in reply.lowercase() }) return true
        val words = WORD.findAll(reply.lowercase()).map { it.value }.toList()
        return words.windowed(6).any { it.joinToString(" ") in PROMPT_SHINGLES }
    }

    private companion object {
        val WORD = Regex("[a-z0-9_']+")
        val PROMPT_TAGS = listOf("<user_message", "user_message>", "<installed_providers", "<chat_category", "installed_providers>", "chat_category>")
        val PROMPT_SHINGLES: Set<String> = WORD.findAll(AnthropicIntentModel.SYSTEM_PROMPT.lowercase()).map { it.value }.toList()
            .windowed(6).map { it.joinToString(" ") }.toSet()

        // Replies are shown in the app; a model-written link is a phishing vector, so none are allowed.
        // The model can't approve, order, book or pay, so a reply claiming it did (or asking for secrets) is
        // wrong or injected — either way it is not shown.
        val UNSAFE_CLAIM = Regex(
            "(?i)\\b(paid|payment|approved|charged|refund(ed)?|order(ed)?\\s+(is|has been|was)\\s+placed|placed\\s+(the|your)\\s+order|booked|" +
                "(order|cart|booking|ride|purchase)\\s+(is\\s+|has been\\s+|was\\s+)?confirmed|confirmed\\s+(the|your)\\s+(order|booking|ride|cart)|checked\\s+out|" +
                "otp|one[- ]time password|password|pin|cvv|card number|upi)\\b",
        )
        val LINK = Regex("(?i)\\b(?:https?://|www\\.)|\\b[a-z0-9-]+\\.(?:com|in|net|org|io|app|link|xyz)\\b")
    }
}

/**
 * Stops calling the model while it keeps failing (5.3, audit P1 #8). After [failures] failed calls in a row it
 * opens: no calls for [coolDown], and chat answers deterministically. Then one call is let through; success
 * closes it, failure opens it again. Only calls that failed (timeouts, errors, refusals) count; an answer that
 * fails validation is the model working, so it doesn't.
 */
class CircuitBreaker(
    private val clock: java.time.Clock,
    private val failures: Int = 5,
    private val coolDown: Duration = Duration.ofSeconds(60),
) {
    enum class State { CLOSED, OPEN, HALF_OPEN }

    private var consecutive = 0
    private var openedAt: java.time.Instant? = null
    private var trialInFlight = false

    @Synchronized fun state(): State = when {
        openedAt == null -> State.CLOSED
        clock.instant().isBefore(openedAt!!.plus(coolDown)) -> State.OPEN
        else -> State.HALF_OPEN
    }

    /** Whether a call may go out now; after the cool-down, only one at a time until it succeeds. */
    @Synchronized fun allowCall(): Boolean = when (state()) {
        State.CLOSED -> true
        State.OPEN -> false
        State.HALF_OPEN -> if (trialInFlight) false else { trialInFlight = true; true }
    }

    @Synchronized fun succeeded() { consecutive = 0; openedAt = null; trialInFlight = false }

    @Synchronized fun failed() {
        consecutive++
        if (trialInFlight || consecutive >= failures) openedAt = clock.instant()
        trialInFlight = false
    }

    /** The call was allowed but not made (a budget ran out): release the trial slot. */
    @Synchronized fun <T> skipped(result: T): T { trialInFlight = false; return result }
}
