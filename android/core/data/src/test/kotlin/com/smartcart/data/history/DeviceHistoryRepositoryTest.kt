package com.smartcart.data.history

import com.smartcart.automation.FakeStore
import com.smartcart.automation.FakeVerifier
import com.smartcart.automation.RunnerTiming
import com.smartcart.automation.teststore.TestStoreAdapter
import com.smartcart.data.ApiJson
import com.smartcart.data.ApiResult
import com.smartcart.data.FileFixtureSource
import com.smartcart.data.Fixtures
import com.smartcart.data.clientError
import com.smartcart.data.device.OnDeviceAutomation
import com.smartcart.data.fake.FakeAccountRepository
import com.smartcart.data.fake.FakeHistoryRepository
import com.smartcart.data.fake.FakeProviderRepository
import com.smartcart.data.mock.MockConfig
import com.smartcart.data.mock.MockControl
import com.smartcart.model.Category
import com.smartcart.model.ErrorCode
import com.smartcart.model.HistoryBatch
import com.smartcart.model.ImportFailureReason
import com.smartcart.model.ImportField
import com.smartcart.model.ImportOutcome
import com.smartcart.model.ImportRequest
import com.smartcart.model.ImportSession
import com.smartcart.model.ImportStatus
import com.smartcart.model.Money
import com.smartcart.model.Order
import com.smartcart.model.OrderStatus
import com.smartcart.model.PrivacyMode
import com.smartcart.model.ProviderImportProgress
import com.smartcart.model.ProviderImportStatus
import com.smartcart.model.ProviderKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Phase 4.6: order history read on the phone. The JVM Test Store ([FakeStore]) stands in for the real one. Every
 * request the server would receive is encoded exactly as the app sends it and inspected (threat model A-10).
 */
class DeviceHistoryRepositoryTest {
    private val fixtures = Fixtures(FileFixtureSource(File(System.getProperty("fixturesDir"))))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timing = RunnerTiming(pollMillis = 5, stepWaitMillis = 2_000, foreignPackageGraceMillis = 100)

    @After fun tearDown() = scope.cancel()

    private class Phone(val store: FakeStore) : OnDeviceAutomation {
        override fun driver() = store
        override val verifier = FakeVerifier()
        override fun adapterFor(provider: ProviderKey) =
            if (provider == ProviderKey.BLINKIT) TestStoreAdapter(setOf(FakeVerifier.GOOD_SIGNER)) else null
    }

    /** Records every request body as the app would send it, and keeps what was uploaded like the server does. */
    private class RecordingServer(var uploadAllowed: Boolean = true) : HistoryServer {
        val bodies = mutableListOf<String>()
        val batches = mutableListOf<HistoryBatch>()
        var mode = PrivacyMode.DEVICE_ONLY
        val salt = "test-salt-123"
        val stored = mutableListOf<Order>()
        val deleted = mutableListOf<String>()

        private fun session(id: String) = ImportSession(id, ImportStatus.RUNNING, mode, listOf(ProviderImportProgress(ProviderKey.BLINKIT, ProviderImportStatus.PENDING, 0)), dedupSalt = salt.takeIf { mode == PrivacyMode.NORMALIZED_UPLOAD })

        override suspend fun start(request: ImportRequest): ApiResult<ImportSession> {
            bodies += ApiJson.lenient.encodeToString(ImportRequest.serializer(), request)
            mode = request.uploadMode
            return ApiResult.Success(session("imp_server"))
        }

        override suspend fun batch(sessionId: String, batch: HistoryBatch): ApiResult<ImportSession> {
            bodies += ApiJson.lenient.encodeToString(HistoryBatch.serializer(), batch)
            if (batch.batchSeq != batches.size + 1) return clientError(ErrorCode.CONFLICT, "out of order")
            if (batch.orders.isNotEmpty()) {
                if (mode != PrivacyMode.NORMALIZED_UPLOAD || !batch.reviewed) return clientError(ErrorCode.CONFLICT, "not allowed")
                if (!uploadAllowed) return clientError(ErrorCode.POLICY_BLOCKED, "upload is off")
                batch.orders.forEachIndexed { i, o -> stored += Order("ord_${stored.size + i}", batch.provider, Category.GROCERY, o.orderedAt!!, o.status ?: OrderStatus.UNKNOWN, o.total!!, emptyList(), extractionConfidence = o.extractionConfidence) }
            }
            batches += batch
            return ApiResult.Success(session(sessionId))
        }

        override suspend fun orders(): ApiResult<List<Order>> = ApiResult.Success(stored.toList())
        override suspend fun deleteOrder(orderId: String): ApiResult<Unit> { deleted += orderId; stored.removeAll { it.orderId == orderId }; return ApiResult.Success(Unit) }
    }

    private class Env(val store: FakeStore, val history: DeviceHistoryRepository, val providers: FakeProviderRepository, val server: RecordingServer?)

