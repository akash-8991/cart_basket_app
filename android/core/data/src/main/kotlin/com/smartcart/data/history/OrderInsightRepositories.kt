package com.smartcart.data.history

import com.smartcart.data.ApiResult
import com.smartcart.data.DashboardRepository
import com.smartcart.data.RecommendationRepository
import com.smartcart.model.Category
import com.smartcart.model.DashboardSummary
import com.smartcart.model.MonthlyMetrics
import com.smartcart.model.Order
import com.smartcart.model.ProviderKey
import com.smartcart.model.Recommendation
import com.smartcart.model.RecommendationList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import java.time.Clock
import java.time.YearMonth
import java.util.concurrent.ConcurrentHashMap

/**
 * Suggestions from the person's own orders once the phone has imported some (Phase 4.6, D-036); until then, [base].
 * "Not useful" hides a suggestion on this phone.
 */
class OrderRecommendationRepository(
    private val base: RecommendationRepository,
    private val history: DeviceHistoryRepository,
    private val clock: Clock = Clock.systemUTC(),
) : RecommendationRepository {
    private val dismissed = ConcurrentHashMap.newKeySet<String>()

    /** The current suggestions, most due first, without those marked not useful; null while there's no imported history. */
    internal suspend fun current(orders: List<Order>? = null): List<Recommendation>? {
        if (!history.hasImportedOrders) return null
        val all = orders ?: (history.orders() as? ApiResult.Success)?.value ?: return null
        return OrderInsights.suggestions(all, clock.instant()).filter { it.recommendationId !in dismissed }
    }

    override suspend fun list(category: Category?): ApiResult<RecommendationList> {
        val fromBase = base.list(category)
        if (!history.hasImportedOrders || fromBase !is ApiResult.Success) return fromBase
        val orders = when (val r = history.orders()) {
            is ApiResult.Failure -> return r
            is ApiResult.Success -> r.value
        }
        val mine = current(orders).orEmpty().filter { category == null || it.category == category }
        return ApiResult.Success(fromBase.value.copy(recommendations = mine))
    }

    override suspend fun feedback(recommendationId: String, useful: Boolean): ApiResult<Unit> {
        if (!history.hasImportedOrders) return base.feedback(recommendationId, useful)
        if (!useful) dismissed += recommendationId
        return ApiResult.Success(Unit)
    }
}

/**
 * The month-on-month dashboard from the person's own orders once the phone has imported some (Phase 4.6, D-036):
 * the same list the orders screen shows, worked out with [OrderInsights]. Category cards and recent comparisons
 * still come from [base]; until there is imported history, everything does.
 */
class OrderDashboardRepository(
    private val base: DashboardRepository,
    private val history: DeviceHistoryRepository,
    private val suggestions: OrderRecommendationRepository,
    private val clock: Clock = Clock.systemUTC(),
) : DashboardRepository {

    override suspend fun summary(month: String?): ApiResult<DashboardSummary> {
        if (!history.hasImportedOrders) return base.summary(month)
        val b = when (val r = base.summary(null)) {
            is ApiResult.Failure -> return r
            is ApiResult.Success -> r.value
        }
        val orders = when (val r = history.orders()) {
            is ApiResult.Failure -> return r
            is ApiResult.Success -> r.value
        }
        val now = clock.instant()
        val months = OrderInsights.availableMonths(orders, now)
        val m = month?.let { runCatching { YearMonth.parse(it) }.getOrNull() }?.takeIf { it in months } ?: months.last()
        val title = { c: Category -> b.categories.firstOrNull { it.category == c }?.title ?: c.key }
        val current = OrderInsights.month(orders, m, now, b.currency, title)
        val previous = m.minusMonths(1).takeIf { it >= months.first() }?.let { OrderInsights.kpis(orders, it, now, b.currency) }
        return ApiResult.Success(
            b.copy(
                month = m.toString(),
                availableMonths = months.map(YearMonth::toString),
                kpis = current.kpis,
                previousKpis = previous,
                deltaVsPrevious = OrderInsights.delta(current.kpis, previous),
                providerSplit = current.providerSplit,
                categorySplit = current.categorySplit,
                freshness = OrderInsights.freshness(history.lastImportedAt, now),
                suggestionsPreview = suggestions.current(orders).orEmpty().take(2),
            ),
        )
    }

    override fun changes(): Flow<Unit> = merge(base.changes(), history.changes.drop(1).map { })

    override suspend fun monthly(from: String, to: String, provider: ProviderKey?, category: Category?): ApiResult<MonthlyMetrics> {
        if (!history.hasImportedOrders) return base.monthly(from, to, provider, category)
        val b = when (val r = base.summary(null)) {
            is ApiResult.Failure -> return r
            is ApiResult.Success -> r.value
        }
        val all = when (val r = history.orders()) {
            is ApiResult.Failure -> return r
            is ApiResult.Success -> r.value
        }
        val orders = all.filter { (provider == null || it.provider == provider) && (category == null || it.category == category) }
        val now = clock.instant()
        val range = runCatching { YearMonth.parse(from)..YearMonth.parse(to) }.getOrNull()
        // The months are the person's whole history, so a filtered provider shows its empty months too.
        val months = OrderInsights.availableMonths(all, now).filter { range == null || it in range }
        val title = { c: Category -> b.categories.firstOrNull { it.category == c }?.title ?: c.key }
        return ApiResult.Success(MonthlyMetrics(b.currency, months.map { OrderInsights.month(orders, it, now, b.currency, title) }))
    }
}
