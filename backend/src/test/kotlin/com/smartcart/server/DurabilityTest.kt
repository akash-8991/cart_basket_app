package com.smartcart.server

import com.smartcart.server.providers.approve
import com.smartcart.server.providers.setFlag
import com.smartcart.server.security.InMemoryIdempotencyStore
import com.smartcart.server.security.InMemoryRateLimiter
import com.smartcart.server.security.SigningKeys
import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.RecordingMailer
import com.smartcart.server.support.TestDb
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.login
import com.smartcart.server.support.postJson
import com.smartcart.server.support.putJson
import com.smartcart.server.support.register
import com.smartcart.server.support.testConfig
import com.smartcart.server.support.withApp
import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 5.7 (audit §22 P1 #5): comparisons, cart tasks, handoff links, synced history and suggestion feedback live in
 * PostgreSQL. A restart keeps them; two instances can't both act on the same task or link; and one query shows the
 * snapshot a task was approved on, who approved it and when, and how it ended.
 */
class DurabilityTest {
    private val key get() = UUID.randomUUID().toString()
    private suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    // Production keeps its secrets across restarts (SMARTCART_SECRET_KEY, JWT keys); so does this "deployment".
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val jwt = SigningKeys.generate().let { k -> Base64.getEncoder().encodeToString(k.private.encoded) to Base64.getEncoder().encodeToString(k.public.encoded) }
    private val clock = MutableClock()

    /** One server instance on [db]; each call is a fresh process (nothing shared in memory). */
    private fun instance(db: DataSource) = Services(
        testConfig().copy(secretKey = secret, jwtPrivateKey = jwt.first, jwtPublicKey = jwt.second), db,
        clock = clock, limiter = InMemoryRateLimiter(clock), idempotency = InMemoryIdempotencyStore(clock), mailer = RecordingMailer(),
    )

    private suspend fun HttpClient.unlock(t: String) {
        setFlag("automation.global.enabled", true); setFlag("provider.blinkit.enabled", true); approve("blinkit")
        putJson("/v1/me/consents/automation.blinkit", """{"granted":true,"version":"2026-11"}""", t)
    }

    private suspend fun HttpClient.confirmedQuote(t: String): String {
        val q = postJson("/v1/comparison/quotes", """{"category":"grocery","cart_lines":[{"line_id":"x1","name":"Eggs","quantity":2,"size":"12 pack"}],"eligible_providers":["blinkit","bigbasket"],"objective":"lowest_total"}""", key, t).obj().s("quote_id")
        postJson("/v1/comparison/quotes/$q/confirm", """{"provider":"blinkit","acknowledged_switch":true}""", key, t)
        return q
    }

    private suspend fun HttpClient.syncOrders(t: String) {
        setFlag("history.import.enabled", true); setFlag("history.upload.enabled", true)
        putJson("/v1/me/consents/history.blinkit", """{"granted":true,"version":"2026-11"}""", t)
        val s = postJson("/v1/history/import", """{"providers":["blinkit"],"fields":["order_date","items","quantity","amounts"],"upload_mode":"normalized_upload"}""", key, t).obj()
        fun ref(id: String) = MessageDigest.getInstance("SHA-256").digest("${s.s("dedup_salt")}blinkit:$id".toByteArray()).joinToString("") { "%02x".format(it) }
        val orders = listOf("2026-11-05T03:00:00Z", "2026-11-12T03:00:00Z", "2026-11-19T03:00:00Z").mapIndexed { i, at ->
            """{"source_ref":"${ref("B-$i")}","ordered_at":"$at","total":{"amount_minor":14500,"currency":"INR"},"items":[{"name":"Toned milk 1 L","quantity":2,"amount":{"amount_minor":5600,"currency":"INR"}}],"extraction_confidence":"high"}"""
        }
        val batch = """{"batch_seq":1,"provider":"blinkit","status":"completed","orders_found":3,"adapter":{"key":"teststore","version":"1"},"reviewed":true,"orders":[${orders.joinToString(",")}],"import_outcome":"completed"}"""
        check(postJson("/v1/history/import/${s.s("session_id")}/batches", batch, key, t).status.value == 200)
    }

    @Test fun aRestartKeepsComparisonsTasksLinksHistoryAndFeedback() {
        val db = TestDb.fresh()
        lateinit var taskId: String
        lateinit var quoteId: String
        lateinit var link: String
        lateinit var dismissedId: String
        lateinit var taskBefore: String
        withApp(instance(db)) {
            val t = client.register().tokens.accessToken
            client.unlock(t)
            quoteId = client.confirmedQuote(t)
            val task = client.postJson("/v1/cart-tasks", """{"quote_id":"$quoteId","provider":"blinkit","task_type":"add_to_cart"}""", key, t).obj()
            taskId = task.s("task_id")
            val ids = task["planned_actions"]!!.jsonArray.joinToString(",") { "\"${it.jsonObject.s("action_id")}\"" }
            client.postJson("/v1/cart-tasks/$taskId/approve", """{"approved_action_ids":[$ids],"approval_nonce":"${task.s("approval_nonce")}"}""", key, t)
            taskBefore = client.getAuthed("/v1/cart-tasks/$taskId", t).bodyAsText() // simulated to a ready cart (development)
            link = client.postJson("/v1/deep-links", """{"task_id":"$taskId"}""", key, t).obj().s("handoff_url").substringAfterLast('/')
            client.syncOrders(t)
            dismissedId = client.getAuthed("/v1/recommendations", t).obj()["recommendations"]!!.jsonArray.first().jsonObject.s("recommendation_id")
            client.postJson("/v1/recommendations/$dismissedId/feedback", """{"useful":false}""", key, t)
        }

        // The process restarts: a new instance, nothing in memory, the same database and secrets.
        withApp(instance(db)) {
            val t = client.login().tokens.accessToken
            assertEquals(taskBefore, client.getAuthed("/v1/cart-tasks/$taskId", t).bodyAsText(), "the task, as it was")
            assertEquals(200, client.getAuthed("/v1/comparison/quotes/$quoteId", t).status.value, "the comparison")
            val redeemed = client.postJson("/v1/deep-links/redeem", """{"token":"$link"}""", key, t)
            assertEquals(200, redeemed.status.value, "the link made before the restart works: ${redeemed.bodyAsText()}")
            assertEquals("HANDED_OFF", client.getAuthed("/v1/cart-tasks/$taskId", t).obj().s("status"))
            assertEquals(404, client.postJson("/v1/deep-links/redeem", """{"token":"$link"}""", key, t).status.value, "and is still single-use")
            assertEquals(3, client.getAuthed("/v1/history/orders", t).obj()["orders"]!!.jsonArray.size, "synced orders")
            assertTrue(client.getAuthed("/v1/recommendations", t).obj()["recommendations"]!!.jsonArray.none { it.jsonObject.s("recommendation_id") == dismissedId }, "\"not useful\" is remembered")
        }
    }

    @Test fun twoInstancesCantBothApproveATaskOrUseALink() {
        val db = TestDb.fresh()
        val a = instance(db)
        val b = instance(db)
        lateinit var token: String
        lateinit var task: JsonObject
        withApp(a) {
            token = client.register().tokens.accessToken
            client.unlock(token)
            val q = client.confirmedQuote(token)
            task = client.postJson("/v1/cart-tasks", """{"quote_id":"$q","provider":"blinkit","task_type":"add_to_cart"}""", key, token).obj()
        }
        val ids = task["planned_actions"]!!.jsonArray.joinToString(",") { "\"${it.jsonObject.s("action_id")}\"" }
        val approve = """{"approved_action_ids":[$ids],"approval_nonce":"${task.s("approval_nonce")}"}"""
        val id = task.s("task_id")

        // The same single-use approval sent to both instances at once: exactly one wins.
        var link = ""
        withApp(a) {
            val onA = this
            withApp(b) {
                val onB = this
                val results = coroutineScope {
                    listOf(onA, onB).map { inst -> async { inst.client.postJson("/v1/cart-tasks/$id/approve", approve, key, token).status.value } }.awaitAll()
                }
                assertEquals(listOf(200, 409), results.sorted(), "one approval, one conflict: $results")
                onA.client.getAuthed("/v1/cart-tasks/$id", token)
                link = onA.client.postJson("/v1/deep-links", """{"task_id":"$id"}""", key, token).obj().s("handoff_url").substringAfterLast('/')
                val redeemed = coroutineScope {
                    listOf(onA, onB).map { inst -> async { inst.client.postJson("/v1/deep-links/redeem", """{"token":"$link"}""", key, token).status.value } }.awaitAll()
                }
                assertEquals(listOf(200, 404), redeemed.sorted(), "one link, used once: $redeemed")
            }
        }
    }

    @Test fun oneQueryShowsSnapshotApprovalAndOutcome() {
        val db = TestDb.fresh()
        lateinit var session: String
        lateinit var taskId: String
        withApp(instance(db)) {
            val s = client.register()
            session = s.sessionId
            val t = s.tokens.accessToken
            client.unlock(t)
            val q = client.confirmedQuote(t)
            val task = client.postJson("/v1/cart-tasks", """{"quote_id":"$q","provider":"blinkit","task_type":"add_to_cart"}""", key, t).obj()
            taskId = task.s("task_id")
            val ids = task["planned_actions"]!!.jsonArray.joinToString(",") { "\"${it.jsonObject.s("action_id")}\"" }
            client.postJson("/v1/cart-tasks/$taskId/approve", """{"approved_action_ids":[$ids],"approval_nonce":"${task.s("approval_nonce")}"}""", key, t)
            client.getAuthed("/v1/cart-tasks/$taskId", t)
        }
        // docs/runbooks/README.md: "which snapshot was this cart approved on, by whom, and how did it end?"
        db.connection.use { c ->
            c.prepareStatement(
                """
                select t.task_id, t.quote_id, q.confirmed_provider, t.approved_by_session, t.approved_at, t.status,
                       json_array_length(t.state->'snapshotLines') as lines
                from cart_tasks t join quotes q on q.quote_id = t.quote_id
                where t.task_id = ?
                """.trimIndent(),
            ).use { st ->
                st.setString(1, taskId)
                st.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals("blinkit", rs.getString("confirmed_provider"))
                    assertEquals(session, rs.getString("approved_by_session"), "the session that approved it")
                    assertTrue(rs.getTimestamp("approved_at") != null)
                    assertEquals("CART_READY", rs.getString("status"))
                    assertEquals(1, rs.getInt("lines"), "the snapshot it was approved on")
                }
            }
        }
    }

    @Test fun comparisonsAndTasksAreKept90Days() {
        val db = TestDb.fresh()
        val s = instance(db)
        withApp(s) {
            val t = client.register().tokens.accessToken
            client.unlock(t)
            val q = client.confirmedQuote(t)
            client.postJson("/v1/cart-tasks", """{"quote_id":"$q","provider":"blinkit","task_type":"add_to_cart"}""", key, t)
        }
        fun count(table: String) = db.connection.use { c -> c.createStatement().executeQuery("select count(*) from $table").use { it.next(); it.getInt(1) } }
        clock.advance(java.time.Duration.ofDays(89))
        s.phase4.purgeExpired()
        assertEquals(1, count("cart_tasks"), "kept for 90 days")
        clock.advance(java.time.Duration.ofDays(2))
        s.phase4.purgeExpired()
        assertEquals(0, count("quotes"))
        assertEquals(0, count("cart_tasks"), "and then gone, with their snapshot")
    }
}
