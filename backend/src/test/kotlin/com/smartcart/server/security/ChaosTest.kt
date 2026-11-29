package com.smartcart.server.security

import com.smartcart.server.Services
import com.smartcart.server.mail.MailTemplate
import com.smartcart.server.mail.Mailer
import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.RecordingMailer
import com.smartcart.server.support.TestDb
import com.smartcart.server.support.errorCode
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.login
import com.smartcart.server.support.loginBody
import com.smartcart.server.support.normalisedBody
import com.smartcart.server.support.postJson
import com.smartcart.server.support.register
import com.smartcart.server.support.registerBody
import com.smartcart.server.support.testConfig
import com.smartcart.server.support.withApp
import io.ktor.client.statement.bodyAsText
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLTransientConnectionException
import java.time.Duration
import java.util.UUID
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 5.6 (audit §17.5): what the server does when what it depends on fails. Expected every time: a safe answer,
 * nothing half-done, and a clear way to recover — never a hang, a crash, or an answer that leaks something.
 */
class ChaosTest {
    private val clock = MutableClock()
    private val key get() = UUID.randomUUID().toString()

    /** Redis, as the server sees it: up or down on demand. */
    private class FlakyLimiter(private val real: RateLimiter) : RateLimiter {
        @Volatile var down = false
        var calls = 0
        private fun <T> io(f: () -> T): T { calls++; if (down) throw io.lettuce.core.RedisConnectionException("down"); return f() }
        override fun hit(key: String, limit: Int, window: Duration) = io { real.hit(key, limit, window) }
        override fun peek(key: String) = io { real.peek(key) }
        override fun reset(key: String) = io { real.reset(key) }
        override fun ttlSeconds(key: String) = io { real.ttlSeconds(key) }
        override fun setFlag(key: String, ttl: Duration) = io { real.setFlag(key, ttl) }
    }

    private class FlakyStore(private val real: IdempotencyStore) : IdempotencyStore {
        @Volatile var down = false
        private fun <T> io(f: () -> T): T { if (down) throw io.lettuce.core.RedisConnectionException("down"); return f() }
        override fun claim(scope: String, key: String) = io { real.claim(scope, key) }
        override fun complete(scope: String, key: String, response: StoredResponse) = io { real.complete(scope, key, response) }
        override fun release(scope: String, key: String) = io { real.release(scope, key) }
    }

    /** The database, reachable or not. */
    private class FlakyDataSource(private val real: DataSource) : DataSource by real {
        @Volatile var down = false
        override fun getConnection(): Connection = if (down) throw SQLTransientConnectionException("smartcart - Connection is not available, request timed out after 3000ms.") else real.connection
        override fun getConnection(username: String?, password: String?): Connection = connection
        override fun getLogWriter(): PrintWriter? = real.logWriter
        override fun getParentLogger(): Logger = real.parentLogger
    }

    private fun services(db: DataSource = TestDb.fresh(), limiter: RateLimiter = InMemoryRateLimiter(clock), idempotency: IdempotencyStore = InMemoryIdempotencyStore(clock), mailer: Mailer = RecordingMailer()) =
        Services(testConfig(), db, clock = clock, limiter = limiter, idempotency = idempotency, mailer = mailer)

    @Test fun whenRedisFailsLimitsAndIdempotencyKeepWorkingOnThisInstance() {
        val redisLimits = FlakyLimiter(InMemoryRateLimiter(clock))
        val redisKeys = FlakyStore(InMemoryIdempotencyStore(clock))
        val s = services(limiter = FailSafeRateLimiter(redisLimits, InMemoryRateLimiter(clock), clock), idempotency = FailSafeIdempotencyStore(redisKeys, InMemoryIdempotencyStore(clock), clock))
        withApp(s) {
            client.register()
            redisLimits.down = true; redisKeys.down = true

            assertEquals(200, client.postJson("/v1/auth/login", loginBody()).status.value, "sign-in still works")
            // Limits are still enforced, from this instance's memory.
            repeat(19) { client.postJson("/v1/auth/login", loginBody("nobody.$it", "wrong password 1", deviceId = "dev-1")) }
            assertEquals("rate_limited", client.postJson("/v1/auth/login", loginBody()).errorCode(), "the 21st from one device is still refused")
            // A retried request with the same idempotency key still gets the same answer.
            val k = key
            val first = client.postJson("/v1/auth/register", registerBody("asha.m", "asha@example.com", deviceId = "dev-7"), k)
            val again = client.postJson("/v1/auth/register", registerBody("asha.m", "asha@example.com", deviceId = "dev-7"), k)
            assertEquals(201, first.status.value)
            // A retried registration is a replay: the same account with a fresh session (tokens are never stored).
            assertEquals(201, again.status.value, again.bodyAsText())
            assertTrue("\"user_id\":\"asha.m\"" in again.bodyAsText())
            s.db.connection.use { c -> c.createStatement().executeQuery("select count(*) from users where user_id = 'asha.m'").use { it.next(); assertEquals(1, it.getInt(1)) } }
            assertTrue(s.metrics.counter("smartcart_redis_fallback_total").count() > 0)

            // Redis comes back: after the cool-down the server uses it again.
            redisLimits.down = false; redisKeys.down = false
            clock.advance(Duration.ofSeconds(11))
            val before = redisLimits.calls
            client.postJson("/v1/auth/login", loginBody("asha.m", deviceId = "dev-8"))
            assertTrue(redisLimits.calls > before, "back on Redis")
        }
    }

    @Test fun whenTheDatabaseIsUnreachableTheAnswerIs503WithARetryTime() {
        val db = FlakyDataSource(TestDb.fresh())
        withApp(services(db = db)) {
            val t = client.register().tokens.accessToken
            db.down = true
            val started = System.nanoTime()
            val r = client.postJson("/v1/auth/login", loginBody())
            assertEquals(503, r.status.value, r.bodyAsText())
            assertEquals("service_unavailable", r.errorCode())
            assertEquals("5", r.headers["Retry-After"])
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000, "answered at once, not after a hang")
            assertEquals(503, client.getAuthed("/v1/me", t).status.value)

            db.down = false
            assertEquals(200, client.getAuthed("/v1/me", t).status.value, "and recovers by itself")
        }
    }

    @Test fun whenMailFailsRecoveryStillAnswersTheSameForEveryone() {
        val mailer = object : Mailer {
            var down = false
            override fun send(to: String, template: MailTemplate, params: Map<String, String>) { if (down) throw java.io.IOException("mail provider down") }
        }
        val s = services(mailer = mailer)
        withApp(s) {
            client.register()
            mailer.down = true
            val real = client.postJson("/v1/auth/forgot-password", """{"user_id":"priya.k","email":"priya@example.com"}""")
            val unknown = client.postJson("/v1/auth/forgot-password", """{"user_id":"nobody.here","email":"nobody@example.com"}""")
            assertEquals(unknown.status.value, real.status.value, "a real account and an unknown one look the same (A-02)")
            assertEquals(unknown.normalisedBody(), real.normalisedBody())
            assertEquals(1.0, s.metrics.counter("smartcart_mail_failures_total", "template", "password_reset_code").count())

            // Registration doesn't fail half-way: the account is made, and the code can be sent again later.
            val reg = client.postJson("/v1/auth/register", registerBody("ravi.s", "ravi@example.com", deviceId = "dev-9"), key)
            assertEquals(201, reg.status.value, reg.bodyAsText())
            mailer.down = false
            client.login("ravi.s", deviceId = "dev-9") // the account works
        }
    }
}
