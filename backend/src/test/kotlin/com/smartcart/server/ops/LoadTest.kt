package com.smartcart.server.ops

import com.smartcart.server.Services
import com.smartcart.server.module
import com.smartcart.server.security.Decision
import com.smartcart.server.security.RateLimiter
import com.smartcart.server.support.PASSWORD
import com.smartcart.server.support.TestDb
import com.smartcart.server.support.loginBody
import com.smartcart.server.support.registerBody
import com.smartcart.server.support.testConfig
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Phase 5.6 (audit §18.1): the main paths under concurrent load on the real server (Netty, PostgreSQL), against the
 * audit's p95 targets. Runs only with SMARTCART_LOAD_TEST=1 (`tools/load-test.sh`): it takes minutes and its numbers
 * depend on the machine. Rate limits are off here (it measures capacity, not limits; RateLimitMatrixTest covers those).
 * Chat uses the deterministic model, so its figure is the server's own share; Claude adds its latency on top.
 */
class LoadTest {
    private object Unlimited : RateLimiter {
        override fun hit(key: String, limit: Int, window: Duration) = Decision(true, limit, limit, 60)
        override fun peek(key: String) = 0
        override fun reset(key: String) {}
        override fun ttlSeconds(key: String) = 0
        override fun setFlag(key: String, ttl: Duration) {}
    }

    private companion object {
        val MIX = listOf(0, 1, 3, 1, 2, 3, 1, 3, 2, 1, 3, 1, 2, 3, 1, 3, 2, 1, 3, 3)
    }

    private val targets = linkedMapOf("sign-in" to 500L, "chat message" to 4_000L, "comparison" to 10_000L, "dashboard" to 1_500L)

    @Test fun theMainPathsMeetTheirTargets() {
        assumeTrue(System.getenv("SMARTCART_LOAD_TEST") == "1", "set SMARTCART_LOAD_TEST=1 to run the load test")
        val users = System.getenv("SMARTCART_LOAD_USERS")?.toInt() ?: 40
        val seconds = System.getenv("SMARTCART_LOAD_SECONDS")?.toLong() ?: 60
        // Behind the same pool settings as production (Database.pool): 20 connections, 3 s to get one.
        val pool = com.zaxxer.hikari.HikariDataSource(com.zaxxer.hikari.HikariConfig().apply {
            dataSource = TestDb.fresh(); maximumPoolSize = 20; connectionTimeout = 3_000; validationTimeout = 1_000; poolName = "load"
        })
        val services = Services(testConfig(), pool, limiter = Unlimited)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { module(services) }.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).executor(Executors.newVirtualThreadPerTaskExecutor()).build()
        val base = "http://127.0.0.1:$port"
        fun post(path: String, body: String, token: String? = null) = http.send(
            HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString()).apply { token?.let { header("Authorization", "Bearer $it") } }
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        fun get(path: String, token: String) = http.send(
            HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer $token").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        fun field(json: String, name: String) = Regex("\"$name\":\"([^\"]+)\"").find(json)!!.groupValues[1]

        val timings = ConcurrentHashMap<String, CopyOnWriteArrayList<Long>>()
        val errors = ConcurrentHashMap<String, Int>()
        fun timed(what: String, f: () -> HttpResponse<String>): HttpResponse<String> {
            val t0 = System.nanoTime()
            val r = f()
            timings.getOrPut(what) { CopyOnWriteArrayList() } += (System.nanoTime() - t0) / 1_000_000
            if (r.statusCode() >= 400) errors.merge("$what ${r.statusCode()}", 1, Int::plus)
            return r
        }

