package com.smartcart.server.history

import com.smartcart.server.providers.ProviderRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
 * The dashboard and suggestions from a person's synced orders (Phase 4.6, D-036). The same rules as the phone's
 * `OrderInsights` (`android/core/data/.../history/OrderInsights.kt`); both are pinned by `OrderInsightsTest`
 * against the frozen order fixture, so the figures agree wherever they are worked out.
 */
object OrderInsights {
    val ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
    val FRESH_FOR: Duration = Duration.ofDays(7)

    data class Item(val name: String, val quantity: Int)
    data class O(val provider: String, val category: String, val orderedAt: Instant, val status: String, val totalMinor: Long, val currency: String, val items: List<Item>) {
        val counted get() = status != "CANCELLED" && status != "REFUNDED"
        val month: YearMonth get() = YearMonth.from(orderedAt.atZone(ZONE))
        val date: LocalDate get() = orderedAt.atZone(ZONE).toLocalDate()
    }

    /** An order as the API lists it (`Order`). */
    fun parse(o: JsonObject): O {
        fun s(k: String) = o[k]!!.jsonPrimitive.content
        val total = o["total"]!!.jsonObject
        return O(
            provider = s("provider"),
            category = s("category"),
            orderedAt = Instant.parse(s("ordered_at")),
            status = s("status"),
            totalMinor = total["amount_minor"]!!.jsonPrimitive.content.toLong(),
            currency = total["currency"]!!.jsonPrimitive.content,
            items = o["items"]?.jsonArray.orEmpty().map { i -> i.jsonObject.let { Item(it["name"]!!.jsonPrimitive.content, it["quantity"]!!.jsonPrimitive.content.toInt()) } },
        )
    }

    private fun money(minor: Long, currency: String) = buildJsonObject { put("amount_minor", minor); put("currency", currency) }
    private fun oneDecimal(x: Double) = BigDecimal.valueOf(x).setScale(1, RoundingMode.HALF_UP).toDouble()
    private fun pct(now: Double, before: Double?): Double? = before?.takeIf { it != 0.0 }?.let { oneDecimal((now - it) / it * 100) }
    private fun num(x: Double?): JsonElement = x?.let(::JsonPrimitive) ?: JsonNull

    fun availableMonths(orders: List<O>, now: Instant): List<YearMonth> {
        val current = YearMonth.from(now.atZone(ZONE))
        val first = orders.minOfOrNull { it.month }?.takeIf { it <= current } ?: current
        return generateSequence(first) { it.plusMonths(1) }.takeWhile { it <= current }.toList()
    }

    private fun periodDays(month: YearMonth, now: Instant): Int {
        val today = now.atZone(ZONE).toLocalDate()
        return if (YearMonth.from(today) == month) today.dayOfMonth else month.lengthOfMonth()
    }

    data class Kpis(val orders: Int, val amount: Long, val currency: String, val perWeek: Double, val daysBetween: Double?) {
        val average: Long get() = if (orders == 0) 0 else BigDecimal(amount).divide(BigDecimal(orders), 0, RoundingMode.HALF_UP).toLong()
        fun json() = buildJsonObject {
            put("total_orders", orders)
            put("total_amount", money(amount, currency))
            put("average_order_value", money(average, currency))
            put("orders_per_week", perWeek)
            put("days_between_orders", num(daysBetween))
        }
    }

    fun kpis(orders: List<O>, month: YearMonth, now: Instant, currency: String): Kpis {
        val inMonth = orders.filter { it.counted && it.month == month && it.currency == currency }
        val n = inMonth.size
        val days = periodDays(month, now).toDouble()
        return Kpis(n, inMonth.sumOf { it.totalMinor }, currency, oneDecimal(n * 7 / days), if (n == 0) null else oneDecimal(days / n))
    }

    fun delta(now: Kpis, before: Kpis?) = buildJsonObject {
        put("total_orders_pct", num(pct(now.orders.toDouble(), before?.orders?.toDouble())))
        put("total_amount_pct", num(pct(now.amount.toDouble(), before?.amount?.toDouble())))
        put("orders_per_week_pct", num(pct(now.perWeek, before?.perWeek)))
    }

    fun splits(orders: List<O>, month: YearMonth, currency: String, categoryTitle: (String) -> String): Pair<JsonArray, JsonArray> {
        val inMonth = orders.filter { it.counted && it.month == month && it.currency == currency }
        fun split(key: (O) -> String, label: (String) -> String) = JsonArray(
            inMonth.groupBy(key).map { (k, os) -> Triple(k, os.size, os.sumOf { it.totalMinor }) }
                .sortedWith(compareByDescending<Triple<String, Int, Long>> { it.second }.thenByDescending { it.third }.thenBy { it.first })
                .map { (k, n, amount) -> buildJsonObject { put("key", k); put("label", label(k)); put("orders", n); put("amount", money(amount, currency)) } },
        )
        return split({ it.provider }, { ProviderRegistry.find(it)?.displayName ?: it }) to split({ it.category }, categoryTitle)
    }

    fun month(orders: List<O>, month: YearMonth, now: Instant, currency: String, categoryTitle: (String) -> String): JsonObject {
        val (p, c) = splits(orders, month, currency, categoryTitle)
        return buildJsonObject {
            put("month", month.toString())
            put("kpis", kpis(orders, month, now, currency).json())
            put("provider_split", p)
            put("category_split", c)
        }
    }