    private fun env(scenario: String = "normal", server: RecordingServer? = RecordingServer()): Env = runBlocking {
        val mock = MockControl(MockConfig(latencyMs = 0))
        val providers = FakeProviderRepository(fixtures, mock)
        val account = FakeAccountRepository(fixtures, mock)
        ProviderKey.entries.forEach { providers.setHistoryConsent(it, true) }
        val store = FakeStore(scenario, now = System::currentTimeMillis)
        val base = FakeHistoryRepository(fixtures, mock, providers, scope)
        Env(store, DeviceHistoryRepository(base, Phone(store), providers, account, scope, server = server, timing = timing), providers, server)
    }

    private suspend fun Env.start(mode: PrivacyMode, fields: Set<ImportField> = ImportField.entries.toSet(), vararg p: ProviderKey = arrayOf(ProviderKey.BLINKIT)): ImportSession =
        (history.start(p.toList(), fields, mode) as ApiResult.Success).value

    private suspend fun Env.until(id: String, what: (ImportSession) -> Boolean): ImportSession =
        withTimeout(10_000) { history.observe(id).first { it != null && what(it) }!! }

    /** Nothing on the order screen beyond the allowed parts may ever be sent (A-10). */
    private fun RecordingServer.assertNothingPersonal() {
        val all = bodies.joinToString("\n")
        listOf("MG Road", "Lake View", "+91", "98765", "UPI", "••••", "560001", "TS-100").forEach { assertFalse("\"$it\" reached the server:\n$all", it in all) }
    }

    @Test fun aDeviceOnlyImportKeepsOrdersOnThePhoneAndSendsCountsOnly() = runBlocking {
        val e = env()
        val s = e.start(PrivacyMode.DEVICE_ONLY)
        val review = e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        assertEquals(4, review.providers.single().ordersFound)
        assertEquals(ProviderImportStatus.COMPLETED, review.providers.single().status)
        assertEquals(4, review.reviewSample.size)
        assertTrue("the provider's order IDs stay out of what's shown and kept", review.reviewSample.all { it.orderId.startsWith("loc_") })
        assertEquals(listOf("Your orders"), e.store.clicks)

        val dropped = review.reviewSample.first { it.status == OrderStatus.CANCELLED }.orderId
        val done = (e.history.confirmReview(s.sessionId, setOf(dropped)) as ApiResult.Success).value
        assertEquals(ImportStatus.COMPLETED, done.status)

        val orders = (e.history.orders() as ApiResult.Success).value
        val blinkit = orders.filter { it.provider == ProviderKey.BLINKIT }
        assertEquals("what was read and kept replaces the sample orders for that app", 3, blinkit.size)
        assertTrue(blinkit.all { it.orderId.startsWith("loc_") })
        assertTrue("other apps are unchanged", orders.any { it.provider != ProviderKey.BLINKIT })
        val latest = blinkit.first()
        assertEquals("2026-11-26T13:35:00Z", latest.orderedAt)
        assertEquals(Money(2 * 2800L + 8400 + 500, "INR"), latest.total)
        assertEquals("Home", latest.locationLabel)

        val server = e.server!!
        assertTrue("device-only: no batch ever carries orders", server.batches.all { it.orders.isEmpty() })
        assertEquals(ImportOutcome.COMPLETED, server.batches.last().importOutcome)
        assertEquals(3, server.batches.last().ordersFound)
        server.assertNothingPersonal()
        assertFalse("not even item names in device-only mode", server.bodies.any { "Toned milk" in it })
    }

    @Test fun aSyncImportSendsOnlyTheChosenFieldsAndOnlyAfterReview() = runBlocking {
        val e = env()
        val fields = setOf(ImportField.ORDER_DATE, ImportField.AMOUNTS, ImportField.ITEMS, ImportField.QUANTITY)
        val s = e.start(PrivacyMode.NORMALIZED_UPLOAD, fields)
        val review = e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        val server = e.server!!
        assertTrue("nothing goes up before the person has reviewed it", server.batches.all { it.orders.isEmpty() && !it.reviewed })
        assertTrue("a status that wasn't chosen isn't kept either", review.reviewSample.all { it.status == OrderStatus.UNKNOWN && it.locationLabel == null })

        val dropped = review.reviewSample.last().orderId
        e.history.confirmReview(s.sessionId, setOf(dropped))
        val upload = server.batches.last()
        assertTrue(upload.reviewed)
        assertEquals(ImportOutcome.COMPLETED, upload.importOutcome)
        assertEquals("the order the person left out isn't sent", 3, upload.orders.size)

        val body = ApiJson.lenient.parseToJsonElement(server.bodies.last()).jsonObject
        body["orders"]!!.jsonArray.forEach { o ->
            assertEquals(setOf("source_ref", "ordered_at", "total", "items", "extraction_confidence"), o.jsonObject.keys)
        }
        val ref = MessageDigest.getInstance("SHA-256").digest("${server.salt}blinkit:TS-1004".toByteArray()).joinToString("") { "%02x".format(it) }
        assertTrue("duplicates are matched by a salted hash of the order ID", upload.orders.any { it.sourceRef == ref })
        server.assertNothingPersonal()
        assertFalse(server.bodies.any { "DELIVERED" in it || "Home" in it || "Work" in it })

        // Deleting a synced order on the phone deletes the copy in the person's account too.
        val local = (e.history.orders(ProviderKey.BLINKIT) as ApiResult.Success).value
        assertEquals(3, local.size)
        e.history.deleteOrder(local.first().orderId)
        assertEquals(1, server.deleted.size)
        assertEquals(2, server.stored.size)
        assertEquals(2, (e.history.orders(ProviderKey.BLINKIT) as ApiResult.Success).value.size)
    }