        try {
            // Accounts (one device each), with AI consent.
            val tokens = (0 until users).map { i ->
                val r = post("/v1/auth/register", registerBody("load.user$i", "load$i@example.com", deviceId = "load-dev-$i"))
                check(r.statusCode() == 201) { r.body() }
                field(r.body(), "access_token").also { t ->
                    http.send(HttpRequest.newBuilder(URI("$base/v1/me/consents/ai_processing")).header("Content-Type", "application/json").header("Authorization", "Bearer $t")
                        .PUT(HttpRequest.BodyPublishers.ofString("""{"granted":true,"version":"2026-11"}""")).build(), HttpResponse.BodyHandlers.discarding())
                }
            }
            val ends = System.nanoTime() + seconds * 1_000_000_000
            val workers = Executors.newVirtualThreadPerTaskExecutor()
            (0 until users).map { i ->
                workers.submit {
                    val t = tokens[i]
                    val chat = field(post("/v1/chat/sessions", """{"category":"grocery"}""", t).body(), "session_id")
                    var n = 0
                    while (System.nanoTime() < ends) {
                        // Out of every 20: 1 sign-in, 7 chat messages, 4 comparisons, 8 dashboard loads. Sessions last
                        // up to 30 days, so sign-ins are rare in real use; each costs an Argon2id hash (D-018).
                        when (MIX[n++ % MIX.size]) {
                            0 -> timed("sign-in") { post("/v1/auth/login", loginBody("load.user$i", PASSWORD, deviceId = "load-dev-$i")) }
                            1 -> timed("chat message") {
                                post("/v1/chat/messages", com.smartcart.server.chat.messageBody(chat, "2 x toned milk 1 L and brown bread"), t)
                            }
                            2 -> {
                                // Comparison: create, then read until it's done (the person sees progress meanwhile).
                                val t0 = System.nanoTime()
                                val q = post("/v1/comparison/quotes", """{"category":"grocery","cart_lines":[{"line_id":"x1","name":"Eggs","quantity":2,"size":"12 pack"},{"line_id":"x2","name":"Bananas","quantity":1,"size":"6 pcs"}],"eligible_providers":["blinkit","bigbasket"],"objective":"lowest_total"}""", t)
                                if (q.statusCode() == 201) {
                                    val id = field(q.body(), "quote_id")
                                    while (get("/v1/comparison/quotes/$id", t).body().contains("\"status\":\"in_progress\"")) Thread.sleep(100)
                                    timings.getOrPut("comparison") { CopyOnWriteArrayList() } += (System.nanoTime() - t0) / 1_000_000
                                } else errors.merge("comparison ${q.statusCode()}", 1, Int::plus)
                            }
                            else -> timed("dashboard") { get("/v1/dashboard/summary", t) }
                        }
                    }
                }
            }.forEach { it.get() }
        } finally {
            server.stop(500, 2_000)
            pool.close()
        }

        fun pct(l: List<Long>, p: Double) = l.sorted().let { s -> s[((s.size - 1) * p).toInt()] }
        val cpus = Runtime.getRuntime().availableProcessors()
        val rows = targets.map { (what, target) ->
            val l = timings[what].orEmpty()
            val p95 = if (l.isEmpty()) -1 else pct(l, 0.95)
            Triple(what, target, p95) to "| $what | ${l.size} | ${if (l.isEmpty()) "—" else pct(l, 0.5)} | $p95 | ${if (l.isEmpty()) "—" else pct(l, 0.99)} | $target | ${if (p95 in 0..target) "met" else "**not met**"} |"
        }
        val report = File("build/reports/load/load.md").apply { parentFile.mkdirs() }
        report.writeText(
            "# Load test\n\n$users concurrent users for $seconds s on $cpus CPUs, real server (Netty), PostgreSQL 16 behind a 20-connection pool, rate limits off, " +
                "deterministic chat model. Times in ms.\n\n| Path | Requests | p50 | p95 | p99 | p95 target | |\n|---|---|---|---|---|---|---|\n" +
                rows.joinToString("\n") { it.second } +
                "\n\nSign-ins sustained: ${"%.1f".format(timings["sign-in"].orEmpty().size / seconds.toDouble())} a second. " +
                "Errors: ${if (errors.isEmpty()) "none" else errors.toString()}\n",
        )
        println(report.readText())
        assertTrue(errors.isEmpty(), "requests failed under load: $errors")
        rows.forEach { (r, _) -> assertTrue(r.third in 0..r.second, "${r.first}: p95 ${r.third} ms, target ${r.second} ms") }
    }
}
