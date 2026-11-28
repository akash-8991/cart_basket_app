package com.smartcart.data.history

import com.smartcart.model.CartLine
import com.smartcart.model.Category
import com.smartcart.model.Confidence
import com.smartcart.model.DataFreshness
import com.smartcart.model.FreshnessStatus
import com.smartcart.model.KpiDelta
import com.smartcart.model.KpiSet
import com.smartcart.model.Money
import com.smartcart.model.MonthMetrics
import com.smartcart.model.Order
import com.smartcart.model.OrderStatus
import com.smartcart.model.ProviderKey
import com.smartcart.model.ReasonCode
import com.smartcart.model.Recommendation
import com.smartcart.model.Split
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Dashboard figures and purchase suggestions worked out from the person's own orders (Phase 4.6, D-036).
 * Deterministic: the same orders and clock always give the same result. The server runs the same rules on
 * synced history (`backend/.../history/OrderInsights.kt`); `OrderInsightsTest` on both sides pins them.
 *
 * Rules:
 * - Months are calendar months in India time ([ZONE]).
 * - Cancelled and refunded orders aren't counted in totals (the frozen order row says so); every other order
 *   counts at its stated total. Partly refunded orders count at the total the app showed.
 * - A month's period is its number of days, or for the current month the days so far including today.
 *   Orders per week = orders × 7 ÷ period; days between orders = period ÷ orders. One decimal place.
 * - Changes against the previous month are percentages to one decimal; none when the previous month had none.
 * - History is up to date for [FRESH_FOR] after the last import.
 */
object OrderInsights {
    val ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
    val FRESH_FOR: Duration = Duration.ofDays(7)

    fun counted(o: Order) = o.status != OrderStatus.CANCELLED && o.status != OrderStatus.REFUNDED

    fun monthOf(o: Order): YearMonth = YearMonth.from(Instant.parse(o.orderedAt).atZone(ZONE))

    private fun dateOf(o: Order): LocalDate = Instant.parse(o.orderedAt).atZone(ZONE).toLocalDate()

    private fun oneDecimal(x: Double): Double = BigDecimal.valueOf(x).setScale(1, RoundingMode.HALF_UP).toDouble()

    private fun pct(now: Double, before: Double?): Double? = before?.takeIf { it != 0.0 }?.let { oneDecimal((now - it) / it * 100) }

    /** The months from the first order's to [now]'s, oldest first; just the current month when there are no orders. */
    fun availableMonths(orders: List<Order>, now: Instant): List<YearMonth> {
        val current = YearMonth.from(now.atZone(ZONE))
        val first = orders.minOfOrNull(::monthOf)?.takeIf { it <= current } ?: current
        return generateSequence(first) { it.plusMonths(1) }.takeWhile { it <= current }.toList()
    }

    private fun periodDays(month: YearMonth, now: Instant): Int {
        val today = now.atZone(ZONE).toLocalDate()
        return if (YearMonth.from(today) == month) today.dayOfMonth else month.lengthOfMonth()
    }

    fun kpis(orders: List<Order>, month: YearMonth, now: Instant, currency: String): KpiSet {
        val inMonth = orders.filter { counted(it) && monthOf(it) == month && it.total.currency == currency }
        val n = inMonth.size
        val amount = inMonth.sumOf { it.total.amountMinor }
        val days = periodDays(month, now).toDouble()
        return KpiSet(
            totalOrders = n,
            totalAmount = Money(amount, currency),
            averageOrderValue = Money(if (n == 0) 0 else BigDecimal(amount).divide(BigDecimal(n), 0, RoundingMode.HALF_UP).toLong(), currency),
            ordersPerWeek = oneDecimal(n * 7 / days),
            daysBetweenOrders = if (n == 0) null else oneDecimal(days / n),
        )
    }

    fun delta(now: KpiSet, before: KpiSet?) = KpiDelta(
        totalOrdersPct = pct(now.totalOrders.toDouble(), before?.totalOrders?.toDouble()),
        totalAmountPct = pct(now.totalAmount.amountMinor.toDouble(), before?.totalAmount?.amountMinor?.toDouble()),
        ordersPerWeekPct = pct(now.ordersPerWeek, before?.ordersPerWeek),
    )

