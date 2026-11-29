package com.smartcart.data.http

import com.smartcart.data.ApiResult
import com.smartcart.model.AccountState
import com.smartcart.model.Category
import com.smartcart.model.DeviceInfo
import com.smartcart.model.ErrorCode
import com.smartcart.model.NextStep
import com.smartcart.model.ProviderKey
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/**
 * The real HTTP repositories against a running backend (Phase 3.7). Skipped unless one is given:
 *   ./gradlew :core:data:test -PbackendUrl=http://127.0.0.1:8080
 * (tools/backend-integration.sh starts a fresh backend and does this.)
 * Every test signs up from 127.0.0.1, and the server allows 10 sign-ups an hour per IP (D-043), refused ones
 * included: keep to 10 sign-up calls in all, or add checks to an existing test.
 */
class BackendIntegrationTest {
    private val url: String? = System.getProperty("backendUrl")
    private lateinit var api: ApiClient
    private lateinit var store: MemoryTokenStore
    private lateinit var auth: HttpAuthRepository
    private lateinit var account: HttpAccountRepository
    private lateinit var providers: HttpProviderRepository
    private lateinit var chat: HttpChatRepository
    private val userId = "it" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val password = "correct horse battery"
    private companion object { const val NAME = "Integration Tester" }

    @Before fun setUp() {
        assumeTrue("no backendUrl given; backend integration skipped", url != null)
        api = ApiClient(url!!)
        store = MemoryTokenStore()
        auth = HttpAuthRepository(api, store) { DeviceInfo(deviceId = "it-device-$userId", appVersion = "1.0.0", osVersion = "15") }
        account = HttpAccountRepository(api, auth)
        providers = HttpProviderRepository(api, account) { it == ProviderKey.BLINKIT }
        chat = HttpChatRepository(api, providers)
    }

    private fun <T> ApiResult<T>.ok(): T = (this as? ApiResult.Success)?.value ?: error("expected success, got $this")

    @Test fun registerProfileConsentProvidersAndSessions() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        assertEquals(AccountState.SignedIn(userId), auth.state.value)
        assertEquals(NAME, account.profile().ok().fullName)
        assertEquals(userId, account.profile().ok().userId)
        assertFalse(account.consents().ok().single { it.key == "ai_processing" }.granted)
        assertTrue(account.setConsent("ai_processing", true).ok().granted)

