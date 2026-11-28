package com.smartcart.data.history

import com.smartcart.automation.FakeStore
import com.smartcart.automation.FakeVerifier
import com.smartcart.automation.RunnerTiming
import com.smartcart.automation.teststore.TestStoreAdapter
import com.smartcart.data.ApiResult
import com.smartcart.data.FileFixtureSource
import com.smartcart.data.Fixtures
import com.smartcart.data.device.OnDeviceAutomation
import com.smartcart.data.fake.FakeAccountRepository
import com.smartcart.data.fake.FakeDashboardRepository
import com.smartcart.data.fake.FakeHistoryRepository
import com.smartcart.data.fake.FakeProviderRepository
import com.smartcart.data.fake.FakeRecommendationRepository
import com.smartcart.data.mock.MockConfig
import com.smartcart.data.mock.MockControl
import com.smartcart.model.DashboardSummary
import com.smartcart.model.FreshnessStatus
import com.smartcart.model.ImportField
import com.smartcart.model.ImportStatus
import com.smartcart.model.PrivacyMode
import com.smartcart.model.ProviderKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** D-036: once orders read on the phone are kept, the dashboard and suggestions are worked out from them. */
class OrderInsightRepositoriesTest {
    private val fixtures = Fixtures(FileFixtureSource(File(System.getProperty("fixturesDir"))))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = Clock.fixed(Instant.parse("2026-11-28T06:00:00Z"), ZoneOffset.UTC)
    private val mock = MockControl(MockConfig(latencyMs = 0))
    private val providers = FakeProviderRepository(fixtures, mock)
    private val phone = object : OnDeviceAutomation {
        val store = FakeStore("normal", now = System::currentTimeMillis)
        override fun driver() = store
        override val verifier = FakeVerifier()
        override fun adapterFor(provider: ProviderKey) = if (provider == ProviderKey.BLINKIT) TestStoreAdapter(setOf(FakeVerifier.GOOD_SIGNER)) else null
    }
    private val history = DeviceHistoryRepository(
        FakeHistoryRepository(fixtures, mock, providers, scope), phone, providers, FakeAccountRepository(fixtures, mock), scope,
        timing = RunnerTiming(pollMillis = 5, stepWaitMillis = 2_000, foreignPackageGraceMillis = 100), clock = clock,
    )
    private val baseDashboard = FakeDashboardRepository(fixtures, mock)
    private val baseSuggestions = FakeRecommendationRepository(fixtures, mock)
    private val suggestions = OrderRecommendationRepository(baseSuggestions, history, clock)
    private val dashboard = OrderDashboardRepository(baseDashboard, history, suggestions, clock)

    @After fun tearDown() = scope.cancel()

    private fun <T> ApiResult<T>.ok(): T = (this as ApiResult.Success).value

    private suspend fun importFromTheTestStore() {
        providers.setHistoryConsent(ProviderKey.BLINKIT, true)
        val s = history.start(listOf(ProviderKey.BLINKIT), ImportField.entries.toSet(), PrivacyMode.DEVICE_ONLY).ok()
        withTimeout(10_000) { history.observe(s.sessionId).first { it?.status == ImportStatus.AWAITING_REVIEW } }
        history.confirmReview(s.sessionId, emptySet())
    }

    @Test fun beforeAnyImportTheDashboardIsUnchanged() = runBlocking {
        assertEquals(baseDashboard.summary(null).ok(), dashboard.summary(null).ok())
        assertEquals(baseSuggestions.list(null).ok(), suggestions.list(null).ok())
    }

    @Test fun afterAnImportTheDashboardComesFromTheOrders() = runBlocking {
        importFromTheTestStore()
        val orders = history.orders().ok()
        val s: DashboardSummary = dashboard.summary(null).ok()
        assertEquals("2026-11", s.month)
        assertEquals(listOf("2026-10", "2026-11"), s.availableMonths)
        // The same orders the orders screen lists: the Test Store's for Blinkit, the sample ones for other apps.
        val nov = orders.filter { OrderInsights.counted(it) && it.orderedAt.startsWith("2026-11") }
        assertEquals(nov.size, s.kpis.totalOrders)
        assertEquals(nov.sumOf { it.total.amountMinor }, s.kpis.totalAmount.amountMinor)
        val blinkit = s.providerSplit.single { it.key == "blinkit" }
        assertEquals("delivered TS-1004 and TS-1001; the refunded and cancelled ones don't count", 2, blinkit.orders)
        assertEquals(FreshnessStatus.FRESH, s.freshness.status)
        assertEquals(clock.instant().toString(), s.freshness.lastImportedAt)
        assertEquals("category cards still come from the base", baseDashboard.summary(null).ok().categories, s.categories)
        assertEquals(suggestions.list(null).ok().recommendations.take(2), s.suggestionsPreview)

        val october = dashboard.summary("2026-10").ok()
        assertEquals(2, october.kpis.totalOrders)
        assertEquals(null, october.previousKpis)
        val blinkitOnly = dashboard.monthly("2026-10", "2026-11", ProviderKey.BLINKIT, null).ok()
        assertEquals(listOf(0, 2), blinkitOnly.months.map { it.kpis.totalOrders })
    }

    @Test fun notUsefulHidesASuggestionAndSigningOutForgetsEverything() = runBlocking {
        importFromTheTestStore()
        val list = suggestions.list(null).ok()
        assertTrue(list.recommendations.isNotEmpty())
        assertEquals("the disclaimer stays", baseSuggestions.list(null).ok().disclaimer, list.disclaimer)
        val first = list.recommendations.first().recommendationId
        suggestions.feedback(first, useful = false)
        assertFalse(suggestions.list(null).ok().recommendations.any { it.recommendationId == first })
        assertFalse(dashboard.summary(null).ok().suggestionsPreview.any { it.recommendationId == first })

        history.forget()
        assertEquals(baseDashboard.summary(null).ok(), dashboard.summary(null).ok())
    }
}
