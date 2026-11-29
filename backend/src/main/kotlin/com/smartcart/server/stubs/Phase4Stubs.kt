package com.smartcart.server.stubs

import com.smartcart.server.db.lockedUpdate
import com.smartcart.server.db.transaction
import com.smartcart.server.history.OrderInsights
import com.smartcart.server.comparison.ComparisonEngine
import com.smartcart.server.comparison.EngineInput
import com.smartcart.server.comparison.Fees
import com.smartcart.server.comparison.Offer
import com.smartcart.server.comparison.Reading
import com.smartcart.server.comparison.RequestedLine
import com.smartcart.server.comparison.SampleCatalog
import com.smartcart.server.flags.Flags
import com.smartcart.server.http.ApiException
import com.smartcart.server.http.ApiJson
import com.smartcart.server.http.ErrorCode
import com.smartcart.server.me.MeService
import com.smartcart.server.providers.ProviderRegistry
import com.smartcart.server.providers.ProviderService
import com.smartcart.server.security.RateLimiter
import com.smartcart.server.security.Secrets
import com.smartcart.server.tasks.CartTasks
import com.smartcart.server.tasks.HandoffTokens
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Fixture-backed stand-ins for the Phase 4 endpoints (D-020), so the app can be integrated end to end
 * before adapters and the comparison engine exist. The data is canned; the rules are not: ownership,
 * consent, kill switches, full-plan approval and terminal task states are enforced exactly as Phase 4
 * must enforce them. Development only — production answers service_unavailable.
 */