    /** Orders and amount per provider, then per category; most orders first. [categoryTitle] names a category as the server does. */
    fun splits(orders: List<Order>, month: YearMonth, currency: String, categoryTitle: (Category) -> String): Pair<List<Split>, List<Split>> {
        val inMonth = orders.filter { counted(it) && monthOf(it) == month && it.total.currency == currency }
        fun <K> split(key: (Order) -> K, id: (K) -> String, label: (K) -> String) = inMonth.groupBy(key).map { (k, os) ->
            Split(id(k), label(k), os.size, Money(os.sumOf { it.total.amountMinor }, currency))
        }.sortedWith(compareByDescending<Split> { it.orders }.thenByDescending { it.amount.amountMinor }.thenBy { it.key })
        return split({ it.provider }, ProviderKey::key, ProviderKey::displayName) to split({ it.category }, Category::key, categoryTitle)
    }

    fun month(orders: List<Order>, month: YearMonth, now: Instant, currency: String, categoryTitle: (Category) -> String): MonthMetrics {
        val (p, c) = splits(orders, month, currency, categoryTitle)
        return MonthMetrics(month.toString(), kpis(orders, month, now, currency), p, c)
    }

    fun freshness(lastImportedAt: Instant?, now: Instant) = when {
        lastImportedAt == null -> DataFreshness(FreshnessStatus.NEVER_IMPORTED)
        Duration.between(lastImportedAt, now) <= FRESH_FOR -> DataFreshness(FreshnessStatus.FRESH, lastImportedAt.toString())
        else -> DataFreshness(FreshnessStatus.STALE, lastImportedAt.toString())
    }

    // ------------------------------------------------------------------ suggestions (FR-8)

    /** "Toned milk 1 L" → ("Toned milk", "1 L"); a name without a recognisable pack size keeps it whole. */
    fun splitSize(name: String): Pair<String, String?> {
        val m = SIZE.matchEntire(name.trim()) ?: return name.trim() to null
        return m.groupValues[1].trim() to m.groupValues[2].trim()
    }

    private val SIZE = Regex("""^(.*\S)\s+(\d+(?:\.\d+)?\s*(?:ml|l|ltr|g|gm|kg|pcs|pc|pack|units?))$""", RegexOption.IGNORE_CASE)

