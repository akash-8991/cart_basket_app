package com.smartcart.data.history

import com.smartcart.automation.HistoryCapture
import com.smartcart.automation.ParsedOrder
import com.smartcart.automation.RunnerTiming
import com.smartcart.data.AccountRepository
import com.smartcart.data.ApiResult
import com.smartcart.data.HistoryRepository
import com.smartcart.data.ProviderRepository
import com.smartcart.data.clientError
import com.smartcart.data.device.DeviceReports
import com.smartcart.data.device.OnDeviceAutomation
import com.smartcart.model.AdapterRef
import com.smartcart.model.Confidence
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
import com.smartcart.model.OrderItem
import com.smartcart.model.OrderStatus
import com.smartcart.model.PrivacyMode
import com.smartcart.model.ProviderImportProgress
import com.smartcart.model.ProviderImportStatus
import com.smartcart.model.ProviderKey
import com.smartcart.model.ProviderStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** CR-007: what an import the phone runs needs from the server. */
interface HistoryServer {
    suspend fun start(request: ImportRequest): ApiResult<ImportSession>
    suspend fun batch(sessionId: String, batch: HistoryBatch): ApiResult<ImportSession>
    suspend fun orders(): ApiResult<List<Order>>
    suspend fun deleteOrder(orderId: String): ApiResult<Unit>
}

/**
 * Order history read on the phone (Phase 4.6). For each chosen app with an adapter bound, the phone opens the
 * app and reads its order list, read-only and only the allowed parts of each order (threat model A-10). The
 * person reviews what was read; what they keep is saved on this phone. With a backend, the server is told how
 * each app's import went (counts only), and — only for a sync import the person reviewed, with consent and the
 * upload flag — receives the kept orders, cut to the fields they chose (CR-007).
 *
 * Apps without an adapter aren't read on the phone: if none of the chosen apps has one, the import goes to
 * [base] as before; otherwise those apps are shown as skipped rather than filled with made-up orders.
 */