class Phase4Stubs(
    private val db: javax.sql.DataSource,
    private val flags: Flags,
    private val providers: ProviderService,
    private val me: MeService,
    private val limiter: RateLimiter,
    private val clock: Clock,
    secrets: Secrets,
    metrics: io.micrometer.core.instrument.MeterRegistry? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val deletedOrders = ConcurrentHashMap.newKeySet<String>()    // "<user>:<order>" (sample orders, development)

    /** A quote's inputs (4.4): the engine recomputes the quote from them each time it is read. Stored in `quotes` (5.7). */
    @kotlinx.serialization.Serializable
    private data class QuoteRow(val input: EngineInput, val device: Set<String>, val reported: Set<String> = emptySet())

    private class QuoteState(var input: EngineInput, val device: Set<String>, val reported: MutableSet<String>, val deadline: Instant, var confirmed: String?, var confirmedAt: Instant?)

    private fun loadQuote(c: java.sql.Connection, userId: String, quoteId: String, lock: Boolean): QuoteState? =
        c.prepareStatement("select state::text, device_deadline, confirmed_provider, confirmed_at from quotes where quote_id = ? and user_id = ?" + if (lock) " for update" else "").use { st ->
            st.setString(1, quoteId); st.setString(2, userId)
            st.executeQuery().use { rs ->
                if (!rs.next()) null
                else com.smartcart.server.db.StateJson.decodeFromString(QuoteRow.serializer(), rs.getString(1)).let { r ->
                    QuoteState(r.input, r.device, r.reported.toMutableSet(), rs.getTimestamp(2).toInstant(), rs.getString(3), rs.getTimestamp(4)?.toInstant())
                }
            }
        }

    private fun saveQuote(c: java.sql.Connection, st: QuoteState) {
        c.prepareStatement("update quotes set state = ?::json, confirmed_provider = ?, confirmed_at = ? where quote_id = ?").use { ps ->
            ps.setString(1, com.smartcart.server.db.StateJson.encodeToString(QuoteRow.serializer(), QuoteRow(st.input, st.device, st.reported)))
            ps.setString(2, st.confirmed); ps.setTimestamp(3, st.confirmedAt?.let(java.sql.Timestamp::from)); ps.setString(4, st.input.quoteId)
            ps.executeUpdate()
        }
    }

    /** Changes a quote under a row lock; null when [userId] has no such quote. */
    private fun <R> withQuote(userId: String, quoteId: String, change: (QuoteState) -> R): R? =
        db.lockedUpdate({ c -> loadQuote(c, userId, quoteId, lock = true) }, ::saveQuote, change)

    private fun readQuote(userId: String, quoteId: String): QuoteState? = db.connection.use { c -> loadQuote(c, userId, quoteId, lock = false) }

    private val tasks = CartTasks(db, flags, providers, me, limiter, clock, HandoffTokens(secrets, clock, metrics = metrics, store = com.smartcart.server.tasks.PgGrantStore(db)), metrics)
    private val history = com.smartcart.server.history.HistoryImports(db, flags, me, limiter, clock, secrets, metrics)

    private fun fixture(path: String): JsonObject =
        json.parseToJsonElement(Phase4Stubs::class.java.getResourceAsStream("/contracts/fixtures/$path")!!.readAllBytes().decodeToString()).jsonObject

    private fun newId(prefix: String) = prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(9).also(random::nextBytes))

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.SECONDS)

    /** Re-dates a fixture: `created_at` becomes now and `expires_at` keeps its original distance from it. */
    private fun JsonObject.redated(): JsonObject {
        val created = this["created_at"]?.jsonPrimitive?.content?.let(Instant::parse) ?: return this
        val ttl = this["expires_at"]?.jsonPrimitive?.content?.let { Duration.between(created, Instant.parse(it)) }
        return with("created_at", now().toString()).let { o -> ttl?.let { o.with("expires_at", now().plus(it).toString()) } ?: o }
    }

    private fun JsonObject.with(key: String, value: Any?): JsonObject = JsonObject(toMutableMap().apply {
        put(key, when (value) { null -> JsonNull; is JsonElement -> value; is Boolean -> JsonPrimitive(value); is Number -> JsonPrimitive(value); else -> JsonPrimitive(value.toString()) })
    })

    private fun JsonObject.str(key: String) = this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content


    private fun limit(key: String, max: Int, window: Duration) {
        val d = limiter.hit(key, max, window)
        if (!d.allowed) throw ApiException.limited(ErrorCode.RATE_LIMITED, d)
    }

    // ------------------------------------------------------------------ comparison

    /**
     * Phase 4.4: a comparison worked out by [ComparisonEngine] from readings, not a canned fixture. Providers the
     * phone reads (CR-005) wait for its reading; in development the others are read from [SampleCatalog].
     */
    fun createQuote(
        userId: String,
        category: String,
        selectedProvider: String?,
        objective: String,
        deliveryLabel: String? = null,
        deviceProviders: List<String> = emptyList(),
        eligibleProviders: List<String> = emptyList(),
        lines: List<RequestedLine> = emptyList(),
    ): JsonObject {
        if (!flags.isOn("comparison.enabled")) throw ApiException(ErrorCode.SERVICE_UNAVAILABLE)
        // Audit §5.3: 30 comparisons an hour per person.
        limit("quotes:$userId", 30, Duration.ofHours(1))
        val id = newId("qt")
        val created = now()
        val cart = lines.ifEmpty { SampleCatalog.sampleLines(category) }
        val manual = category == "shopping"
        val readings = LinkedHashMap<String, Reading>()
        for (p in eligibleProviders.distinct()) {
            readings[p] = when {
                manual -> Reading.NotRead("not_checked", "Compare this one yourself in the app.", null)
                p in deviceProviders -> Reading.Waiting("Waiting for prices from your phone", "device")
                else -> SampleCatalog.read(p, cart, created) ?: Reading.NotRead("failed", "${displayName(p)} couldn't be checked.", "server")
            }
        }
        val input = EngineInput(
            quoteId = id, category = category, currency = "INR", objective = objective, selectedProvider = selectedProvider,
            createdAt = created, expiresAt = created.plus(QUOTE_TTL), assumptions = assumptions(category, deliveryLabel), lines = cart,
            readings = readings, providerNames = readings.keys.associateWith(::displayName), manualOnly = manual,
        )
        db.connection.use { c ->
            c.prepareStatement("insert into quotes(quote_id, user_id, created_at, expires_at, device_deadline, state) values (?,?,?,?,?,?::json)").use { ps ->
                ps.setString(1, id); ps.setString(2, userId)
                ps.setTimestamp(3, java.sql.Timestamp.from(created)); ps.setTimestamp(4, java.sql.Timestamp.from(input.expiresAt))
                ps.setTimestamp(5, java.sql.Timestamp.from(created.plus(DEVICE_WINDOW)))
                ps.setString(6, com.smartcart.server.db.StateJson.encodeToString(QuoteRow.serializer(), QuoteRow(input, deviceProviders.toSet())))
                ps.executeUpdate()
            }
        }
        return ComparisonEngine.compute(input, clock.instant())
    }

    private fun displayName(p: String) = ProviderRegistry.find(p)?.displayName ?: p

    /** The sample comparison's assumptions; CR-004: the delivery one names the address the user chose, by label only. */
    private fun assumptions(category: String, deliveryLabel: String?): List<String> {
        val file = when (category) { "food" -> "comparison/food.complete.json"; "travel" -> "comparison/travel.complete.json"; else -> "comparison/grocery.complete.json" }
        return fixture(file)["assumptions"]!!.jsonArray.map { it.jsonPrimitive.content }.map { a ->
            if (deliveryLabel != null && a.startsWith("Delivery to")) "Delivery to your saved address \"$deliveryLabel\"" else a
        }
    }

    /** CR-005: what the phone read for one provider. The engine works out every figure from it. */
    fun submitObservation(userId: String, quoteId: String, obs: PriceObservation): JsonObject {
        val q = quote(userId, quoteId)
        if (!Instant.parse(q.str("expires_at")!!).isAfter(clock.instant())) throw ApiException(ErrorCode.QUOTE_EXPIRED)
        limit("stub:observations:$userId", 30, Duration.ofMinutes(1))
        return withQuote(userId, quoteId) { st ->
            // Only a provider the app said the phone would read, and only once.
            if (obs.provider !in st.device || obs.provider in st.reported) throw ApiException(ErrorCode.CONFLICT)
            val currency = st.input.currency
            val lineIds = st.input.lines.map { it.lineId }.toSet()
            if (obs.offers.any { it.lineId !in lineIds }) throw ApiException.field(ErrorCode.VALIDATION_FAILED, "offers", "invalid_value")
            val amounts = obs.offers.mapNotNull { it.unitPrice } + obs.fees?.named()?.mapNotNull { it.second }.orEmpty()
            if (amounts.any { it.currency != currency }) throw ApiException.field(ErrorCode.VALIDATION_FAILED, "currency", "invalid_value")
            val captured = Instant.parse(obs.capturedAt)
            if (captured.isAfter(clock.instant().plus(CLOCK_SKEW)) || captured.isBefore(st.input.createdAt.minus(CLOCK_SKEW))) {
                throw ApiException.field(ErrorCode.VALIDATION_FAILED, "captured_at", "invalid_value")
            }
            val reading = if (obs.outcome == "read") {
                val named = (obs.fees ?: ObservedFees()).named()
                Reading.Read(
                    capturedAt = captured,
                    offers = obs.offers.map { Offer(it.lineId, it.found, it.name, null, it.unitPrice?.amountMinor, it.inStock) },
                    // A fee the app didn't state is unknown, never zero (surge and discounts simply don't apply).
                    fees = Fees(named.mapNotNull { (k, v) -> v?.let { k to it.amountMinor } }.toMap(), named.filter { (k, v) -> v == null && k !in Fees.OPTIONAL }.map { it.first }.toSet()),
                    etaMinutes = obs.etaMinutes,
                    source = "device",
                    notes = listOf("Prices read on your phone"),
                )
            } else Reading.NotRead("failed", DeviceReadings.notReadNote(obs.notReadReason, displayName(obs.provider)), "device")
            st.reported += obs.provider
            st.input = st.input.copy(readings = LinkedHashMap(st.input.readings).apply { put(obs.provider, reading) })
            ComparisonEngine.compute(st.input, clock.instant())
        } ?: throw ApiException(ErrorCode.CONFLICT)
    }

    /** The quote as it stands now; a provider whose reading hasn't arrived by the deadline counts as not checked. */
    fun quote(userId: String, quoteId: String): JsonObject =
        withQuote(userId, quoteId) { st ->
            val late = st.device - st.reported
            if (late.isNotEmpty() && !clock.instant().isBefore(st.deadline)) {
                st.reported += late
                st.input = st.input.copy(readings = LinkedHashMap(st.input.readings).apply {
                    late.forEach { put(it, Reading.NotRead("failed", "Your phone didn't report prices in time", "device")) }
                })
            }
            ComparisonEngine.compute(st.input, clock.instant())
        } ?: throw ApiException(ErrorCode.NOT_FOUND)

    fun confirmQuote(userId: String, quoteId: String, provider: String, acknowledgedSwitch: Boolean): JsonObject {
        val q = quote(userId, quoteId)
        if (!Instant.parse(q.str("expires_at")!!).isAfter(clock.instant())) throw ApiException(ErrorCode.QUOTE_EXPIRED)
        val offered = q["provider_results"]!!.jsonArray.map { it.jsonObject.str("provider") }
        if (provider !in offered) throw ApiException(ErrorCode.CONFLICT)
        // Switching away from the app the user picked needs an explicit acknowledgement (no pick, no switch).
        val picked = q.str("selected_provider")
        if (picked != null && provider != picked && !acknowledgedSwitch) throw ApiException(ErrorCode.CONFLICT)
        withQuote(userId, quoteId) { it.confirmed = provider; it.confirmedAt = now() }
        return JsonObject(mapOf("quote_id" to JsonPrimitive(quoteId), "confirmed_provider" to JsonPrimitive(provider), "confirmed_at" to JsonPrimitive(now().toString())))
    }

    // ------------------------------------------------------------------ cart tasks (Phase 4.5: CartTasks)

    /** A task on a snapshot the person confirmed for [provider]; the phone runs it if the phone read that provider. */
    fun createTask(userId: String, quoteId: String, provider: String, taskType: String): JsonObject {
        val q = quote(userId, quoteId)
        val st = readQuote(userId, quoteId) ?: throw ApiException(ErrorCode.NOT_FOUND)
        if (st.confirmed != provider) throw ApiException(ErrorCode.CONFLICT)
        val phoneRuns = provider in st.device
        return tasks.create(userId, q, provider, taskType, phoneRuns)
    }

    fun task(userId: String, taskId: String) = tasks.get(userId, taskId)

    fun approve(userId: String, taskId: String, actionIds: List<String>, nonce: String, sessionId: String = "") =
        tasks.approve(userId, sessionId, taskId, actionIds, nonce)

    fun checkpoint(userId: String, taskId: String, checkpointId: String, decision: String) = tasks.checkpoint(userId, taskId, checkpointId, decision)

    fun reportProgress(userId: String, sessionId: String, taskId: String, r: TaskProgressReport) = tasks.report(userId, sessionId, taskId, r)

    fun stop(userId: String, taskId: String, reason: String = "user_cancel") = tasks.stop(userId, taskId, reason)

    // ------------------------------------------------------------------ handoff

    fun handoff(userId: String, taskId: String) = tasks.handoff(userId, taskId)

    fun redeemHandoff(userId: String, token: String, packageName: String?) = tasks.redeem(userId, token, packageName)

    // ------------------------------------------------------------------ history

    // CR-007 (Phase 4.6): real import sessions; orders arrive only as the phone's reviewed, consented batches.
    fun startImport(userId: String, providerKeys: List<String>, fields: List<String> = listOf("order_date", "items", "quantity", "amounts", "status"), uploadMode: String = "device_only") =
        history.start(userId, providerKeys, fields, uploadMode)

    fun importSession(userId: String, sessionId: String) = history.session(userId, sessionId)

    fun historyBatch(userId: String, sessionId: String, b: com.smartcart.server.history.HistoryBatch) = history.batch(userId, sessionId, b)

    /** The person's uploaded orders; until they have any, the sample orders (development). */
    fun orders(userId: String, provider: String?): JsonObject {
        val all = history.uploaded(userId) ?: fixture("history/orders.json")["orders"]!!.jsonArray.map { it.jsonObject }
        val visible = all.filter { o -> "$userId:${o.str("order_id")}" !in deletedOrders && (provider == null || o.str("provider") == provider) }
        return JsonObject(mapOf("orders" to JsonArray(visible), "next_cursor" to JsonNull))
    }

    fun deleteOrder(userId: String, orderId: String) {
        if (history.delete(userId, orderId)) return
        val exists = fixture("history/orders.json")["orders"]!!.jsonArray.any { it.jsonObject.str("order_id") == orderId }
        if (!exists || !deletedOrders.add("$userId:$orderId")) throw ApiException(ErrorCode.NOT_FOUND)
    }

    // ------------------------------------------------------------------ dashboard & recommendations

    // Once a person has synced orders (CR-007), the dashboard and suggestions are worked out from them (D-036);
    // until then, the sample figures (development). Category cards and recent comparisons stay sample data.
    /** Suggestions the person marked not useful (table recommendation_feedback, 5.7). */
    private fun dismissed(userId: String): Set<String> = db.connection.use { c ->
        c.prepareStatement("select recommendation_id from recommendation_feedback where user_id = ? and not useful").use { st ->
            st.setString(1, userId); st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    private fun synced(userId: String): List<OrderInsights.O>? = history.uploaded(userId)?.map(OrderInsights::parse)

    private fun categoryTitles(): (String) -> String {
        val cards = fixture("dashboard/summary.success.json")["categories"]!!.jsonArray.map { it.jsonObject }
        return { c -> cards.firstOrNull { it.str("category") == c }?.str("title") ?: c }
    }

    private fun suggestions(userId: String, orders: List<OrderInsights.O>): List<JsonObject> =
        dismissed(userId).let { gone -> OrderInsights.suggestions(orders, clock.instant()).filter { it.str("recommendation_id") !in gone } }

    fun dashboard(userId: String, month: String?): JsonObject {
        val base = fixture("dashboard/summary.success.json")
        val orders = synced(userId) ?: return base
        val now = clock.instant()
        val currency = base.str("currency")!!
        val months = OrderInsights.availableMonths(orders, now)
        val m = month?.let { runCatching { YearMonth.parse(it) }.getOrNull() }?.takeIf { it in months } ?: months.last()
        val titles = categoryTitles()
        val kpis = OrderInsights.kpis(orders, m, now, currency)
        val previous = m.minusMonths(1).takeIf { it >= months.first() }?.let { OrderInsights.kpis(orders, it, now, currency) }
        val (providerSplit, categorySplit) = OrderInsights.splits(orders, m, currency, titles)
        return base.with("month", m.toString())
            .with("available_months", JsonArray(months.map { JsonPrimitive(it.toString()) }))
            .with("kpis", kpis.json())
            .with("previous_kpis", previous?.json() ?: JsonNull)
            .with("delta_vs_previous", OrderInsights.delta(kpis, previous))
            .with("provider_split", providerSplit)
            .with("category_split", categorySplit)
            .with("freshness", OrderInsights.freshness(history.lastUploaded(userId), now))
            .with("suggestions_preview", JsonArray(suggestions(userId, orders).take(2)))
    }

    fun monthly(userId: String, from: String?, to: String?, provider: String?, category: String?): JsonObject {
        val all = synced(userId) ?: return fixture("dashboard/monthly.json")
        val now = clock.instant()
        val orders = all.filter { (provider == null || it.provider == provider) && (category == null || it.category == category) }
        val lo = from?.let(YearMonth::parse)
        val hi = to?.let(YearMonth::parse)
        val months = OrderInsights.availableMonths(all, now).filter { (lo == null || it >= lo) && (hi == null || it <= hi) }
        val titles = categoryTitles()
        val currency = fixture("dashboard/summary.success.json").str("currency")!!
        return JsonObject(mapOf("currency" to JsonPrimitive(currency), "months" to JsonArray(months.map { OrderInsights.month(orders, it, now, currency, titles) })))
    }

    fun recommendations(userId: String, category: String?): JsonObject {
        val list = fixture("recommendations/list.json")
        val mine = synced(userId)?.let { JsonArray(suggestions(userId, it)) } ?: list["recommendations"]!!.jsonArray
        return list.with("recommendations", JsonArray(mine.filter { category == null || it.jsonObject.str("category") == category }))
    }

    // ------------------------------------------------------------------ export and deletion (5.1)

    /** "Delete my order history": synced orders and import sessions, and what was derived from them. */
    fun eraseHistory(userId: String) {
        history.eraseUser(userId)
        deletedOrders.removeIf { it.startsWith("$userId:") }
        db.connection.use { c -> c.prepareStatement("delete from recommendation_feedback where user_id = ?").use { it.setString(1, userId); it.executeUpdate() } }
    }

    /** Account deletion: everything Phase 4 holds for [userId]. */
    fun eraseAll(userId: String) {
        eraseHistory(userId)
        tasks.eraseUser(userId)
        db.connection.use { c -> c.prepareStatement("delete from quotes where user_id = ?").use { it.setString(1, userId); it.executeUpdate() } }
    }

    /**
     * Retention (data-classification.md): comparison snapshots and the tasks made from them are kept 90 days, as are
     * finished import sessions; handoff links go a day after they expire. Synced orders stay until the person deletes
     * them. Returns how many rows went.
     */
    fun purgeExpired(): Int = db.transaction { c ->
        val now = clock.instant()
        val cutoff = java.sql.Timestamp.from(now.minus(RETENTION))
        listOf(
            "delete from quotes where created_at < ?" to cutoff, // their cart tasks go with them (ON DELETE CASCADE)
            "delete from history_imports where updated_at < ?" to cutoff,
            "delete from handoff_grants where expires_at < ?" to java.sql.Timestamp.from(now.minus(Duration.ofDays(1))),
        ).sumOf { (sql, t) -> c.prepareStatement(sql).use { it.setTimestamp(1, t); it.executeUpdate() } }
    }

    /** The person's synced orders, for their data export. */
    fun exportHistory(userId: String): JsonArray = JsonArray(history.uploaded(userId).orEmpty())

    /** The person's cart tasks, for their data export. */
    fun exportTasks(userId: String): JsonArray = JsonArray(tasks.all(userId))

    fun recommendationFeedback(userId: String, recommendationId: String, useful: Boolean) {
        db.connection.use { c ->
            c.prepareStatement(
                "insert into recommendation_feedback(user_id, recommendation_id, useful, at) values (?,?,?,?) " +
                    "on conflict (user_id, recommendation_id) do update set useful = excluded.useful, at = excluded.at",
            ).use { st ->
                st.setString(1, userId); st.setString(2, recommendationId); st.setBoolean(3, useful); st.setTimestamp(4, java.sql.Timestamp.from(clock.instant()))
                st.executeUpdate()
            }
        }
    }

    private companion object {
        val TERMINAL = setOf("CART_READY", "HANDED_OFF", "CANCELLED", "EXPIRED", "FAILED_SAFE", "BLOCKED_POLICY")

        val QUOTE_TTL: Duration = Duration.ofMinutes(5)

        /** How long comparison snapshots, their tasks and import sessions are kept (data-classification.md). */
        val RETENTION: Duration = Duration.ofDays(90)

        /** CR-005: how long the phone has to report a provider's prices. */
        val DEVICE_WINDOW: Duration = Duration.ofSeconds(120)
        val CLOCK_SKEW: Duration = Duration.ofMinutes(5)

        /** The D-002 transitions the phone may make (a report may also stay in the same state). */
        val DEVICE_MOVES = mapOf(
            "APPROVED" to setOf("RUNNING", "CANCELLED", "BLOCKED_POLICY"),
            "RUNNING" to setOf("CHECKPOINT", "NEEDS_USER_ACTION", "CART_READY", "CANCELLED", "FAILED_SAFE", "BLOCKED_POLICY"),
            "CHECKPOINT" to setOf("RUNNING", "CANCELLED", "FAILED_SAFE"),
            "NEEDS_USER_ACTION" to setOf("RUNNING", "CANCELLED", "FAILED_SAFE", "BLOCKED_POLICY"),
        )
    }
}

