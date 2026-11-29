package com.smartcart.server.security

import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Keeps rate limits and idempotency working when Redis fails (5.6, audit §17.5). Each call goes to [primary];
 * if it throws, the call is answered by this instance's own memory ([fallback]) and the primary is left alone for
 * [coolDown], so a dead Redis doesn't slow every request. Limits are then enforced per instance rather than across
 * all of them: weaker, but never switched off. [onFallback] counts each fallback (metric
 * `smartcart_redis_fallback_total`).
 */
class FailSafe<T : Any>(
    private val primary: T,
    private val fallback: T,
    private val clock: Clock,
    private val name: String,
    private val coolDown: Duration = Duration.ofSeconds(10),
) {
    private val log = LoggerFactory.getLogger(FailSafe::class.java)
    @Volatile var onFallback: () -> Unit = {}
    @Volatile private var skipUntil: Instant = Instant.MIN

    fun <R> call(block: (T) -> R): R {
        if (clock.instant().isBefore(skipUntil)) { onFallback(); return block(fallback) }
        return try {
            block(primary)
        } catch (e: Exception) {
            log.warn("{} unavailable ({}); using this instance's memory for {}", name, e.javaClass.simpleName, coolDown)
            skipUntil = clock.instant().plus(coolDown)
            onFallback()
            block(fallback)
        }
    }
}

class FailSafeRateLimiter(primary: RateLimiter, fallback: RateLimiter, clock: Clock) : RateLimiter {
    val guard = FailSafe(primary, fallback, clock, "Redis rate limiter")
    override fun hit(key: String, limit: Int, window: Duration) = guard.call { it.hit(key, limit, window) }
    override fun peek(key: String) = guard.call { it.peek(key) }
    override fun reset(key: String) = guard.call { it.reset(key) }
    override fun ttlSeconds(key: String) = guard.call { it.ttlSeconds(key) }
    override fun setFlag(key: String, ttl: Duration) = guard.call { it.setFlag(key, ttl) }
}

class FailSafeIdempotencyStore(primary: IdempotencyStore, fallback: IdempotencyStore, clock: Clock) : IdempotencyStore {
    val guard = FailSafe(primary, fallback, clock, "Redis idempotency store")
    override fun claim(scope: String, key: String) = guard.call { it.claim(scope, key) }
    override fun complete(scope: String, key: String, response: StoredResponse) = guard.call { it.complete(scope, key, response) }
    override fun release(scope: String, key: String) = guard.call { it.release(scope, key) }
}
