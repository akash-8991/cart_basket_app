package com.smartcart.automation

import com.smartcart.automation.teststore.TestStoreAdapter
import com.smartcart.model.ActionRisk
import com.smartcart.model.ActionType
import com.smartcart.model.Confidence
import com.smartcart.model.ImportFailureReason
import com.smartcart.model.OrderStatus
import com.smartcart.model.PlannedAction
import com.smartcart.model.TaskLimits
import com.smartcart.model.TaskStatus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4.6: reading order history on the phone — only the allowed parts of each order, and nothing changed. */
class HistoryCaptureTest {
    private val adapter = TestStoreAdapter(setOf(FakeVerifier.GOOD_SIGNER))
    private val timing = RunnerTiming(pollMillis = 100, stepWaitMillis = 5_000, foreignPackageGraceMillis = 1_000)
    private fun TestScope.store(scenario: String = "normal") = FakeStore(scenario, { testScheduler.currentTime })
    private fun TestScope.capture(s: FakeStore) = HistoryCapture(s, FakeVerifier(), adapter, now = { testScheduler.currentTime }, timing = timing)

    @Test fun everyOrderIsReadWithOnlyItsAllowedParts() = runTest {
        val s = store()
        val r = capture(s).run() as HistoryCapture.Result.Read
        assertEquals(listOf("TS-1004", "TS-1003", "TS-1002", "TS-1001"), r.orders.map { it.providerOrderId })
        val latest = r.orders.first()
        assertEquals("2026-11-26T13:35:00Z", latest.orderedAt) // 19:05 in India
        assertEquals(OrderStatus.DELIVERED, latest.status)
        assertEquals(2 * 2800L + 8400 + DELIVERY_FEE, latest.totalMinor)
        assertEquals(listOf(ParsedItem("Toned milk 1 L", 2, 5600), ParsedItem("Eggs 12 pack", 1, 8400)), latest.items)
        assertEquals("Home", latest.locationLabel)
        assertEquals(Confidence.HIGH, latest.confidence)
        assertEquals(listOf(OrderStatus.DELIVERED, OrderStatus.REFUNDED, OrderStatus.CANCELLED, OrderStatus.DELIVERED), r.orders.map { it.status })

        // Threat model A-10: the address, phone number and payment line on the same screen are never read.
        val everything = r.orders.toString()
        listOf("MG Road", "Lake View", "+91", "98765", "UPI", "••••", "card", "560001").forEach { assertFalse("\"$it\" was read", it in everything) }
        assertFalse("nothing in the app was changed", s.clicks.any { it.startsWith("Add ") || it.startsWith("Increase ") || "pay" in it.lowercase() })
        assertEquals(listOf("Your orders"), s.clicks)
    }

    @Test fun aSignInWallOrAnUnfamiliarScreenEndsTheRead() = runTest {
        val login = capture(store("history_login")).run() as HistoryCapture.Result.NotRead
        assertEquals(ImportFailureReason.LOGIN_REQUIRED, login.code)
        val redesign = capture(store("history_redesign")).run() as HistoryCapture.Result.NotRead
        assertEquals(ImportFailureReason.UNKNOWN_SCREEN, redesign.code)
        val wrongApp = HistoryCapture(store(), FakeVerifier(signers = setOf("other")), adapter, now = { testScheduler.currentTime }, timing = timing).run() as HistoryCapture.Result.NotRead
        assertEquals(ImportFailureReason.PACKAGE_MISMATCH, wrongApp.code)
    }

    @Test fun aHistoryPlanCanOnlyOpenAndRead() = runTest {
        val sneaky = ExecutablePlan.forHistory("Test Store").let {
            it.copy(actions = it.actions + ExecutableAction(PlannedAction("h9", ActionType.SELECT_ITEM, "Add milk", ActionRisk.MEDIUM), ItemRequest("Toned milk 1 L", 1)))
        }
        val s = store()
        val r = TaskRunner(s, FakeVerifier(), adapter, sneaky, TaskLimits(10, 120, 30), now = { testScheduler.currentTime }, timing = timing)
            .run(sneaky.actions.map { it.action.actionId }.toSet())
        assertEquals(TaskStatus.BLOCKED_POLICY, r.status)
        assertEquals(0, s.launches)
    }
}
