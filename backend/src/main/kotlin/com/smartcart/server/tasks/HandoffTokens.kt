package com.smartcart.server.tasks

import com.smartcart.server.db.transaction
import com.smartcart.server.security.Secrets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * Cart handoff tokens (Phase 4.5, threat model A-08): opaque (no task, order or user data), signed with a
 * server sub-key, valid for at most 10 minutes, bound to one user, one task and one provider app, and usable
 * once. Only a keyed hash of each token is kept, so the store can't be replayed from.
 *
 * A link is redeemed with `POST /v1/deep-links/redeem` (CR-006), which uses [redeem].
 */
class HandoffTokens(
    private val secrets: Secrets,
    private val clock: Clock,
    private val ttl: Duration = TTL,
    private val metrics: io.micrometer.core.instrument.MeterRegistry? = null,
    private val store: GrantStore = InMemoryGrantStore(),
) {
    // 5.5: redemptions by outcome; forged or someone else's links are the ones to watch (A-08).
    private val outcomes = listOf("ok", "malformed", "unknown", "forged", "other_user", "expired", "other_app", "used")
    init { outcomes.forEach { counted(it, 0.0) } }
    private fun counted(outcome: String, by: Double = 1.0) { metrics?.counter("smartcart_handoff_redemptions_total", "outcome", outcome)?.increment(by) }

    sealed interface Redeemed {
        data class Ok(val taskId: String, val provider: String, val packageName: String?) : Redeemed
        /** Malformed, forged, someone else's, expired, already used or for another app: all look the same outside. */
        data class Refused(val why: String) : Redeemed
    }

    private val random = SecureRandom()
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    private fun key(token: String) = secrets.hmacHex("handoff-store", token)
    private fun sign(id: String, g: Grant) = b64.encodeToString(secrets.hmac("handoff", listOf(id, g.userId, g.taskId, g.provider, g.packageName ?: "", g.expiresAt.toString()).joinToString("|")).copyOf(16))

    /** A new token and when it expires. */
    fun issue(userId: String, taskId: String, provider: String, packageName: String?): Pair<String, Instant> {
        val expires = clock.instant().truncatedTo(ChronoUnit.SECONDS).plus(ttl)
        val g = Grant(userId, taskId, provider, packageName, expires)
        val id = b64.encodeToString(ByteArray(16).also(random::nextBytes))
        val token = id + sign(id, g) // 22 + 22 characters, [A-Za-z0-9_-] (contracts/schemas/deep-link.schema.json)
        // The current link per task (CR-006): a new one replaces the previous, which stops working.
        store.put(key(token), g, clock.instant())
        return token to expires
    }

    /** Forgets every link issued to [userId] (account deletion, 5.1); their links stop working at once. */
    fun eraseUser(userId: String) = store.eraseUser(userId)

    /** Checks a token presented by [userId] for [packageName] and uses it up. */
    fun redeem(userId: String, token: String, packageName: String?): Redeemed = check(userId, token, packageName).also { r ->
        counted(when (r) { is Redeemed.Ok -> "ok"; is Redeemed.Refused -> r.why.replace(' ', '_') })
    }

    private fun check(userId: String, token: String, packageName: String?): Redeemed {
        if (!TOKEN.matches(token)) return Redeemed.Refused("malformed")
        val g = store.find(key(token)) ?: return Redeemed.Refused("unknown")
        if (!MessageDigest.isEqual(token.drop(22).toByteArray(), sign(token.take(22), g).toByteArray())) return Redeemed.Refused("forged")
        if (g.userId != userId) return Redeemed.Refused("other user")
        if (!clock.instant().isBefore(g.expiresAt)) return Redeemed.Refused("expired")
        if (g.packageName != null && g.packageName != packageName) return Redeemed.Refused("other app")
        // Single use, even with two redemptions at once on two instances: only one can mark it used.
        if (!store.markUsed(key(token), clock.instant())) return Redeemed.Refused("used")
        return Redeemed.Ok(g.taskId, g.provider, g.packageName)
    }

    companion object {
        val TTL: Duration = Duration.ofMinutes(10)
        private val TOKEN = Regex("^[A-Za-z0-9_-]{44}$")
    }
}

/** One handoff link, as stored: never the token itself, only its keyed hash as the key. */
data class Grant(val userId: String, val taskId: String, val provider: String, val packageName: String?, val expiresAt: Instant)

interface GrantStore {
    /** Stores [g] under [key]; any earlier link for the same task stops working. */
    fun put(key: String, g: Grant, issuedAt: Instant)
    fun find(key: String): Grant?
    /** Marks the link used; false if it already was (or is gone). Atomic: only one caller can win. */
    fun markUsed(key: String, at: Instant): Boolean
    fun eraseUser(userId: String)
}

class InMemoryGrantStore : GrantStore {
    private val grants = ConcurrentHashMap<String, Grant>()
    private val used = ConcurrentHashMap.newKeySet<String>()
    private val current = ConcurrentHashMap<String, String>() // task → key
    override fun put(key: String, g: Grant, issuedAt: Instant) { grants[key] = g; current.put(g.taskId, key)?.let { grants.remove(it) } }
    override fun find(key: String) = grants[key]
    override fun markUsed(key: String, at: Instant) = grants.containsKey(key) && used.add(key)
    override fun eraseUser(userId: String) { grants.entries.removeIf { it.value.userId == userId } }
}

/** Handoff links in PostgreSQL (5.7, table handoff_grants), so they work across instances and restarts. */
class PgGrantStore(private val db: DataSource) : GrantStore {
    override fun put(key: String, g: Grant, issuedAt: Instant) { db.transaction { c ->
        c.prepareStatement("delete from handoff_grants where task_id = ? or expires_at < ?").use { st ->
            st.setString(1, g.taskId); st.setTimestamp(2, java.sql.Timestamp.from(issuedAt.minus(Duration.ofDays(1)))); st.executeUpdate()
        }
        c.prepareStatement("insert into handoff_grants(key_hash, user_id, task_id, provider, package_name, issued_at, expires_at) values (?,?,?,?,?,?,?)").use { st ->
            st.setString(1, key); st.setString(2, g.userId); st.setString(3, g.taskId); st.setString(4, g.provider); st.setString(5, g.packageName)
            st.setTimestamp(6, java.sql.Timestamp.from(issuedAt)); st.setTimestamp(7, java.sql.Timestamp.from(g.expiresAt))
            st.executeUpdate()
        }
    } }

    override fun find(key: String): Grant? = db.connection.use { c ->
        c.prepareStatement("select user_id, task_id, provider, package_name, expires_at from handoff_grants where key_hash = ?").use { st ->
            st.setString(1, key)
            st.executeQuery().use { rs -> if (rs.next()) Grant(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant()) else null }
        }
    }

    override fun markUsed(key: String, at: Instant): Boolean = db.connection.use { c ->
        c.prepareStatement("update handoff_grants set used_at = ? where key_hash = ? and used_at is null").use { st ->
            st.setTimestamp(1, java.sql.Timestamp.from(at)); st.setString(2, key); st.executeUpdate() == 1
        }
    }

    override fun eraseUser(userId: String) {
        db.connection.use { c -> c.prepareStatement("delete from handoff_grants where user_id = ?").use { it.setString(1, userId); it.executeUpdate() } }
    }
}
