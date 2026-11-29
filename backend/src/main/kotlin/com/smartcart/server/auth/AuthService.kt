package com.smartcart.server.auth

import com.smartcart.server.audit.Audit
import com.smartcart.server.audit.RequestContext
import com.smartcart.server.http.ApiException
import com.smartcart.server.http.ErrorCode
import com.smartcart.server.me.ActivityLog
import com.smartcart.server.me.ActivityType
import com.smartcart.server.security.PasswordPolicy
import com.smartcart.server.security.Passwords
import com.smartcart.server.security.RateLimiter
import com.smartcart.server.security.Secrets
import com.smartcart.server.security.Tokens
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class IssuedSession(val userId: String, val sessionId: String, val accessToken: String, val refreshToken: String, val expiresAt: Instant)

/** CR-008: an account that matched a recovery request, and the token that lets its password be set. */
data class RecoveredAccount(val userId: String, val token: String, val expiresAt: Instant)

data class IssuedTokens(val accessToken: String, val refreshToken: String)

/**
 * Rate-limit and lockout settings (threat model A-01, A-02; audit §5.3, reviewed in 5.6 / D-043). Per-IP limits are
 * kept looser than the audit's suggestion because Indian mobile carriers put many people behind one IP (CGNAT);
 * the per-account and per-device limits do the main work, as the audit says they should.
 */
object Limits {
    val LOGIN_PER_IP = 30 to Duration.ofMinutes(15)
    val LOGIN_PER_DEVICE = 20 to Duration.ofMinutes(15)
    const val FAILURES_BEFORE_LOCK = 5
    val FAILURE_WINDOW: Duration = Duration.ofMinutes(15)
    val FIRST_LOCK: Duration = Duration.ofSeconds(30)
    val MAX_LOCK: Duration = Duration.ofMinutes(15)
    val REGISTER_PER_IP = 10 to Duration.ofHours(1)
    val REGISTER_PER_DEVICE = 3 to Duration.ofHours(1)
    // CR-008: recovery by name and email (accepted risk A-18). Per email: 5 attempts an hour, then an hour's lock.
    val RECOVER_PER_EMAIL = 5 to Duration.ofHours(1)
    val RECOVER_LOCK: Duration = Duration.ofHours(1)
    val RECOVER_PER_DEVICE = 5 to Duration.ofHours(1)
    val RECOVER_PER_IP = 20 to Duration.ofHours(1)
    val RECOVER_SET_PER_IP = 20 to Duration.ofHours(1)
    val RECOVERY_TTL: Duration = Duration.ofMinutes(10)
    val REFRESH_PER_DEVICE = 30 to Duration.ofHours(1)
    const val STEP_UP_ATTEMPTS = 5
    val REMEMBERED_SESSION: Duration = Duration.ofDays(30)
    val SHORT_SESSION: Duration = Duration.ofHours(12)
}

