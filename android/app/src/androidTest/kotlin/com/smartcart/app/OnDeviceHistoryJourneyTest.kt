package com.smartcart.app

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smartcart.automation.teststore.TestStoreAdapter
import com.smartcart.data.ApiResult
import com.smartcart.data.mock.DashboardScenario
import com.smartcart.data.mock.MockConfig
import com.smartcart.model.ProviderKey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 4.6 on a real Android: connect history → the accessibility service opens SmartCart Test Store (standing in
 * for Blinkit) and reads its order list → review in SmartCart → save on this phone → the orders list. The
 * address, phone number and payment line on the store's order screen are never read (threat model A-10).
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceHistoryJourneyTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var scenario: ActivityScenario<MainActivity>
    private val c get() = Device.app.container

    private fun s(id: Int, vararg args: Any) = Device.str(id, *args)

    @Before fun setUp() {
        Device.grantNotifications()
        // An empty dashboard offers "Connect order history", as it does for a new account.
        Device.resetApp(MockConfig(latencyMs = 150, dashboard = DashboardScenario.EMPTY))
        Automation.turnOn()
        Automation.scenario("normal")
        c.testStore!!.enabled.value = true
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun tearDown() {
        c.testStore?.enabled?.value = false
        Automation.turnOff()
        scenario.close()
    }

    private fun testStoreShows(viewId: String): Boolean =
        Device.ui.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("${TestStoreAdapter.PACKAGE}:id/$viewId")?.isNotEmpty() == true

    /** Lists are lazy: at large font sizes an item below the fold isn't there until scrolled to. */
    private fun scrollTo(text: String) {
        compose.waitFor(hasScrollToNodeAction())
        compose.waitUntil(20_000) { runCatching { compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true)) }.isSuccess }
    }

    @Test fun historyIsReadInTheTestStoreReviewedAndKeptOnThisPhone() = screenshotOnFailure("ondevice-history") {
        compose.registerToHome()
        compose.waitForText(s(R.string.home_connect_history))
        compose.clickable(s(R.string.home_connect_history)).performScrollTo().performClick()

        // S-HIST-01: Blinkit (read in the Test Store in this build), the default fields, kept on this phone.
        compose.waitForText(s(R.string.hist_connect_title))
        scrollTo("Blinkit · ")
        compose.onNode(hasText("Blinkit · ", substring = true) and hasClickAction()).performScrollTo().performClick()
        Device.screenshot("history-01-connect")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(s(R.string.hist_allow_import)))
        compose.clickable(s(R.string.hist_allow_import)).performClick()

        // S-HIST-03: back in SmartCart with what was read in the store.
        compose.waitForText(s(R.string.hist_review_title), timeoutMs = 90_000)
        scrollTo(s(R.string.order_item, "Eggs 12 pack", 1))
        compose.waitForIdle()
        Device.screenshot("history-02-review")
        assertFalse("SmartCart is in front again", testStoreShows("orders_title"))
        listOf("MG Road", "98765", "UPI", "Home").forEach { t ->
            assertTrue("\"$t\" isn't shown or kept", compose.onAllNodes(hasText(t, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
        val save = Device.context.resources.getQuantityString(R.plurals.hist_save_device, 4, 4)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(save))
        compose.clickable(save).performClick()

        // Kept on this phone, with the provider's own order IDs left behind.
        compose.waitForText(s(R.string.home_what_do_you_need))
        val kept = runBlocking { (c.history.orders(ProviderKey.BLINKIT) as ApiResult.Success).value }
        assertEquals(4, kept.size)
        assertTrue(kept.all { it.orderId.startsWith("loc_") && it.locationLabel == null })

        // S-HOME-01 (D-036): the dashboard is now worked out from these orders, and home shows it without a restart.
        val summary = runBlocking { (c.dashboard.summary() as ApiResult.Success).value }
        assertEquals(com.smartcart.model.FreshnessStatus.FRESH, summary.freshness.status)
        scrollTo("Up to date")
        // The KPI tile is one merged node: "Total orders", then the figure.
        val tile = hasText(s(R.string.kpi_total_orders)) and hasText(summary.kpis.totalOrders.toString())
        compose.waitUntil(20_000) { compose.onAllNodes(tile).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        Device.screenshot("history-03-home")

        // S-HIST-04, via Settings → Privacy: the orders that were read.
        compose.onNode(hasContentDescription(s(R.string.home_cd_settings))).performClick()
        compose.clickable(s(R.string.set_privacy)).performScrollTo().performClick()
        scrollTo(s(R.string.privacy_view_orders))
        compose.clickable(s(R.string.privacy_view_orders)).performScrollTo().performClick()
        compose.waitForText(s(R.string.orders_title))
        scrollTo(s(R.string.order_item, "Toned milk 1 L", 2))
        Device.screenshot("history-04-orders")
    }
}