        val list = providers.refresh().ok()
        assertEquals(11, list.size)
        assertEquals(true, list.single { it.key == ProviderKey.BLINKIT }.installed)
        providers.setAutomationConsent(ProviderKey.BLINKIT, true).ok()
        assertTrue(providers.providers.value.single { it.key == ProviderKey.BLINKIT }.consent.automation)
        assertEquals(1, auth.sessions().ok().size)
    }

    @Test fun groceryChatClarifiesThenBuildsACart() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        account.setConsent("ai_processing", true).ok()
        val session = chat.createSession(Category.GROCERY).ok()
        val first = chat.send(session.sessionId, Category.GROCERY, "Milk, brown bread, eggs and bananas").ok()
        assertEquals(NextStep.CLARIFY, first.nextStep)
        val option = first.clarification!!.options.first { it.label == "Toned milk 1 L" }
        val cart = chat.send(session.sessionId, Category.GROCERY, option.label, first.clarification!!.clarificationId to option.optionId).ok()
        assertEquals(NextStep.COMPARE, cart.nextStep)
        assertEquals(listOf("Toned milk", "Brown bread", "Eggs", "Bananas"), cart.cartDraft!!.lines.map { it.name })
        assertTrue(chat.sessions().ok().any { it.sessionId == session.sessionId })
    }

    @Test fun aRememberedDeviceResumesAndRefreshRotates() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        val first = store.stored!!.refreshToken
        val again = HttpAuthRepository(api, store) { DeviceInfo(deviceId = "it-device-$userId", appVersion = "1.0.0") }
        assertEquals(AccountState.Remembered(userId), again.state.value)
        again.resume().ok()
        assertTrue(store.stored!!.refreshToken != first)
        assertEquals(userId, HttpAccountRepository(api, again).profile().ok().userId)
    }

    @Test fun logoutEndsTheSessionOnTheServer() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        val token = auth.accessToken
        auth.logout()
        val stale = ApiClient(url!!).apply { tokens = object : SessionTokens { override val accessToken = token; override suspend fun refresh() = false } }
        val r = stale.call("GET", "/v1/me", com.smartcart.model.Profile.serializer())
        assertEquals(ErrorCode.SESSION_EXPIRED, (r as ApiResult.Failure).error.code)
    }

    @Test fun wrongPasswordAndValidationErrorsComeBackAsContractErrors() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        auth.logout()
        assertEquals(ErrorCode.INVALID_CREDENTIALS, (auth.login(userId, "not the password", true) as ApiResult.Failure).error.code)
    }

    // ---------------------------------------------------------------- CR-008: no email

    @Test fun recoveryByNameAndEmailSignsInTheNewDeviceTellsTheOldOneWhyAndTheExportIsSavedInTheApp() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        val otherApi = ApiClient(url!!)
        val other = HttpAuthRepository(otherApi, MemoryTokenStore()) { DeviceInfo(deviceId = "it-new-$userId", appVersion = "1.0.0") }
        assertEquals(ErrorCode.INVALID_CREDENTIALS, (other.recover("Someone Else", "$userId@example.com") as ApiResult.Failure).error.code)
        val found = other.recover("  integration   TESTER ", "$userId@EXAMPLE.com").ok()
        assertEquals(listOf(userId), found.map { it.userId })
        // A weak password is a contract error and doesn't spend the token.
        assertEquals(ErrorCode.WEAK_PASSWORD, (other.setPasswordWithRecovery(found.single().recoveryToken, "1234567890") as ApiResult.Failure).error.code)
        other.setPasswordWithRecovery(found.single().recoveryToken, "a whole new passphrase").ok()
        assertEquals(AccountState.SignedIn(userId), other.state.value)

        assertFalse("the old device's session was revoked", auth.refresh())
        assertEquals(AccountState.SignedOut, auth.state.value)
        assertEquals(com.smartcart.model.SignOutReason.PASSWORD_CHANGED_ELSEWHERE, auth.signOutReason.value)
        assertEquals(ErrorCode.INVALID_CREDENTIALS, (other.setPasswordWithRecovery(found.single().recoveryToken, "yet another passphrase") as ApiResult.Failure).error.code)

        // The export is downloaded in the app (in this test, not its own: see the class note on the sign-up limit).
        val mine = HttpAccountRepository(otherApi, other)
        val requestId = mine.export("a whole new passphrase").ok().requestId
        assertEquals(requestId, mine.pendingExport.value)
        val ready = withTimeout(60_000) {
            var x = mine.exportStatus(requestId).ok()
            while (x.status != com.smartcart.model.ExportStatus.READY) { kotlinx.coroutines.delay(500); x = mine.exportStatus(requestId).ok() }
            x
        }
        val profile = ready.export!!["profile"] as kotlinx.serialization.json.JsonObject
        assertEquals("\"$userId\"", profile["user_id"].toString())
        assertEquals("\"$NAME\"", profile["full_name"].toString())
    }

    // ---------------------------------------------------------------- Phase 4.4: the server's comparison engine

    private val cart = listOf(
        com.smartcart.model.CartLine("l1", "Toned milk", 2, "1 L"), com.smartcart.model.CartLine("l2", "Brown bread", 1, "400 g"),
        com.smartcart.model.CartLine("l3", "Eggs", 1, "12 pack"), com.smartcart.model.CartLine("l4", "Bananas", 1, "6 pcs"),
    )
    private val grocers = listOf(ProviderKey.BLINKIT, ProviderKey.BIGBASKET, ProviderKey.SWIGGY_INSTAMART)
    private fun request() = com.smartcart.model.QuoteRequest(Category.GROCERY, cart, null, grocers, ProviderKey.BIGBASKET, com.smartcart.model.Objective.LOWEST_TOTAL, deliveryLabel = "Home")
    private fun com.smartcart.model.ComparisonQuote.of(p: ProviderKey) = providerResults.single { it.provider == p }

    @Test fun theServerWorksOutTheComparison() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        val comparisons = HttpComparisonRepository(api, pollMillis = 200)
        val id = comparisons.create(request()).ok()
        val q = withTimeout(20_000) { comparisons.observe(id).toList() }.last().ok()
        assertEquals(com.smartcart.model.ComparisonStatus.COMPLETE, q.status)
        assertEquals(ProviderKey.BLINKIT, q.recommendation.provider)
        assertEquals(com.smartcart.model.RecommendationLabel.CHEAPEST, q.badgeLabel)
        assertEquals(22900L, q.of(ProviderKey.BLINKIT).totalEstimate!!.amountMinor)
        assertTrue(q.assumptions.contains("Delivery to your saved address \"Home\""))
        assertEquals(ProviderKey.BLINKIT, comparisons.confirm(id, ProviderKey.BLINKIT, acknowledgedSwitch = true).ok().confirmedProvider)
    }

    @Test fun thePhonesReadingChangesTheServersQuote() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        providers.refresh().ok()
        providers.setAutomationConsent(ProviderKey.BLINKIT, true).ok()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val store = com.smartcart.automation.FakeStore("normal", System::currentTimeMillis)
        val phone = object : com.smartcart.data.device.OnDeviceAutomation {
            override fun driver() = store
            override val verifier = com.smartcart.automation.FakeVerifier()
            override fun adapterFor(provider: ProviderKey) =
                if (provider == ProviderKey.BLINKIT) com.smartcart.automation.teststore.TestStoreAdapter(setOf(com.smartcart.automation.FakeVerifier.GOOD_SIGNER)) else null
        }
        val comparisons = com.smartcart.data.device.DeviceComparisonRepository(
            HttpComparisonRepository(api, pollMillis = 200), phone, providers, account, scope,
            timing = com.smartcart.automation.RunnerTiming(pollMillis = 5, stepWaitMillis = 400, foreignPackageGraceMillis = 100),
        )
        val id = comparisons.create(request()).ok()
        val q = withTimeout(30_000) { comparisons.observe(id).toList() }.last().ok()
        val blinkit = q.of(ProviderKey.BLINKIT)
        assertEquals(com.smartcart.model.ResultSource.DEVICE, blinkit.source)
        assertEquals("₹233 read in the Test Store plus its ₹5 delivery fee", 23300L + 500L, blinkit.totalEstimate!!.amountMinor)
        assertEquals(com.smartcart.model.ResultSource.SERVER, q.of(ProviderKey.BIGBASKET).source)
        assertEquals(ProviderKey.BLINKIT, q.recommendation.provider)
        assertEquals("₹264 at BigBasket (the person's pick) minus ₹238", 2600L, q.recommendation.savingsVsSelected!!.amountMinor)
        scope.cancel()
    }

    // ---------------------------------------------------------------- Phase 4.5: tasks on the server

    @Test fun aTaskTheServerRunsGoesFromApprovalToAHandoffLink() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        providers.refresh().ok()
        providers.setAutomationConsent(ProviderKey.BLINKIT, true).ok()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val comparisons = HttpComparisonRepository(api, pollMillis = 200)
        val tasks = HttpCartTaskRepository(api, comparisons, scope, pollMillis = 200)
        val id = comparisons.create(request()).ok()
        withTimeout(20_000) { comparisons.observe(id).toList() }
        comparisons.confirm(id, ProviderKey.BLINKIT, acknowledgedSwitch = true).ok()
        val t = tasks.create(id, ProviderKey.BLINKIT).ok()
        assertEquals(com.smartcart.model.TaskStatus.AWAITING_APPROVAL, t.status)
        assertTrue("the server issued the single-use nonce", t.approvalNonce != null)
        tasks.approve(t.taskId, t.plannedActions.map { it.actionId }).ok()
        val ready = withTimeout(20_000) { tasks.observe(t.taskId).first { it?.status == com.smartcart.model.TaskStatus.CART_READY } }!!
        assertTrue(ready.cart!!.verified)
        val h = tasks.createHandoff(t.taskId).ok()
        assertTrue(Regex("^smartcart://handoff/[A-Za-z0-9_-]{16,128}$").matches(h.handoffUrl) && t.taskId !in h.handoffUrl)
        // CR-006: the link hands the cart off when it is used, once.
        assertEquals(com.smartcart.model.TaskStatus.CART_READY, tasks.getTask(t.taskId).ok().status)
        val token = h.handoffUrl.substringAfterLast('/')
        assertEquals(t.taskId, tasks.redeemHandoff(token).ok().taskId)
        assertEquals(com.smartcart.model.TaskStatus.HANDED_OFF, withTimeout(10_000) { tasks.observe(t.taskId).first { it?.status == com.smartcart.model.TaskStatus.HANDED_OFF } }!!.status)
        assertEquals(ErrorCode.NOT_FOUND, (tasks.redeemHandoff(token) as ApiResult.Failure).error.code)
        scope.cancel()
    }

    @Test fun aTaskThePhoneRunsIsReportedToTheServerWhichChecksTheCart() = runBlocking {
        auth.register(userId, NAME, "$userId@example.com", password).ok()
        providers.refresh().ok()
        providers.setAutomationConsent(ProviderKey.BLINKIT, true).ok()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val store = com.smartcart.automation.FakeStore("normal", System::currentTimeMillis)
        val phone = object : com.smartcart.data.device.OnDeviceAutomation {
            override fun driver() = store
            override val verifier = com.smartcart.automation.FakeVerifier()
            override fun adapterFor(provider: ProviderKey) =
                if (provider == ProviderKey.BLINKIT) com.smartcart.automation.teststore.TestStoreAdapter(setOf(com.smartcart.automation.FakeVerifier.GOOD_SIGNER)) else null
        }
        val timing = com.smartcart.automation.RunnerTiming(pollMillis = 5, stepWaitMillis = 400, foreignPackageGraceMillis = 100)
        val comparisons = com.smartcart.data.device.DeviceComparisonRepository(HttpComparisonRepository(api, pollMillis = 200), phone, providers, account, scope, timing = timing)
        val server = HttpCartTaskRepository(api, comparisons, scope)
        val tasks = com.smartcart.data.device.DeviceCartTaskRepository(phone, comparisons, providers, account, scope, timing = timing, server = server, retryMillis = 200)
        val id = comparisons.create(request()).ok()
        withTimeout(30_000) { comparisons.observe(id).toList() }
        comparisons.confirm(id, ProviderKey.BLINKIT, acknowledgedSwitch = true).ok()
        val t = tasks.create(id, ProviderKey.BLINKIT).ok()
        tasks.approve(t.taskId, t.plannedActions.map { it.actionId }).ok()
        val done = withTimeout(30_000) { tasks.observe(t.taskId).first { it != null && (it.status.isTerminal || it.cart?.verified == true) } }!!
        assertEquals(done.events.joinToString("\n") { it.description }, com.smartcart.model.TaskStatus.CART_READY, done.status)
        // The server's own record agrees: it took every report and checked the cart against the approved plan.
        // Reports are sent as the phone goes; wait for the last one to land.
        val onServer = withTimeout(15_000) {
            var got = server.getTask(t.taskId).ok()
            while (got.status != com.smartcart.model.TaskStatus.CART_READY) { kotlinx.coroutines.delay(200); got = server.getTask(t.taskId).ok() }
            got
        }
        assertTrue(onServer.cart!!.verified)
        assertEquals(done.events.map { it.seq }, onServer.events.map { it.seq })
        assertTrue(tasks.createHandoff(t.taskId).ok().handoffUrl.startsWith("smartcart://handoff/"))
        scope.cancel()
    }
}
