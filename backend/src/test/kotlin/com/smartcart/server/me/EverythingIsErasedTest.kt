package com.smartcart.server.me

import com.smartcart.server.chat.allowAi
import com.smartcart.server.chat.newChat
import com.smartcart.server.chat.say
import com.smartcart.server.mail.MailTemplate
import com.smartcart.server.providers.approve
import com.smartcart.server.providers.setFlag
import com.smartcart.server.support.PASSWORD
import com.smartcart.server.support.RecordingMailer
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.postJson
import com.smartcart.server.support.putJson
import com.smartcart.server.support.register
import com.smartcart.server.support.testServices
import com.smartcart.server.support.withApp
import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Phase 5.1 (audit P1 #3): export and deletion reach every store that holds a person's data, the Phase 4 ones
 * included — synced order history, cart tasks and their handoff links, quotes, suggestion feedback, chat.
 */
class EverythingIsErasedTest {
    private val key get() = UUID.randomUUID().toString()
    private suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun delete(scope: String) = """{"scope":"$scope","password":"$PASSWORD"}"""

    /** Two orders synced after review (CR-007). */
    private suspend fun HttpClient.syncOrders(t: String) {
        setFlag("history.import.enabled", true)
        setFlag("history.upload.enabled", true)
        putJson("/v1/me/consents/history.blinkit", """{"granted":true,"version":"2026-11"}""", t)
        val s = postJson("/v1/history/import", """{"providers":["blinkit"],"fields":["order_date","items","quantity","amounts"],"upload_mode":"normalized_upload"}""", key, t).obj()
        val salt = s.s("dedup_salt")
        fun ref(id: String) = MessageDigest.getInstance("SHA-256").digest("${salt}blinkit:$id".toByteArray()).joinToString("") { "%02x".format(it) }
        val orders = listOf("2026-11-12T03:00:00Z", "2026-11-19T03:00:00Z").mapIndexed { i, at ->
            """{"source_ref":"${ref("B-$i")}","ordered_at":"$at","total":{"amount_minor":14500,"currency":"INR"},"items":[{"name":"Toned milk 1 L","quantity":2,"amount":{"amount_minor":5600,"currency":"INR"}}],"extraction_confidence":"high"}"""
        }
        val batch = """{"batch_seq":1,"provider":"blinkit","status":"completed","orders_found":2,"adapter":{"key":"teststore","version":"1"},"reviewed":true,"orders":[${orders.joinToString(",")}],"import_outcome":"completed"}"""
        check(postJson("/v1/history/import/${s.s("session_id")}/batches", batch, key, t).status.value == 200)
    }

    /** A cart task for Blinkit, with a confirmed quote. */
    private suspend fun HttpClient.makeTask(t: String): String {
        setFlag("automation.global.enabled", true); setFlag("provider.blinkit.enabled", true); approve("blinkit")
        putJson("/v1/me/consents/automation.blinkit", """{"granted":true,"version":"2026-11"}""", t)
        val cart = """[{"line_id":"x1","name":"Eggs","quantity":2,"size":"12 pack"}]"""
        val q = postJson("/v1/comparison/quotes", """{"category":"grocery","cart_lines":$cart,"eligible_providers":["blinkit","bigbasket"],"objective":"lowest_total"}""", key, t).obj().s("quote_id")
        postJson("/v1/comparison/quotes/$q/confirm", """{"provider":"blinkit","acknowledged_switch":true}""", key, t)
        return postJson("/v1/cart-tasks", """{"quote_id":"$q","provider":"blinkit","task_type":"add_to_cart"}""", key, t).obj().s("task_id")
    }

    @Test fun deletingOrderHistoryDeletesTheSyncedOrders() = withApp { s ->
        val t = client.register().tokens.accessToken
        client.syncOrders(t)
        val other = client.register("ravi.s", "ravi@example.com", "dev-9").tokens.accessToken
        client.syncOrders(other)
        assertEquals(2, s.phase4.exportHistory("priya.k").size)

        assertEquals(202, client.postJson("/v1/me/data/delete", delete("history"), key, t).status.value)
        s.dataRequests.processPending()

        assertTrue(s.phase4.exportHistory("priya.k").isEmpty(), "\"Your order history was deleted.\" is now true")
        assertFalse(client.getAuthed("/v1/dashboard/summary", t).obj()["kpis"]!!.jsonObject.s("total_orders") == "2", "the dashboard no longer uses them")
        assertEquals(2, s.phase4.exportHistory("ravi.s").size, "someone else's history is untouched")
        assertEquals(200, client.getAuthed("/v1/me", t).status.value, "the account stays")
    }

    @Test fun deletingTheAccountDeletesTasksLinksAndHistoryToo() = withApp { s ->
        val t = client.register().tokens.accessToken
        client.syncOrders(t)
        val taskId = client.makeTask(t)
        assertEquals(1, s.phase4.exportTasks("priya.k").size)

        assertEquals(202, client.postJson("/v1/me/data/delete", delete("account"), key, t).status.value)
        s.dataRequests.processPending()

        assertTrue(s.phase4.exportTasks("priya.k").isEmpty())
        assertTrue(s.phase4.exportHistory("priya.k").isEmpty())
        // Someone who later registers the same user ID inherits nothing.
        val again = client.register().tokens.accessToken
        assertEquals(404, client.getAuthed("/v1/cart-tasks/$taskId", again).status.value)
        assertFalse(client.getAuthed("/v1/dashboard/summary", again).obj()["kpis"]!!.jsonObject.s("total_orders") == "2", "nor the old account's dashboard")
    }

    @Test fun theExportIncludesChatsOrdersAndTasks() {
        val mail = RecordingMailer()
        withApp(testServices(mailer = mail)) { s ->
            val t = client.register().tokens.accessToken
            client.allowAi(t)
            client.say(t, client.newChat(t), "2 x eggs and brown bread")
            client.syncOrders(t)
            client.makeTask(t)

            assertEquals(202, client.postJson("/v1/me/data/export", """{"password":"$PASSWORD"}""", key, t).status.value)
            s.dataRequests.processPending()
            val export = Json.parseToJsonElement(mail.sent.single { it.template == MailTemplate.DATA_EXPORT }.params.getValue("export_json")).jsonObject
            val chats = export["chats"]!!.jsonArray
            assertTrue("2 x eggs and brown bread" in chats.toString(), "chat messages, as stored (redacted)")
            assertEquals(2, export["order_history"]!!.jsonArray.size)
            assertEquals(1, export["cart_tasks"]!!.jsonArray.size)
            assertFalse(PASSWORD in export.toString())
        }
    }
}
