package com.smartcart.data.history

import com.smartcart.data.FileFixtureSource
import com.smartcart.data.Fixtures
import com.smartcart.model.CartLine
import com.smartcart.model.Category
import com.smartcart.model.Confidence
import com.smartcart.model.FreshnessStatus
import com.smartcart.model.Money
import com.smartcart.model.Order
import com.smartcart.model.OrderItem
import com.smartcart.model.OrderPage
import com.smartcart.model.OrderStatus
import com.smartcart.model.ProviderKey
import com.smartcart.model.ReasonCode
import com.smartcart.model.Split
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.YearMonth

/**
 * D-036: the dashboard and suggestion rules, worked by hand on the frozen order fixture
 * (`contracts/fixtures/history/orders.json`). The server's `OrderInsightsTest` checks the same figures.
 */
class OrderInsightsTest {
    private val orders = Fixtures(FileFixtureSource(File(System.getProperty("fixturesDir")))).load<OrderPage>("history/orders.json").orders
    private val now = Instant.parse("2026-11-22T12:00:00Z") // 17:30 on 22 Nov in India
    private val nov = YearMonth.of(2026, 11)
    private val titles = mapOf(Category.GROCERY to "Grocery", Category.FOOD to "Food ordering", Category.TRAVEL to "Travel")
    private fun inr(minor: Long) = Money(minor, "INR")

    @Test fun cancelledAndRefundedOrdersArentCountedAndTheMonthSoFarIsThePeriod() {
        val k = OrderInsights.kpis(orders, nov, now, "INR")
        // 10 orders in November; the refunded Swiggy and cancelled Rapido orders don't count.
        assertEquals(8, k.totalOrders)
        assertEquals(inr(4 * 18200L + 2 * 31000 + 21400 + 43300), k.totalAmount)
        assertEquals(inr(24938), k.averageOrderValue) // 199,500 ÷ 8 = 24,937.5, rounded half up
        assertEquals("8 orders in the 22 days so far", 2.5, k.ordersPerWeek, 0.0)
        assertEquals(2.8, k.daysBetweenOrders!!, 0.0) // 22 ÷ 8 = 2.75

        val oct = OrderInsights.kpis(orders, YearMonth.of(2026, 10), now, "INR")
        assertEquals(2, oct.totalOrders)
        assertEquals("a past month is its whole length (31 days)", 0.5, oct.ordersPerWeek, 0.0)
        assertEquals(15.5, oct.daysBetweenOrders!!, 0.0)

        val d = OrderInsights.delta(k, oct)
        assertEquals(300.0, d.totalOrdersPct!!, 0.0)
        assertEquals(168.5, d.totalAmountPct!!, 0.0)
        assertEquals(400.0, d.ordersPerWeekPct!!, 0.0)
        assertNull("no change against a month with no orders", OrderInsights.delta(k, OrderInsights.kpis(orders, YearMonth.of(2026, 9), now, "INR")).totalOrdersPct)
    }

    @Test fun splitsByProviderAndCategory() {
        val (p, c) = OrderInsights.splits(orders, nov, "INR") { titles.getValue(it) }
        assertEquals(
            listOf(
                Split("blinkit", "Blinkit", 4, inr(72800)),
                Split("zomato", "Zomato", 2, inr(62000)),
                Split("bigbasket", "BigBasket", 1, inr(43300)),
                Split("uber", "Uber", 1, inr(21400)),
            ),
            p,
        )
        assertEquals(listOf(Split("grocery", "Grocery", 5, inr(116100)), Split("food", "Food ordering", 2, inr(62000)), Split("travel", "Travel", 1, inr(21400))), c)
        assertEquals(listOf(YearMonth.of(2026, 10), nov), OrderInsights.availableMonths(orders, now))
    }

    @Test fun ordersAreDatedInIndiaTime() {
        // 20:00 UTC on 31 Oct is 01:30 on 1 Nov in India.
        val late = order("2026-10-31T20:00:00Z")
        assertEquals(nov, OrderInsights.monthOf(late))
    }

    @Test fun freshnessLastsAWeek() {
        assertEquals(FreshnessStatus.NEVER_IMPORTED, OrderInsights.freshness(null, now).status)
        assertEquals(FreshnessStatus.FRESH, OrderInsights.freshness(now.minusSeconds(7 * 86_400), now).status)
        assertEquals(FreshnessStatus.STALE, OrderInsights.freshness(now.minusSeconds(7 * 86_400 + 1), now).status)
    }