    fun freshness(lastImportedAt: Instant?, now: Instant) = buildJsonObject {
        when {
            lastImportedAt == null -> { put("status", "never_imported"); put("last_imported_at", JsonNull) }
            else -> {
                put("status", if (Duration.between(lastImportedAt, now) <= FRESH_FOR) "fresh" else "stale")
                put("last_imported_at", lastImportedAt.toString())
            }
        }
    }

    // ------------------------------------------------------------------ suggestions (FR-8)

    private val SIZE = Regex("""^(.*\S)\s+(\d+(?:\.\d+)?\s*(?:ml|l|ltr|g|gm|kg|pcs|pc|pack|units?))$""", RegexOption.IGNORE_CASE)

    fun splitSize(name: String): Pair<String, String?> {
        val m = SIZE.matchEntire(name.trim()) ?: return name.trim() to null
        return m.groupValues[1].trim() to m.groupValues[2].trim()
    }

    private val CONFIDENCE = listOf("high", "medium", "low")

    /** Suggestions as the API lists them (`Recommendation`), most due first, at most [limit]. */
    fun suggestions(orders: List<O>, now: Instant, limit: Int = 5): List<JsonObject> {
        val today = now.atZone(ZONE).toLocalDate()
        val eligible = orders.filter { it.category != "travel" && it.items.isNotEmpty() && it.orderedAt <= now }

        class Line(val key: String, val name: String, val category: String) {
            val dates = sortedSetOf<LocalDate>()
            val providers = mutableListOf<String>()
            val quantities = mutableListOf<Pair<LocalDate, Int>>()
            var notCounted = 0
        }
        val lines = LinkedHashMap<String, Line>()
        eligible.forEach { o ->
            o.items.forEach { i ->
                val key = o.category + ":" + i.name.trim().lowercase()
                val l = lines.getOrPut(key) { Line(key, i.name.trim(), o.category) }
                if (o.counted) { l.dates += o.date; l.providers += o.provider; l.quantities += o.date to i.quantity } else l.notCounted++
            }
        }

        class Candidate(val json: JsonObject, val due: Boolean, val confidence: Int, val dueness: Double, val count: Int, val id: String)

        return lines.values.filter { it.dates.size >= 2 }.groupBy { Triple(it.category, usual(it.providers), it.dates.toList()) }.mapNotNull { (k, basket) ->
            val (category, provider, dates) = k
            val intervals = dates.zipWithNext { a, c -> ChronoUnit.DAYS.between(a, c).toDouble() }.filter { it > 0 }
            if (intervals.isEmpty()) return@mapNotNull null
            val median = intervals.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
            val since = ChronoUnit.DAYS.between(dates.last(), today)
            if (since > 3 * median) return@mapNotNull null
            val regular = intervals.all { it in median * 0.5..median * 1.5 }
            val frequent = dates.count { ChronoUnit.DAYS.between(it, today) < 28 } >= 3
            val sameWeekday = dates.size >= 3 && dates.map { it.dayOfWeek }.distinct().size == 1
            val due = since >= 0.8 * median
            val reasons = listOfNotNull("frequent".takeIf { frequent }, "regular_interval".takeIf { regular }, "weekday_pattern".takeIf { sameWeekday }, "due_soon".takeIf { due })
            if (reasons.isEmpty()) return@mapNotNull null
            val notCounted = basket.maxOf { it.notCounted }
            var confidence = when {
                dates.size >= 4 && regular -> 0
                regular || dates.size >= 3 -> 1
                else -> 2
            }
            if (notCounted.toDouble() / (dates.size + notCounted) >= 1.0 / 3 && confidence < 2) confidence++

            val names = basket.map { splitSize(it.name).first }
            val id = "rec_" + hash(basket.joinToString("|") { it.key } + "|" + provider)
            val explanation = buildString {
                append("You ordered ${list(names)} ${dates.size} times since ${dates.first().dayOfMonth} ${dates.first().month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}, ")
                append("usually every ${days(median)}")
                if (sameWeekday) append(", on ${dates.first().dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}s")
                append(". Your last order was ${ago(since)}.")
            }
            val json = buildJsonObject {
                put("recommendation_id", id)
                put("label", list(names).replaceFirstChar { it.uppercase() })
                put("category", category)
                put("confidence", CONFIDENCE[confidence])
                put("reason_codes", buildJsonArray { reasons.forEach { add(JsonPrimitive(it)) } })
                put("explanation", explanation)
                put("usual_provider", provider)
                put("prefill_lines", buildJsonArray {
                    basket.forEachIndexed { i, l ->
                        val (name, size) = splitSize(l.name)
                        add(buildJsonObject {
                            put("line_id", "s${i + 1}"); put("name", name); put("quantity", usualQuantity(l.quantities))
                            put("size", size?.let(::JsonPrimitive) ?: JsonNull); put("brand", JsonNull); put("modifiers", JsonArray(emptyList()))
                        })
                    }
                })
            }
            Candidate(json, due, confidence, since / median, dates.size, id)
        }.sortedWith(compareByDescending<Candidate> { it.due }.thenBy { it.confidence }.thenByDescending { it.dueness }.thenByDescending { it.count }.thenBy { it.id })
            .take(limit).map { it.json }
    }

    private fun usual(providers: List<String>): String {
        val order = ProviderRegistry.all.map { it.key }
        return providers.groupingBy { it }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { order.indexOf(it.key).let { i -> if (i < 0) Int.MAX_VALUE else i } }).first().key
    }

    private fun usualQuantity(q: List<Pair<LocalDate, Int>>): Int {
        val counts = q.groupingBy { it.second }.eachCount()
        val top = counts.values.max()
        return q.sortedByDescending { it.first }.first { counts[it.second] == top }.second
    }

    private fun list(names: List<String>) = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()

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