    /** What the person seems to buy again, grouped into the baskets they buy together; the most due first, at most [limit]. */
    fun suggestions(orders: List<Order>, now: Instant, limit: Int = 5): List<Recommendation> {
        val today = now.atZone(ZONE).toLocalDate()
        // Rides aren't bought again like items; the comparison for a ride needs a pickup and drop.
        val eligible = orders.filter { it.category != Category.TRAVEL && it.items.isNotEmpty() && Instant.parse(it.orderedAt) <= now }

        class Item(val key: String, val name: String, val category: Category) {
            val dates = sortedSetOf<LocalDate>()
            val providers = mutableListOf<ProviderKey>()
            val quantities = mutableListOf<Pair<LocalDate, Int>>()
            var notCounted = 0
        }
        val items = LinkedHashMap<String, Item>()
        eligible.forEach { o ->
            o.items.forEach { i ->
                val key = o.category.key + ":" + i.name.trim().lowercase()
                val it = items.getOrPut(key) { Item(key, i.name.trim(), o.category) }
                if (counted(o)) {
                    it.dates += dateOf(o); it.providers += o.provider; it.quantities += dateOf(o) to i.quantity
                } else it.notCounted++
            }
        }

        data class Basket(val category: Category, val provider: ProviderKey, val dates: List<LocalDate>, val items: List<Item>)
        // Items bought on exactly the same days from the same app are one basket ("milk, eggs and bananas").
        val baskets = items.values.filter { it.dates.size >= 2 }.groupBy { Triple(it.category, usual(it.providers), it.dates.toList()) }
            .map { (k, v) -> Basket(k.first, k.second, k.third, v) }

        return baskets.mapNotNull { b ->
            val intervals = b.dates.zipWithNext { a, c -> ChronoUnit.DAYS.between(a, c).toDouble() }.filter { it > 0 }
            if (intervals.isEmpty()) return@mapNotNull null
            val median = median(intervals)
            val since = ChronoUnit.DAYS.between(b.dates.last(), today)
            if (since > 3 * median) return@mapNotNull null // lapsed: not bought for three usual intervals

            val regular = intervals.all { it in median * 0.5..median * 1.5 }
            val recentCount = b.dates.count { ChronoUnit.DAYS.between(it, today) < 28 }
            val sameWeekday = b.dates.size >= 3 && b.dates.map { it.dayOfWeek }.distinct().size == 1
            val due = since >= 0.8 * median
            val reasons = buildList {
                if (recentCount >= 3) add(ReasonCode.FREQUENT)
                if (regular) add(ReasonCode.REGULAR_INTERVAL)
                if (sameWeekday) add(ReasonCode.WEEKDAY_PATTERN)
                if (due) add(ReasonCode.DUE_SOON)
            }
            if (reasons.isEmpty()) return@mapNotNull null
            // Orders with these items that were cancelled or refunded make the pattern less certain.
            val notCounted = b.items.maxOf { it.notCounted }
            val refundRate = notCounted.toDouble() / (b.dates.size + notCounted)
            var confidence = when {
                b.dates.size >= 4 && regular -> Confidence.HIGH
                regular || b.dates.size >= 3 -> Confidence.MEDIUM
                else -> Confidence.LOW
            }
            if (refundRate >= 1.0 / 3 && confidence != Confidence.LOW) confidence = Confidence.entries[confidence.ordinal + 1]

            val names = b.items.map { splitSize(it.name).first }
            val lines = b.items.mapIndexed { i, it ->
                val (name, size) = splitSize(it.name)
                CartLine("s${i + 1}", name, usualQuantity(it.quantities), size)
            }
            val explanation = buildString {
                append("You ordered ${list(names)} ${b.dates.size} times since ${b.dates.first().dayOfMonth} ${month(b.dates.first())}, ")
                append("usually every ${days(median)}")
                if (sameWeekday) append(", on ${b.dates.first().dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}s")
                append(". Your last order was ${ago(since)}.")
            }
            Candidate(
                Recommendation(
                    recommendationId = "rec_" + hash(b.items.joinToString("|") { it.key } + "|" + b.provider.key),
                    label = list(names).replaceFirstChar { it.uppercase() },
                    category = b.category,
                    confidence = confidence,
                    reasonCodes = reasons,
                    explanation = explanation,
                    usualProvider = b.provider,
                    prefillLines = lines,
                ),
                dueness = since / median,
                count = b.dates.size,
            )
        }.sortedWith(compareByDescending<Candidate> { ReasonCode.DUE_SOON in it.r.reasonCodes }.thenBy { it.r.confidence.ordinal }.thenByDescending { it.dueness }.thenByDescending { it.count }.thenBy { it.r.recommendationId })
            .take(limit).map { it.r }
    }

    private class Candidate(val r: Recommendation, val dueness: Double, val count: Int)

    private fun usual(providers: List<ProviderKey>): ProviderKey =
        providers.groupingBy { it }.eachCount().entries.sortedWith(compareByDescending<Map.Entry<ProviderKey, Int>> { it.value }.thenBy { it.key.ordinal }).first().key

    /** The quantity bought most often; on a tie, the most recent. */
    private fun usualQuantity(q: List<Pair<LocalDate, Int>>): Int {
        val counts = q.groupingBy { it.second }.eachCount()
        val top = counts.values.max()
        return q.sortedByDescending { it.first }.first { counts[it.second] == top }.second
    }

    private fun median(x: List<Double>): Double = x.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    private fun list(names: List<String>) = when (names.size) {
        1 -> names[0]
        else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
    }

    private fun month(d: LocalDate) = d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

    private fun days(median: Double): String {
        val d = Math.round(median)
        return when {
            d == 7L -> "week"
            d % 7 == 0L && d >= 14 -> "${d / 7} weeks"
            d == 1L -> "day"
            else -> "$d days"
        }
    }

    private fun ago(days: Long) = when (days) {
        0L -> "today"
        1L -> "yesterday"
        else -> "$days days ago"
    }

    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
}