    @Test fun withUploadSwitchedOffOrdersAreStillSavedOnThePhone() = runBlocking {
        val e = env(server = RecordingServer(uploadAllowed = false))
        val s = e.start(PrivacyMode.NORMALIZED_UPLOAD)
        e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        val done = (e.history.confirmReview(s.sessionId, emptySet()) as ApiResult.Success).value
        assertTrue(done.providers.single().message!!.contains("switched off"))
        assertEquals(4, (e.history.orders(ProviderKey.BLINKIT) as ApiResult.Success).value.size)
        val server = e.server!!
        assertTrue(server.stored.isEmpty())
        assertEquals("the import still ends on the server, with counts only", ImportOutcome.COMPLETED, server.batches.last().importOutcome)
        assertTrue(server.batches.last().orders.isEmpty())
    }

    @Test fun aSignInWallEndsTheReadForThatApp() = runBlocking {
        val e = env("history_login")
        val s = e.start(PrivacyMode.DEVICE_ONLY)
        val review = e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        val p = review.providers.single()
        assertEquals(ProviderImportStatus.FAILED, p.status)
        assertTrue(p.message!!.contains("sign in"))
        assertTrue(review.reviewSample.isEmpty())
        assertEquals(ImportFailureReason.LOGIN_REQUIRED, e.server!!.batches.single().failureReason)
        e.history.confirmReview(s.sessionId, emptySet())
        assertEquals(ImportOutcome.COMPLETED, e.server.batches.last().importOutcome)
    }

    @Test fun appsWithoutAnAdapterAreSkippedNotMadeUp() = runBlocking {
        val e = env(server = null)
        val s = e.start(PrivacyMode.DEVICE_ONLY, ImportField.entries.toSet(), ProviderKey.BLINKIT, ProviderKey.ZEPTO)
        val review = e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        val zepto = review.providers.single { it.provider == ProviderKey.ZEPTO }
        assertEquals(ProviderImportStatus.SKIPPED, zepto.status)
        assertEquals(0, zepto.ordersFound)
        assertTrue(review.reviewSample.all { it.provider == ProviderKey.BLINKIT })

        // Without any bound app, the import isn't run on the phone at all.
        val other = e.start(PrivacyMode.DEVICE_ONLY, ImportField.entries.toSet(), ProviderKey.ZEPTO)
        assertFalse(other.sessionId == s.sessionId)
        assertEquals(1, e.store.clicks.size)
    }

    @Test fun cancellingKeepsNothingAndTellsTheServer() = runBlocking {
        val e = env()
        val s = e.start(PrivacyMode.NORMALIZED_UPLOAD)
        e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        e.history.cancel(s.sessionId)
        assertEquals(ImportStatus.CANCELLED, e.history.observe(s.sessionId).first()!!.status)
        assertEquals(ImportOutcome.CANCELLED, e.server!!.batches.last().importOutcome)
        assertTrue(e.server.batches.all { it.orders.isEmpty() })
        assertTrue("nothing from the cancelled import is kept", (e.history.orders(ProviderKey.BLINKIT) as ApiResult.Success).value.none { it.orderId.startsWith("loc_") })
        assertTrue(e.history.confirmReview(s.sessionId, emptySet()) is ApiResult.Failure)
    }

    @Test fun fieldsLeftOutAreNeverKeptOnThePhoneEither() = runBlocking {
        val e = env(server = null)
        val s = e.start(PrivacyMode.DEVICE_ONLY, setOf(ImportField.ORDER_DATE, ImportField.AMOUNTS))
        val review = e.until(s.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        assertTrue(review.reviewSample.all { it.items.isEmpty() && it.locationLabel == null && it.status == OrderStatus.UNKNOWN })

        val e2 = env(server = null)
        val s2 = e2.start(PrivacyMode.DEVICE_ONLY, setOf(ImportField.ITEMS, ImportField.QUANTITY))
        val r2 = e2.until(s2.sessionId) { it.status == ImportStatus.AWAITING_REVIEW }
        assertTrue("an order needs its date and total to be kept", r2.reviewSample.isEmpty())
        assertTrue(r2.providers.single().message!!.contains("date and amounts"))
        assertNull(r2.dedupSalt)
    }
}