    @Test fun suggestionsComeFromWhatIsBoughtAgain() {
        val s = OrderInsights.suggestions(orders, now)
        assertEquals(listOf("Toned milk, Eggs and Bananas", "Atta and Toor dal", "Masala dosa and Filter coffee"), s.map { it.label })

        val weekly = s[0]
        assertEquals(Category.GROCERY, weekly.category)
        assertEquals(ProviderKey.BLINKIT, weekly.usualProvider)
        assertEquals(Confidence.HIGH, weekly.confidence) // 4 orders, every 7, 7 and 4 days
        assertEquals(listOf(ReasonCode.FREQUENT, ReasonCode.REGULAR_INTERVAL), weekly.reasonCodes)
        assertEquals("You ordered Toned milk, Eggs and Bananas 4 times since 2 Nov, usually every week. Your last order was 2 days ago.", weekly.explanation)
        assertEquals(listOf(CartLine("s1", "Toned milk", 2, "1 L"), CartLine("s2", "Eggs", 1, "12 pack"), CartLine("s3", "Bananas", 1, "6 pcs")), weekly.prefillLines)

        val restock = s[1]
        assertEquals(Confidence.MEDIUM, restock.confidence) // only twice, 19 days apart
        assertEquals(listOf(ReasonCode.REGULAR_INTERVAL), restock.reasonCodes)
        assertEquals("You ordered Atta and Toor dal 2 times since 24 Oct, usually every 19 days. Your last order was 10 days ago.", restock.explanation)

        val dinner = s[2]
        assertEquals(listOf(ReasonCode.FREQUENT, ReasonCode.REGULAR_INTERVAL, ReasonCode.WEEKDAY_PATTERN), dinner.reasonCodes)
        assertTrue(dinner.explanation.contains("on Thursdays"))
        assertEquals("no pack size to split off", null, dinner.prefillLines.first().size)

        assertTrue("rides aren't suggested", s.none { it.category == Category.TRAVEL })
        assertTrue("a refunded one-off isn't a habit", s.none { it.label.contains("biryani") })
        assertEquals("the same orders give the same IDs", s.map { it.recommendationId }, OrderInsights.suggestions(orders, now).map { it.recommendationId })
    }

    @Test fun dueItemsComeFirstAndLapsedOnesDrop() {
        val later = Instant.parse("2026-11-27T12:00:00Z")
        val s = OrderInsights.suggestions(orders, later)
        assertEquals(ReasonCode.DUE_SOON, s.first().reasonCodes.last())
        assertEquals("Toned milk, Eggs and Bananas", s.first().label)
        assertTrue("nothing bought for three usual intervals is suggested", OrderInsights.suggestions(orders, Instant.parse("2027-03-01T00:00:00Z")).isEmpty())
    }

    @Test fun cancellationsAndRefundsLowerConfidence() {
        val days = listOf("2026-10-04", "2026-10-11", "2026-10-18", "2026-10-25", "2026-11-01")
        val steady = days.map { order("${it}T04:00:00Z") }
        assertEquals(Confidence.HIGH, OrderInsights.suggestions(steady, now).single().confidence)
        val refunded = steady + order("2026-11-08T04:00:00Z", OrderStatus.REFUNDED) + order("2026-11-15T04:00:00Z", OrderStatus.CANCELLED) + order("2026-11-16T04:00:00Z", OrderStatus.CANCELLED)
        assertEquals(Confidence.MEDIUM, OrderInsights.suggestions(refunded, now).single().confidence)
    }

    @Test fun sizesAreSplitOffOnlyWhenRecognisable() {
        assertEquals("Toned milk" to "500 ml", OrderInsights.splitSize("Toned milk 500 ml"))
        assertEquals("Atta" to "5 kg", OrderInsights.splitSize("Atta 5 kg"))
        assertEquals("Masala dosa" to null, OrderInsights.splitSize("Masala dosa"))
        assertEquals("Pack of 2 notebooks" to null, OrderInsights.splitSize("Pack of 2 notebooks"))
    }

    private fun order(at: String, status: OrderStatus = OrderStatus.DELIVERED) =
        Order("o_$at", ProviderKey.BLINKIT, Category.GROCERY, at, status, inr(10000), listOf(OrderItem("Curd 400 g", 1, inr(10000))), extractionConfidence = Confidence.HIGH)
}