class AuthService(
    private val repo: AuthRepository,
    private val passwords: Passwords,
    private val tokens: Tokens,
    private val limiter: RateLimiter,
    private val secrets: Secrets,
    private val audit: Audit,
    private val clock: Clock,
    private val activity: ActivityLog,
) {
    // ------------------------------------------------------------------ register / login

    fun register(userId: String, fullName: String, email: String, password: String, terms: String, privacy: String, device: Device, ctx: RequestContext, remember: Boolean = true): IssuedSession {
        limit("register:ip:${ctx.ipHash}", Limits.REGISTER_PER_IP)
        limit("register:device:${device.deviceId}", Limits.REGISTER_PER_DEVICE)
        if (PasswordPolicy.isWeak(password, userId, email)) throw ApiException.field(ErrorCode.WEAK_PASSWORD, "password")
        if (!repo.createUser(userId, normalSpaces(fullName), email, passwords.hash(password), terms, privacy)) {
            audit.record("auth.register", "user_id_unavailable", ctx, target = userId)
            throw ApiException.field(ErrorCode.USER_ID_UNAVAILABLE, "user_id")
        }
        audit.record("auth.register", "success", ctx, actor = userId)
        return openSession(repo.findUser(userId)!!, device, remembered = remember, ctx)
    }

    /** New session for an account created by an earlier attempt with the same Idempotency-Key and body. */
    fun sessionForReplayedRegistration(userId: String, device: Device, ctx: RequestContext, remember: Boolean = true): IssuedSession =
        openSession(repo.findUser(userId) ?: throw ApiException(ErrorCode.CONFLICT), device, remembered = remember, ctx)

    fun login(userId: String, password: String, device: Device, remember: Boolean, ctx: RequestContext): IssuedSession {
        limit("login:ip:${ctx.ipHash}", Limits.LOGIN_PER_IP)
        limit("login:device:${device.deviceId}", Limits.LOGIN_PER_DEVICE)
        val account = userId.lowercase()
        // Lockout is tracked per submitted user ID whether or not it exists, so it reveals nothing.
        limiter.ttlSeconds("lock:$account").takeIf { it > 0 }?.let { throw ApiException(ErrorCode.ACCOUNT_LOCKED, retryAfterSeconds = it) }

        val user = repo.findUser(account)?.takeUnless { it.deletionRequested }
        val ok = passwords.verify(password, user?.passwordHash ?: passwords.dummyHash) && user != null
        if (!ok) {
            val failures = limiter.hit("fail:$account", Int.MAX_VALUE, Limits.FAILURE_WINDOW).let { Int.MAX_VALUE - it.remaining }
            if (failures >= Limits.FAILURES_BEFORE_LOCK) {
                val lock = Limits.FIRST_LOCK.multipliedBy(1L shl (failures - Limits.FAILURES_BEFORE_LOCK).coerceAtMost(10)).coerceAtMost(Limits.MAX_LOCK)
                limiter.setFlag("lock:$account", lock)
                audit.record("auth.lockout", "locked", ctx, target = account, detail = mapOf("failures" to failures.toString(), "lock_seconds" to lock.seconds.toString()))
            }
            audit.record("auth.login", "invalid_credentials", ctx, target = account)
            throw ApiException(ErrorCode.INVALID_CREDENTIALS)
        }
        limiter.reset("fail:$account")
        audit.record("auth.login", "success", ctx, actor = user!!.userId)
        return openSession(user, device, remember, ctx)
    }

    private fun openSession(user: User, device: Device, remembered: Boolean, ctx: RequestContext): IssuedSession {
        val now = clock.instant()
        val sessionId = tokens.newId("ses")
        val refresh = tokens.newRefreshToken()
        val expires = now.plus(if (remembered) Limits.REMEMBERED_SESSION else Limits.SHORT_SESSION)
        repo.createSession(sessionId, user.userId, device, remembered, now, expires, Tokens.hash(refresh))
        audit.record("auth.session_created", "success", ctx, actor = user.userId, target = sessionId)
        return IssuedSession(user.userId, sessionId, tokens.accessToken(user.userId, sessionId), refresh, expires)
    }

    // ------------------------------------------------------------------ refresh / sessions

    fun refresh(refreshToken: String, deviceId: String, ctx: RequestContext): IssuedTokens {
        limit("refresh:device:$deviceId", Limits.REFRESH_PER_DEVICE)
        val now = clock.instant()
        when (val use = repo.useRefreshToken(Tokens.hash(refreshToken), now)) {
            RefreshUse.Unknown -> throw ApiException(ErrorCode.SESSION_EXPIRED)
            is RefreshUse.Reused -> {
                // Someone else holds a copy of this token: end the session everywhere (threat model A-03).
                repo.revokeSession(use.session.userId, use.session.sessionId, "refresh_token_reuse", now)
                audit.record("auth.refresh", "reuse_detected", ctx, actor = use.session.userId, target = use.session.sessionId)
                throw ApiException(ErrorCode.SESSION_EXPIRED)
            }
            is RefreshUse.Fresh -> {
                val s = use.session
                if (!s.isActive(now)) {
                    // CR-008: a device signed out because the password was set through recovery is told why.
                    if (s.revokeReason == REVOKED_BY_RECOVERY) throw ApiException(ErrorCode.SESSION_EXPIRED, message = PASSWORD_CHANGED_ELSEWHERE)
                    throw ApiException(ErrorCode.SESSION_EXPIRED)
                }
                if (!MessageDigest.isEqual(s.device.deviceId.toByteArray(), deviceId.toByteArray())) {
                    repo.revokeSession(s.userId, s.sessionId, "device_mismatch", now)
                    audit.record("auth.refresh", "device_mismatch", ctx, actor = s.userId, target = s.sessionId)
                    throw ApiException(ErrorCode.SESSION_EXPIRED)
                }
                val next = tokens.newRefreshToken()
                repo.rotate(s.sessionId, Tokens.hash(next), now)
                return IssuedTokens(tokens.accessToken(s.userId, s.sessionId), next)
            }
        }
    }

    /** The session behind an access token, if it is still active; marks it seen. */
    fun activeSession(sessionId: String, userId: String): Session? {
        val now = clock.instant()
        return repo.session(sessionId)?.takeIf { it.userId == userId && it.isActive(now) }?.also { repo.touch(it.sessionId, now) }
    }

    fun logout(userId: String, sessionId: String, ctx: RequestContext) {
        repo.revokeSession(userId, sessionId, "logout", clock.instant())
        audit.record("auth.logout", "success", ctx, actor = userId, target = sessionId)
    }

    fun sessions(userId: String): List<Session> = repo.activeSessions(userId, clock.instant())

    fun revokeSession(userId: String, sessionId: String, ctx: RequestContext) {
        val label = repo.session(sessionId)?.takeIf { it.userId == userId }?.device?.label ?: "a device"
        if (!repo.revokeSession(userId, sessionId, "revoked_by_user", clock.instant())) throw ApiException(ErrorCode.NOT_FOUND)
        audit.record("auth.session_revoked", "success", ctx, actor = userId, target = sessionId)
        activity.record(userId, ActivityType.SESSION_REVOKED, "You signed out $label.", clock.instant(), key = "session_revoked.one", args = mapOf("device_label" to label))
    }

    fun revokeOthers(userId: String, currentSessionId: String, ctx: RequestContext): Int =
        repo.revokeAll(userId, currentSessionId, "revoke_all", clock.instant()).also {
            audit.record("auth.sessions_revoked_all", "success", ctx, actor = userId, detail = mapOf("count" to it.toString()))
            if (it > 0) activity.record(userId, ActivityType.SESSION_REVOKED, if (it == 1) "You signed out 1 other device." else "You signed out $it other devices.", clock.instant(),
                key = "session_revoked.others", args = mapOf("count" to it.toString()))
        }

    fun revokeAllForDeletion(userId: String, ctx: RequestContext) {
        val n = repo.revokeAll(userId, null, "account_deletion", clock.instant())
        audit.record("auth.sessions_revoked_all", "account_deletion", ctx, actor = userId, detail = mapOf("count" to n.toString()))
    }

    /**
     * Re-authentication for sensitive actions (export, deletion). Wrong passwords count toward a short
     * per-user limit so a stolen session can't be used to guess the password.
     */
    fun stepUp(userId: String, password: String, ctx: RequestContext) {
        limiter.ttlSeconds("stepup-lock:$userId").takeIf { it > 0 }?.let { throw ApiException(ErrorCode.RATE_LIMITED, retryAfterSeconds = it) }
        val user = repo.findUser(userId) ?: throw ApiException(ErrorCode.UNAUTHENTICATED)
        if (!passwords.verify(password, user.passwordHash)) {
            val d = limiter.hit("stepup-fail:$userId", Limits.STEP_UP_ATTEMPTS, Limits.FAILURE_WINDOW)
            if (d.remaining == 0) limiter.setFlag("stepup-lock:$userId", Limits.FAILURE_WINDOW) // locked from the 5th failure
            audit.record("auth.step_up", "invalid_credentials", ctx, actor = userId)
            throw ApiException(ErrorCode.INVALID_CREDENTIALS)
        }
        limiter.reset("stepup-fail:$userId")
    }

    // ------------------------------------------------------------------ recovery (CR-008: no email)

    /**
     * Finds the accounts whose email (any case) and full name (spaces and case ignored) match. Each gets a
     * single-use recovery token, valid 10 minutes, replacing any earlier one. No match answers
     * invalid_credentials whatever the reason. Knowing a name and email is enough: an accepted risk (A-18), limited
     * to 5 attempts an hour per email (then an hour's lock), 5 per device and 20 per IP.
     */
    fun recover(fullName: String, email: String, device: Device, ctx: RequestContext): List<RecoveredAccount> {
        val target = email.trim().lowercase()
        limiter.ttlSeconds("recover-lock:$target").takeIf { it > 0 }?.let { throw ApiException(ErrorCode.RATE_LIMITED, retryAfterSeconds = it) }
        limit("recover:ip:${ctx.ipHash}", Limits.RECOVER_PER_IP)
        limit("recover:device:${device.deviceId}", Limits.RECOVER_PER_DEVICE)
        val perEmail = limiter.hit("recover:email:$target", Limits.RECOVER_PER_EMAIL.first, Limits.RECOVER_PER_EMAIL.second)
        if (!perEmail.allowed) {
            limiter.setFlag("recover-lock:$target", Limits.RECOVER_LOCK)
            audit.record("auth.recovery", "locked", ctx)
            throw ApiException(ErrorCode.RATE_LIMITED, retryAfterSeconds = Limits.RECOVER_LOCK.seconds.toInt())
        }
        val name = nameKey(fullName)
        val matches = repo.usersForEmail(target).filter { it.fullName.isNotBlank() && MessageDigest.isEqual(nameKey(it.fullName).toByteArray(), name.toByteArray()) }
        if (matches.isEmpty()) {
            audit.record("auth.recovery", "no_match", ctx)
            throw ApiException(ErrorCode.INVALID_CREDENTIALS, message = NO_MATCH)
        }
        val now = clock.instant()
        return matches.map { u ->
            val token = tokens.newRecoveryToken()
            repo.putRecoveryToken(u.userId, recoveryHash(token), now, now.plus(Limits.RECOVERY_TTL))
            audit.record("auth.recovery", "matched", ctx, target = u.userId)
            RecoveredAccount(u.userId, token, now.plus(Limits.RECOVERY_TTL))
        }
    }

    /**
     * Sets a new password with a recovery token: signs in on this device and signs out every other one, which is
     * told why on its next refresh. The password is checked before the token is used, so a weak one doesn't spend it.
     */
    fun setPasswordWithRecovery(token: String, newPassword: String, device: Device, remember: Boolean, ctx: RequestContext): IssuedSession {
        limit("recover-set:ip:${ctx.ipHash}", Limits.RECOVER_SET_PER_IP)
        limit("recover-set:device:${device.deviceId}", Limits.RECOVER_PER_DEVICE)
        val now = clock.instant()
        val hash = recoveryHash(token)
        val userId = repo.recoveryTokenOwner(hash, now) ?: run {
            audit.record("auth.recovery_password_set", "invalid_token", ctx)
            throw ApiException(ErrorCode.INVALID_CREDENTIALS, message = RECOVERY_EXPIRED)
        }
        val user = repo.findUser(userId)?.takeUnless { it.deletionRequested } ?: throw ApiException(ErrorCode.INVALID_CREDENTIALS, message = RECOVERY_EXPIRED)
        if (PasswordPolicy.isWeak(newPassword, user.userId, user.email)) throw ApiException.field(ErrorCode.WEAK_PASSWORD, "new_password")
        if (!repo.setPasswordWithRecovery(hash, user.userId, passwords.hash(newPassword), now)) throw ApiException(ErrorCode.INVALID_CREDENTIALS, message = RECOVERY_EXPIRED)
        val revoked = repo.revokeAll(user.userId, null, REVOKED_BY_RECOVERY, now)
        limiter.reset("lock:${user.userId}"); limiter.reset("fail:${user.userId}")
        audit.record("auth.recovery_password_set", "success", ctx, actor = user.userId, detail = mapOf("sessions_revoked" to revoked.toString()))
        activity.record(user.userId, ActivityType.SESSION_REVOKED, "Your password was set with account recovery, and your other devices were signed out.", now, key = "session_revoked.recovery")
        return openSession(user, device, remember, ctx)
    }

    private fun recoveryHash(token: String) = secrets.hmacHex("recovery-token", token)


    companion object {
        const val REVOKED_BY_RECOVERY = "account_recovery"
        /** A used, replaced, expired or unknown recovery token: one answer for all of them. */
        const val RECOVERY_EXPIRED = "This recovery has expired or was already used. Start again."
        const val PASSWORD_CHANGED_ELSEWHERE = "Your password was changed on another device. Sign in again."
        const val NO_MATCH = "We couldn't find an account with that name and email."

        /** Spaces trimmed and collapsed (as stored). */
        fun normalSpaces(name: String) = name.trim().replace(Regex("\\s+"), " ")

        /** How names are compared: spaces collapsed, Unicode-normalised, case ignored. */
        fun nameKey(name: String) = java.text.Normalizer.normalize(normalSpaces(name), java.text.Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT)
    }

    private fun limit(key: String, rule: Pair<Int, Duration>) {
        val d = limiter.hit(key, rule.first, rule.second)
        if (!d.allowed) throw ApiException.limited(ErrorCode.RATE_LIMITED, d)
    }
}
