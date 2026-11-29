package com.smartcart.server

import com.smartcart.server.config.AppConfig
import com.smartcart.server.config.Env
import com.smartcart.server.config.configRoutes
import com.smartcart.server.db.Database
import com.smartcart.server.http.installHttp
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import javax.sql.DataSource
import com.smartcart.server.audit.Audit
import com.smartcart.server.audit.IpHasher
import com.smartcart.server.auth.AuthRepository
import com.smartcart.server.auth.AuthService
import com.smartcart.server.auth.authRoutes
import com.smartcart.server.auth.installAuthentication
import com.smartcart.server.mail.MailTemplate
import com.smartcart.server.mail.Mailer
import com.smartcart.server.mail.OutboxMailer
import com.smartcart.server.security.IdempotencyStore
import com.smartcart.server.security.InMemoryIdempotencyStore
import com.smartcart.server.security.InMemoryRateLimiter
import com.smartcart.server.security.Passwords
import com.smartcart.server.security.RateLimiter
import com.smartcart.server.security.RedisIdempotencyStore
import com.smartcart.server.security.RedisRateLimiter
import com.smartcart.server.security.Secrets
import com.smartcart.server.security.SigningKeys
import com.smartcart.server.security.Tokens
import java.time.Clock
import java.time.Duration
import com.smartcart.server.chat.AnthropicIntentModel
import com.smartcart.server.chat.ChatRepository
import com.smartcart.server.chat.ChatService
import com.smartcart.server.chat.ClaudeGateway
import com.smartcart.server.chat.IntentModel
import com.smartcart.server.chat.RuleBasedIntentModel
import com.smartcart.server.chat.chatRoutes
import com.smartcart.server.stubs.Phase4Stubs
import com.smartcart.server.stubs.stubRoutes
import com.smartcart.server.admin.adminRoutes
import com.smartcart.server.flags.Flags
import com.smartcart.server.providers.ProviderApprovals
import com.smartcart.server.providers.ProviderService
import com.smartcart.server.providers.providerRoutes
import com.smartcart.server.me.ActivityLog
import com.smartcart.server.me.DataRequestProcessor
import com.smartcart.server.me.MeRepository
import com.smartcart.server.me.MeService
import com.smartcart.server.me.meRoutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Base64

/** Everything a request handler needs; built once at startup, replaced piecemeal in tests. */
class Services(
    val config: AppConfig,
    val db: DataSource,
    val clock: Clock = Clock.systemUTC(),
    val limiter: RateLimiter = config.redisUrl?.let { com.smartcart.server.security.FailSafeRateLimiter(RedisRateLimiter(it), InMemoryRateLimiter(clock), clock) } ?: InMemoryRateLimiter(clock),
    val idempotency: IdempotencyStore = config.redisUrl?.let { com.smartcart.server.security.FailSafeIdempotencyStore(RedisIdempotencyStore(it), InMemoryIdempotencyStore(clock), clock) } ?: InMemoryIdempotencyStore(clock),
    val mailer: Mailer = OutboxMailer(db),
    val passwords: Passwords = Passwords(),
    val intentModel: IntentModel = if (config.aiLiveCalls) AnthropicIntentModel() else RuleBasedIntentModel(),
) {
    init {
        // The outbox stores recovery codes in the database: a development convenience only.
        require(config.env != Env.PROD || mailer !is OutboxMailer) { "configure a real Mailer for production" }
    }

    val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT).also { m ->
        // 5.6: Redis failures fall back to this instance's memory; count them (alert SmartCartRedisFallback).
        val fallbacks = m.counter("smartcart_redis_fallback_total")
        (limiter as? com.smartcart.server.security.FailSafeRateLimiter)?.guard?.onFallback = { fallbacks.increment() }
        (idempotency as? com.smartcart.server.security.FailSafeIdempotencyStore)?.guard?.onFallback = { fallbacks.increment() }
    }
    val secrets: Secrets = config.secretKey?.let { Secrets(Base64.getDecoder().decode(it)) } ?: Secrets.random()
    val ipHasher = IpHasher(secrets.subKey("ip"))
    val tokens = Tokens(
        config.jwtPrivateKey?.let { SigningKeys.fromBase64(it, config.jwtPublicKey!!) } ?: SigningKeys.generate(),
        clock,
    )
    val audit = Audit(db, metrics)
    private val meRepo = MeRepository(db).also { r ->
        // 5.5: the data-request backlog (exports owed within 7 days, deletions within 30).
        io.micrometer.core.instrument.Gauge.builder("smartcart_data_requests_pending") { r.pendingStats().first.toDouble() }.register(metrics)
        io.micrometer.core.instrument.Gauge.builder("smartcart_data_requests_oldest_pending_seconds") {
            r.pendingStats().second?.let { java.time.Duration.between(it, clock.instant()).seconds.toDouble() } ?: 0.0
        }.register(metrics)
    }
    val flags = Flags(db, clock, Duration.ofSeconds(config.flagCacheSeconds)).also { it.seed(Flags.catalogue()) }
    val providerApprovals = ProviderApprovals(db)
    val providers = ProviderService(flags, providerApprovals, meRepo, config.requireProviderApproval)
    val activity = ActivityLog(meRepo)
    val auth = AuthService(AuthRepository(db), passwords, tokens, limiter, secrets, mailer, audit, clock, activity).also { a ->
        // Registered up front so alerts start from zero.
        listOf(MailTemplate.PASSWORD_RESET_CODE, MailTemplate.USER_ID_REMINDER, MailTemplate.EMAIL_VERIFICATION_CODE)
            .forEach { t -> metrics.counter("smartcart_mail_failures_total", "template", t.name.lowercase()) }
        a.onMailFailure = { t -> metrics.counter("smartcart_mail_failures_total", "template", t.name.lowercase()).increment() }
    }
    val me = MeService(meRepo, auth, activity, limiter, audit, clock)
    val dataRequests = DataRequestProcessor(meRepo, mailer, activity, audit, clock)
    val gateway = ClaudeGateway(intentModel, flags, limiter, metrics, dailyCallCap = config.aiDailyCallCap, clock = clock)
    val chat = ChatService(ChatRepository(db), gateway, me, flags, limiter, clock).also { c ->
        dataRequests.onErase("chat") { userId -> c.deleteAll(userId) }
        dataRequests.onExport("chats") { userId -> c.exportAll(userId) }
    }
    // Phase 4 data is held in memory in development; it is exported and erased like the rest (5.1).
    val phase4 = Phase4Stubs(db, flags, providers, me, limiter, clock, secrets, metrics).also { p ->
        dataRequests.onErase("history") { userId -> p.eraseHistory(userId) }
        dataRequests.onErase("account") { userId -> p.eraseAll(userId) }
        dataRequests.onExport("order_history") { userId -> p.exportHistory(userId) }
        dataRequests.onExport("cart_tasks") { userId -> p.exportTasks(userId) }
    }
}

