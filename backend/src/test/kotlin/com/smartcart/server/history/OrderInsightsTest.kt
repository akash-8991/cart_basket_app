package com.smartcart.server.history

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D-036: the same figures as the phone's `OrderInsightsTest`, from the same frozen order fixture, so the
 * dashboard agrees whether it is worked out on the phone or on the server.
 */
class OrderInsightsTest {
    private val orders = Json.parseToJsonElement(javaClass.getResourceAsStream("/contracts/fixtures/history/orders.json")!!.readAllBytes().decodeToString())
        .jsonObject["orders"]!!.jsonArray.map { OrderInsights.parse(it.jsonObject) }
    private val now = Instant.parse("2026-11-22T12:00:00Z")
    private val nov = YearMonth.of(2026, 11)
    private val titles = mapOf("grocery" to "Grocery", "food" to "Food ordering", "travel" to "Travel")
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    @Test fun kpisMatchThePhone() {
        val k = OrderInsights.kpis(orders, nov, now, "INR")
        assertEquals(8, k.orders)
        assertEquals(199_500, k.amount)
        assertEquals(24_938, k.average)
        assertEquals(2.5, k.perWeek)
        assertEquals(2.8, k.daysBetween)
        val oct = OrderInsights.kpis(orders, YearMonth.of(2026, 10), now, "INR")
        assertEquals(0.5, oct.perWeek)
        assertEquals(15.5, oct.daysBetween)
        val d = OrderInsights.delta(k, oct)
        assertEquals("300.0", d.s("total_orders_pct"))
        assertEquals("168.5", d.s("total_amount_pct"))
        assertEquals("400.0", d.s("orders_per_week_pct"))
        assertEquals(listOf(YearMonth.of(2026, 10), nov), OrderInsights.availableMonths(orders, now))
    }

    @Test fun splitsMatchThePhone() {
        val (p, c) = OrderInsights.splits(orders, nov, "INR") { titles.getValue(it) }
        assertEquals(listOf("blinkit:4:72800", "zomato:2:62000", "bigbasket:1:43300", "uber:1:21400"), p.map { it.jsonObject.let { o -> "${o.s("key")}:${o.s("orders")}:${o["amount"]!!.jsonObject.s("amount_minor")}" } })
        assertEquals(listOf("Grocery", "Food ordering", "Travel"), c.map { it.jsonObject.s("label") })
    }

    @Test fun suggestionsMatchThePhone() {
        val s = OrderInsights.suggestions(orders, now)
        assertEquals(listOf("Toned milk, Eggs and Bananas", "Atta and Toor dal", "Masala dosa and Filter coffee"), s.map { it.s("label") })
        assertEquals("high", s[0].s("confidence"))
        assertEquals("You ordered Toned milk, Eggs and Bananas 4 times since 2 Nov, usually every week. Your last order was 2 days ago.", s[0].s("explanation"))
        assertEquals(listOf("frequent", "regular_interval"), s[0]["reason_codes"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("You ordered Atta and Toor dal 2 times since 24 Oct, usually every 19 days. Your last order was 10 days ago.", s[1].s("explanation"))
        assertEquals(listOf("frequent", "regular_interval", "weekday_pattern"), s[2]["reason_codes"]!!.jsonArray.map { it.jsonPrimitive.content })
        val milk = s[0]["prefill_lines"]!!.jsonArray.first().jsonObject
        assertEquals(listOf("Toned milk", "2", "1 L"), listOf(milk.s("name"), milk.s("quantity"), milk.s("size")))
        assertTrue(OrderInsights.suggestions(orders, Instant.parse("2027-03-01T00:00:00Z")).isEmpty())
    }

    @Test fun freshnessLastsAWeek() {
        assertEquals("never_imported", OrderInsights.freshness(null, now).s("status"))
        assertEquals("fresh", OrderInsights.freshness(now.minusSeconds(7 * 86_400), now).s("status"))
        assertEquals("stale", OrderInsights.freshness(now.minusSeconds(7 * 86_400 + 1), now).s("status"))
        assertNull(OrderInsights.kpis(orders, YearMonth.of(2026, 9), now, "INR").daysBetween)
    }
}