class DeviceHistoryRepository(
    private val base: HistoryRepository,
    private val device: OnDeviceAutomation,
    private val providers: ProviderRepository,
    private val account: AccountRepository,
    private val scope: CoroutineScope,
    private val server: HistoryServer? = null,
    private val timing: RunnerTiming = RunnerTiming(),
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
) : HistoryRepository {

    private class Run(val fields: Set<ImportField>, val onServer: Boolean, val bound: List<ProviderKey>) {
        val read = LinkedHashMap<ProviderKey, List<ParsedOrder>>()
        val adapters = HashMap<ProviderKey, AdapterRef>()
        var seq = 0
        var job: Job? = null
        @Volatile var capture: HistoryCapture? = null
        var finished = false
    }

    private val random = SecureRandom()
    private fun b64(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(n).also(random::nextBytes))

    private val sessions = MutableStateFlow<Map<String, ImportSession>>(emptyMap())
    private val runs = ConcurrentHashMap<String, Run>()
    /** Batches for one import go one at a time and in order. */
    private val sending = Mutex()

    /** Orders kept on this phone, by a local ID; the provider's own order ID isn't kept (it's hashed with [localSalt]). */
    private val saved = MutableStateFlow<Map<String, Order>>(emptyMap())
    /** Apps whose history now comes from this phone rather than [base]. */
    private val imported = ConcurrentHashMap.newKeySet<ProviderKey>()
    /** Local IDs of orders that were also synced to the person's account. */
    private val synced = ConcurrentHashMap.newKeySet<String>()
    private val localSalt = b64(24)

    /** When the person last saved an import on this phone; null if they never have. */
    @Volatile var lastImportedAt: Instant? = null
        private set

    private val _changes = MutableStateFlow(0)
    /** Counts changes to the orders kept on this phone (saved, deleted, forgotten). */
    val changes: kotlinx.coroutines.flow.StateFlow<Int> = _changes

    /** True once orders read on this phone have been kept: the dashboard and suggestions then come from them (D-036). */
    val hasImportedOrders: Boolean get() = imported.isNotEmpty()

    private fun localId(provider: ProviderKey, providerOrderId: String) = "loc_" + HistoryReports.sourceRef(localSalt, provider, providerOrderId).take(24)

    override suspend fun start(providers: List<ProviderKey>, fields: Set<ImportField>, mode: PrivacyMode): ApiResult<ImportSession> {
        val bound = providers.filter { device.adapterFor(it) != null }
        if (bound.isEmpty()) return base.start(providers, fields, mode)
        if (providers.any { !historyConsented(it) }) return clientError(ErrorCode.CONSENT_REQUIRED, "Allow SmartCart to read your order history first.")

        val remote = server?.let { s ->
            when (val r = s.start(ImportRequest(bound, ImportField.entries.filter { it in fields }.map { it.key }, mode))) {
                is ApiResult.Failure -> return r
                is ApiResult.Success -> r.value
            }
        }
        val id = remote?.sessionId ?: ("imp_" + b64(9))
        val progress = providers.map { p ->
            if (p in bound) ProviderImportProgress(p, ProviderImportStatus.PENDING, 0)
            else ProviderImportProgress(p, ProviderImportStatus.SKIPPED, 0, message = "SmartCart can't read ${p.displayName}'s order history on this phone yet.")
        }
        val session = ImportSession(id, ImportStatus.RUNNING, mode, progress, dedupSalt = remote?.dedupSalt)
        val run = Run(fields, remote != null, bound)
        runs[id] = run
        sessions.update { it + (id to session) }
        run.job = scope.launch { read(id, run) }
        return ApiResult.Success(session)
    }

    private suspend fun read(id: String, run: Run) {
        for (p in run.bound) {
            val adapter = device.adapterFor(p)
            edit(id, p) { it.copy(status = ProviderImportStatus.RUNNING) }
            val driver = device.driver()
            val outcome: HistoryCapture.Result = when {
                adapter == null -> HistoryCapture.Result.NotRead("${p.displayName} can't be read on this phone", ImportFailureReason.STOPPED)
                killed(p) -> HistoryCapture.Result.NotRead("Automation for ${p.displayName} is paused", ImportFailureReason.STOPPED)
                driver == null -> HistoryCapture.Result.NotRead("Turn on SmartCart under Settings → Accessibility to read ${adapter.appName}", ImportFailureReason.STOPPED)
                else -> {
                    run.adapters[p] = DeviceReports.adapterRef(adapter)
                    val capture = HistoryCapture(driver, device.verifier, adapter, killSwitch = { killed(p) }, timing = timing).also { run.capture = it }
                    capture.run().also { device.returnToSmartCart() }
                }
            }
            if (adapter != null) run.adapters[p] = DeviceReports.adapterRef(adapter)
            when (outcome) {
                is HistoryCapture.Result.Read -> {
                    run.read[p] = outcome.orders
                    val confidence = lowest(outcome.orders.map { it.confidence })
                    edit(id, p) { it.copy(status = ProviderImportStatus.COMPLETED, ordersFound = outcome.orders.size, confidence = confidence, message = keepNote(run.fields, outcome.orders)) }
                    report(id, run) { s, seq -> HistoryReports.batch(seq, s, run.fields, p, ProviderImportStatus.COMPLETED, run.adapters.getValue(p), outcome.orders, reviewed = false, confidence = confidence) }
                }
                is HistoryCapture.Result.NotRead -> {
                    edit(id, p) { it.copy(status = ProviderImportStatus.FAILED, ordersFound = 0, message = failureText(outcome.code, adapter?.appName ?: p.displayName, outcome.reason)) }
                    run.adapters[p]?.let { a -> report(id, run) { s, seq -> HistoryReports.batch(seq, s, run.fields, p, ProviderImportStatus.FAILED, a, emptyList(), reviewed = false, failure = outcome.code) } }
                }
            }
        }
        run.capture = null
        sessions.update { m ->
            val s = m[id] ?: return@update m
            val sample = run.read.flatMap { (p, orders) -> orders.mapNotNull { toOrder(p, it, run.fields) } }.sortedByDescending { it.orderedAt }
            m + (id to s.copy(status = ImportStatus.AWAITING_REVIEW, reviewSample = sample))
        }
    }

    /** Sends one batch if this import reports to the server; the sequence only moves on when the server took it. */
    private suspend fun report(id: String, run: Run, build: (ImportSession, Int) -> HistoryBatch): ApiResult<ImportSession>? {
        val s = server?.takeIf { run.onServer } ?: return null
        return sending.withLock {
            val session = sessions.value[id] ?: return@withLock null
            s.batch(id, build(session, run.seq + 1)).also { if (it is ApiResult.Success) run.seq++ }
        }
    }

    override fun observe(sessionId: String): Flow<ImportSession?> =
        if (runs.containsKey(sessionId)) sessions.map { it[sessionId] } else base.observe(sessionId)

    override suspend fun cancel(sessionId: String) {
        val run = runs[sessionId] ?: return base.cancel(sessionId)
        if (run.finished) return
        run.finished = true
        run.capture?.stop()
        run.job?.cancelAndJoin()
        sessions.update { m -> m[sessionId]?.let { m + (sessionId to it.copy(status = ImportStatus.CANCELLED, reviewSample = emptyList())) } ?: m }
        // The server hears that the import ended without anything kept.
        val p = run.bound.firstOrNull { it in run.adapters } ?: return
        val status = sessions.value[sessionId]?.providers?.firstOrNull { it.provider == p }?.status
            ?.takeIf { it == ProviderImportStatus.COMPLETED || it == ProviderImportStatus.FAILED } ?: ProviderImportStatus.SKIPPED
        report(sessionId, run) { s, seq -> HistoryReports.batch(seq, s, run.fields, p, status, run.adapters.getValue(p), emptyList(), reviewed = false, outcome = ImportOutcome.CANCELLED) }
    }

    override suspend fun confirmReview(sessionId: String, excludedOrderIds: Set<String>): ApiResult<ImportSession> {
        val run = runs[sessionId] ?: return base.confirmReview(sessionId, excludedOrderIds)
        val session = sessions.value[sessionId] ?: return clientError(ErrorCode.NOT_FOUND, "Import not found.")
        if (session.status != ImportStatus.AWAITING_REVIEW || run.finished) return clientError(ErrorCode.CONFLICT, "This import has already finished.")
        run.finished = true
        val kept = run.read.mapValues { (p, orders) -> orders.filter { localId(p, it.providerOrderId) !in excludedOrderIds } }

        // Saved on this phone first: syncing is extra and can't lose what the person chose to keep.
        val keptOrders = kept.flatMap { (p, orders) -> orders.mapNotNull { o -> toOrder(p, o, run.fields)?.let { o to it } } }
        saved.update { it + keptOrders.map { (_, o) -> o.orderId to o } }
        imported += kept.keys
        if (kept.isNotEmpty()) lastImportedAt = clock.instant()
        _changes.update { it + 1 }

        val notes = HashMap<ProviderKey, String>()
        if (run.onServer) {
            val targets = kept.keys.toList().ifEmpty { listOfNotNull(run.bound.firstOrNull { it in run.adapters }) }
            targets.forEachIndexed { i, p ->
                val orders = kept[p].orEmpty()
                val status = if (p in kept) ProviderImportStatus.COMPLETED else ProviderImportStatus.FAILED
                val outcome = if (i == targets.lastIndex) ImportOutcome.COMPLETED else null
                val adapter = run.adapters.getValue(p)
                fun batch(upload: Boolean) = { s: ImportSession, seq: Int -> HistoryReports.batch(seq, s, run.fields, p, status, adapter, orders, reviewed = true, confidence = lowest(orders.map { it.confidence }), outcome = outcome, upload = upload) }
                val sent = report(sessionId, run, batch(upload = true))
                val withOrders = HistoryReports.batch(0, session, run.fields, p, status, adapter, orders, reviewed = true).orders.isNotEmpty()
                when {
                    sent is ApiResult.Success && withOrders -> synced += orders.map { localId(p, it.providerOrderId) }
                    sent is ApiResult.Failure && withOrders -> {
                        // Not synced (upload switched off, consent withdrawn, or no connection): the counts still go, and the person is told.
                        notes[p] = when (sent.error.code) {
                            ErrorCode.POLICY_BLOCKED -> "Saved on this phone. Syncing to your account is switched off for now."
                            ErrorCode.CONSENT_REQUIRED -> "Saved on this phone. Not synced: you withdrew permission for ${p.displayName}'s history."
                            else -> "Saved on this phone. Couldn't sync to your account."
                        }
                        report(sessionId, run, batch(upload = false))
                    }
                }
            }
        }
        val done = session.copy(
            status = ImportStatus.COMPLETED,
            providers = session.providers.map { pr ->
                if (pr.provider in kept) pr.copy(ordersFound = kept.getValue(pr.provider).size, message = notes[pr.provider] ?: pr.message) else pr
            },
        )
        sessions.update { it + (sessionId to done) }
        return ApiResult.Success(done)
    }

    override suspend fun orders(provider: ProviderKey?): ApiResult<List<Order>> {
        val fromBase = base.orders(provider)
        if (imported.isEmpty() || fromBase !is ApiResult.Success) return fromBase
        val mine = saved.value.values.filter { provider == null || it.provider == provider }
        return ApiResult.Success((fromBase.value.filter { it.provider !in imported } + mine).sortedByDescending { it.orderedAt })
    }

    override suspend fun deleteOrder(orderId: String): ApiResult<Unit> {
        val order = saved.value[orderId] ?: return base.deleteOrder(orderId)
        saved.update { it - orderId }
        _changes.update { it + 1 }
        if (!synced.remove(orderId)) return ApiResult.Success(Unit)
        // The synced copy goes too. The server never had the provider's order ID, so it's found by app, date and total.
        val s = server ?: return ApiResult.Success(Unit)
        val listed = s.orders()
        if (listed !is ApiResult.Success) return listed as ApiResult.Failure
        listed.value.filter { it.provider == order.provider && sameInstant(it.orderedAt, order.orderedAt) && it.total == order.total }.forEach { o ->
            val r = s.deleteOrder(o.orderId)
            if (r is ApiResult.Failure) return r
        }
        return ApiResult.Success(Unit)
    }

    /** Forgets every order kept on this phone, e.g. when the person signs out; nothing on the server changes. */
    suspend fun forget() {
        runs.keys.toList().forEach { cancel(it) }
        saved.value = emptyMap()
        imported.clear()
        synced.clear()
        lastImportedAt = null
        _changes.update { it + 1 }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * What the phone keeps of [p]: only the fields the person chose (A-10). Like the server, an order needs its
     * date and total, and an item its quantity; a status that wasn't chosen stays unknown. Items that add up to
     * more than the total can't be right, so the order is marked low confidence rather than corrected.
     */
    private fun toOrder(provider: ProviderKey, p: ParsedOrder, fields: Set<ImportField>): Order? {
        if (!HistoryReports.keepsOrders(fields)) return null
        val at = p.orderedAt ?: return null
        val total = p.totalMinor ?: return null
        val items = if (ImportField.ITEMS in fields && ImportField.QUANTITY in fields) {
            p.items.filter { it.quantity != null }.map { OrderItem(it.name.take(120), it.quantity!!, it.amountMinor?.let { m -> Money(m, p.currency) }) }
        } else emptyList()
        val itemSum = items.map { it.amount?.amountMinor }.takeIf { it.isNotEmpty() && it.all { a -> a != null } }?.sumOf { it!! }
        return Order(
            orderId = localId(provider, p.providerOrderId),
            provider = provider,
            category = provider.category,
            orderedAt = at,
            status = p.status?.takeIf { ImportField.STATUS in fields } ?: OrderStatus.UNKNOWN,
            total = Money(total, p.currency),
            items = items,
            locationLabel = p.locationLabel?.take(40)?.takeIf { ImportField.LOCATION_LABEL in fields },
            extractionConfidence = if (itemSum != null && itemSum > total) Confidence.LOW else p.confidence,
        )
    }

    private fun keepNote(fields: Set<ImportField>, orders: List<ParsedOrder>) =
        if (orders.isNotEmpty() && !HistoryReports.keepsOrders(fields)) "Orders are kept only with their date and amounts. Choose both to keep them." else null

    private fun failureText(code: ImportFailureReason, name: String, reason: String) = when (code) {
        ImportFailureReason.LOGIN_REQUIRED -> "$name wanted you to sign in, so its history wasn't read."
        ImportFailureReason.UNKNOWN_SCREEN -> "$name's order history screen changed. Skipped safely."
        ImportFailureReason.PACKAGE_MISMATCH -> "The $name app on your phone couldn't be verified."
        ImportFailureReason.APP_NOT_INSTALLED -> "$name isn't installed on your phone."
        ImportFailureReason.TIMEOUT -> "$name took too long, so its history wasn't read."
        ImportFailureReason.STOPPED -> "$reason."
    }

    private fun lowest(c: List<Confidence>): Confidence? = when {
        c.isEmpty() -> null
        Confidence.LOW in c -> Confidence.LOW
        Confidence.MEDIUM in c -> Confidence.MEDIUM
        else -> Confidence.HIGH
    }

    private fun sameInstant(a: String, b: String) = runCatching { Instant.parse(a) == Instant.parse(b) }.getOrDefault(a == b)

    private fun edit(id: String, p: ProviderKey, f: (ProviderImportProgress) -> ProviderImportProgress) {
        sessions.update { m ->
            val s = m[id] ?: return@update m
            m + (id to s.copy(providers = s.providers.map { if (it.provider == p) f(it) else it }))
        }
    }

    private fun historyConsented(p: ProviderKey) = providers.providers.value.firstOrNull { it.key == p }?.consent?.history == true

    private fun killed(p: ProviderKey) =
        account.automationPaused.value || providers.providers.value.firstOrNull { it.key == p }?.status == ProviderStatus.KILL_SWITCHED
}