fun main() {
    val config = AppConfig.fromEnv()
    val pool = Database.pool(config.db)
    Database.migrate(pool)
    val services = Services(config, pool)
    embeddedServer(Netty, port = config.port, host = config.host) {
        module(services)
        // Background worker for export/deletion requests.
        val worker = launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { services.dataRequests.processPending() }
                runCatching { services.chat.purgeExpired() }
                runCatching { services.phase4.purgeExpired() }
                delay(30_000)
            }
        }
        monitor.subscribe(ApplicationStopped) { worker.cancel(); pool.close() }
    }.start(wait = true)
}

fun Application.module(services: Services) {
    installHttp()
    install(MicrometerMetrics) {
        registry = services.metrics
        // 5.5: histogram buckets, so latency alerts and dashboards can use percentiles across instances.
        distributionStatisticConfig = io.micrometer.core.instrument.distribution.DistributionStatisticConfig.builder().percentilesHistogram(true).build()
    }
    installAuthentication(services)

    routing {
        configRoutes(services)
        authRoutes(services)
        meRoutes(services)
        providerRoutes(services)
        chatRoutes(services)
        stubRoutes(services)
        adminRoutes(services)

        // Operational endpoints: not part of the public contract.
        // CR-006: Android App Links. Only served once configured (a domain and the release signing key).
        get("/.well-known/assetlinks.json") {
            val links = services.config.appLinks?.let(::assetLinks) ?: return@get call.respondText("", ContentType.Application.Json, io.ktor.http.HttpStatusCode.NotFound)
            call.respondText(links, ContentType.Application.Json)
        }
        get("/healthz") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }
        get("/readyz") {
            val ready = Database.isReady(services.db)
            call.respondText(
                if (ready) """{"status":"ready"}""" else """{"status":"unavailable"}""",
                ContentType.Application.Json,
                if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
            )
        }
        if (services.config.metricsEnabled) {
            get("/metrics") { call.respondText(services.metrics.scrape(), ContentType.parse("text/plain; version=0.0.4")) }
        }
    }
}

/**
 * "package:FP[,FP…][;package:FP…]" → the Digital Asset Links statement Android checks before treating
 * https handoff links as SmartCart's own (CR-006). Fingerprints are SHA-256, colon-separated hex.
 */
internal fun assetLinks(config: String): String {
    val fp = Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$")
    val entries = config.split(";").map { it.trim() }.filter { it.isNotEmpty() }.map { e ->
        val pkg = e.substringBefore(":").trim()
        val prints = e.substringAfter(":").split(",").map { it.trim().uppercase() }
        require(Regex("^[a-zA-Z][\\w.]*$").matches(pkg) && prints.isNotEmpty() && prints.all(fp::matches)) { "SMARTCART_APP_LINKS is malformed" }
        kotlinx.serialization.json.buildJsonObject {
            put("relation", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("delegate_permission/common.handle_all_urls"))))
            put("target", kotlinx.serialization.json.buildJsonObject {
                put("namespace", kotlinx.serialization.json.JsonPrimitive("android_app"))
                put("package_name", kotlinx.serialization.json.JsonPrimitive(pkg))
                put("sha256_cert_fingerprints", kotlinx.serialization.json.JsonArray(prints.map(::JsonPrimitiveOf)))
            })
        }
    }
    return kotlinx.serialization.json.JsonArray(entries).toString()
}

private fun JsonPrimitiveOf(s: String) = kotlinx.serialization.json.JsonPrimitive(s)
