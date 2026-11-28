package com.smartcart.server.history

import com.smartcart.server.providers.setFlag
import com.smartcart.server.support.assertContract
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.postJson
import com.smartcart.server.support.putJson
import com.smartcart.server.support.register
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

/** D-036: once a person has synced orders, the server's dashboard and suggestions come from them — and only theirs (A-17). */
class DashboardFromHistoryTest {
    private val key get() = UUID.randomUUID().toString()
    private suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private fun ref(salt: String, id: String) = MessageDigest.getInstance("SHA-256").digest("${salt}blinkit:$id".toByteArray()).joinToString("") { "%02x".format(it) }

    /** Three weekly Blinkit orders of milk and eggs, on Thursdays, synced after review. */
    private suspend fun HttpClient.syncWeeklyOrders(t: String) {
        setFlag("history.import.enabled", true)
        setFlag("history.upload.enabled", true)
        putJson("/v1/me/consents/history.blinkit", """{"granted":true,"version":"2026-11"}""", t)
        val s = postJson("/v1/history/import", """{"providers":["blinkit"],"fields":["order_date","items","quantity","amounts","status"],"upload_mode":"normalized_upload"}""", key, t).obj()
        val salt = s.s("dedup_salt")
        val orders = listOf("2026-11-05T03:00:00Z", "2026-11-12T03:00:00Z", "2026-11-19T03:00:00Z").mapIndexed { i, at ->
            """{"source_ref":"${ref(salt, "B-$i")}","ordered_at":"$at","status":"DELIVERED","total":{"amount_minor":14500,"currency":"INR"},"items":[{"name":"Toned milk 1 L","quantity":2,"amount":{"amount_minor":5600,"currency":"INR"}},{"name":"Eggs 12 pack","quantity":1,"amount":{"amount_minor":8400,"currency":"INR"}}],"extraction_confidence":"high"}"""
        }
        val batch = """{"batch_seq":1,"provider":"blinkit","status":"completed","orders_found":3,"confidence":"high","adapter":{"key":"teststore","version":"1"},"reviewed":true,"orders":[${orders.joinToString(",")}],"import_outcome":"completed"}"""
        check(postJson("/v1/history/import/${s.s("session_id")}/batches", batch, key, t).status.value == 200)
    }

    @Test fun theDashboardComesFromSyncedOrders() = withApp {
        val t = client.register().tokens.accessToken
        client.syncWeeklyOrders(t)
        val d = client.getAuthed("/v1/dashboard/summary", t).assertContract("GET", "/v1/dashboard/summary").obj()
        assertEquals("2026-11", d.s("month"))
        val k = d["kpis"]!!.jsonObject
        assertEquals("3", k.s("total_orders"))
        assertEquals("43500", k["total_amount"]!!.jsonObject.s("amount_minor"))
        assertEquals("0.8", k.s("orders_per_week")) // 3 orders in the 26 days of November so far
        assertEquals("8.7", k.s("days_between_orders"))
        assertEquals("fresh", d["freshness"]!!.jsonObject.s("status"))
        assertEquals(listOf("blinkit"), d["provider_split"]!!.jsonArray.map { it.jsonObject.s("key") })

        val recs = client.getAuthed("/v1/recommendations", t).assertContract("GET", "/v1/recommendations").obj()["recommendations"]!!.jsonArray.map { it.jsonObject }
        val weekly = recs.single()
        assertEquals("Toned milk and Eggs", weekly.s("label"))
        assertEquals(listOf("frequent", "regular_interval", "weekday_pattern", "due_soon"), weekly["reason_codes"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf(weekly), d["suggestions_preview"]!!.jsonArray.map { it.jsonObject })

        client.getAuthed("/v1/dashboard/monthly?from=2026-10&to=2026-11", t).assertContract("GET", "/v1/dashboard/monthly")
        val id = weekly.s("recommendation_id")
        check(client.postJson("/v1/recommendations/$id/feedback", """{"useful":false}""", key, t).status.value == 204)
        assertTrue(client.getAuthed("/v1/recommendations", t).obj()["recommendations"]!!.jsonArray.isEmpty(), "not useful hides it")
    }

    @Test fun anotherPersonsOrdersNeverChangeYourDashboard() = withApp {
        val t = client.register().tokens.accessToken
        client.syncWeeklyOrders(t)
        val other = client.register("ravi.s", "ravi@example.com", "dev-9").tokens.accessToken
        val d = client.getAuthed("/v1/dashboard/summary", other).obj()
        assertFalse(d["kpis"]!!.jsonObject.s("total_orders") == "3", "someone else's synced orders aren't counted (A-17)")
        assertEquals("rec_1", client.getAuthed("/v1/recommendations", other).obj()["recommendations"]!!.jsonArray.first().jsonObject.s("recommendation_id"))
    }
}
