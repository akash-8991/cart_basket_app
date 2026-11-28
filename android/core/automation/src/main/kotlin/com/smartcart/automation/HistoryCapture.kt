package com.smartcart.automation

import com.smartcart.model.FailureCode
import com.smartcart.model.ImportFailureReason
import com.smartcart.model.TaskLimits
import com.smartcart.model.TaskStatus

/**
 * Reads an app's order history on the phone (Phase 4.6), through the same [TaskRunner] and guards as cart
 * tasks: the genuine app only, open and read only, no cart or payment control ever tapped, and anything only
 * the person can do (sign-in, codes) or an unfamiliar screen ends the read for that app.
 */
class HistoryCapture(
    private val driver: Driver,
    private val verifier: PackageVerifier,
    private val adapter: Adapter,
    private val limits: TaskLimits = TaskLimits(maxActions = 10, maxRuntimeSeconds = 120, inactivityTimeoutSeconds = 30),
    private val killSwitch: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    private val timing: RunnerTiming = RunnerTiming(),
) {
    sealed interface Result {
        data class Read(val orders: List<ParsedOrder>) : Result
        data class NotRead(val reason: String, val code: ImportFailureReason) : Result
    }

    @Volatile private var runner: TaskRunner? = null

    fun stop() { runner?.stop() }

    suspend fun run(): Result {
        val plan = ExecutablePlan.forHistory(adapter.appName)
        val r = TaskRunner(driver, verifier, adapter, plan, limits, killSwitch, now, timing).also { runner = it }
        val end = r.run(plan.actions.map { it.action.actionId }.toSet())
        if (end.status == TaskStatus.CART_READY) return Result.Read(end.history.orEmpty())
        val code = when {
            end.needsUserAction != null -> ImportFailureReason.LOGIN_REQUIRED
            end.failure?.code == FailureCode.UNKNOWN_SCREEN -> ImportFailureReason.UNKNOWN_SCREEN
            end.failure?.code == FailureCode.PACKAGE_MISMATCH -> ImportFailureReason.PACKAGE_MISMATCH
            end.failure?.code == FailureCode.APP_NOT_INSTALLED -> ImportFailureReason.APP_NOT_INSTALLED
            end.failure?.code in setOf(FailureCode.INACTIVITY_TIMEOUT, FailureCode.RUNTIME_EXCEEDED, FailureCode.MAX_ACTIONS_REACHED) -> ImportFailureReason.TIMEOUT
            else -> ImportFailureReason.STOPPED
        }
        return Result.NotRead(end.needsUserAction?.message ?: end.failure?.message ?: "Stopped", code)
    }
}
