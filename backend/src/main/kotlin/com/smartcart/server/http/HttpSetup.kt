package com.smartcart.server.http

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.slf4j.LoggerFactory
import java.util.UUID

const val CORRELATION_HEADER = "X-Correlation-Id"

/** Wire format shared with the app: snake_case, nulls written, unknown request fields rejected. */
@OptIn(ExperimentalSerializationApi::class)
val ApiJson = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = false
}

private val log = LoggerFactory.getLogger("com.smartcart.server.http")
private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

fun ApplicationCall.correlationId(): String = callId ?: "unknown"

fun Application.installHttp() {
    install(ContentNegotiation) { json(ApiJson) }

    install(CallId) {
        // The client's X-Correlation-Id (a UUID) ties app logs to server logs; anything else is replaced.
        retrieveFromHeader(CORRELATION_HEADER)
        generate { UUID.randomUUID().toString() }
        verify { UUID_RE.matches(it) }
        replyToHeader(CORRELATION_HEADER)
    }

    install(CallLogging) {
        callIdMdc("correlation_id")
        filter { !it.request.path().startsWith("/healthz") && !it.request.path().startsWith("/metrics") }
    }

    install(DefaultHeaders) {
        // API responses carry personal data: never cache them anywhere.
        header(HttpHeaders.CacheControl, "no-store")
        header("X-Content-Type-Options", "nosniff")
    }

    install(StatusPages) {
        exception<ApiException> { call, e ->
            e.rateLimit?.let { d ->
                call.response.header("RateLimit-Limit", d.limit.toString())
                call.response.header("RateLimit-Remaining", d.remaining.toString())
                call.response.header("RateLimit-Reset", d.resetSeconds.toString())
            }
            // A message set on the exception (e.g. CR-008's "password changed on another device") replaces the default.
            call.respondError(e.code, e.fieldErrors, e.retryAfterSeconds, e.message?.takeIf { it != e.code.wire })
        }
        exception<BadRequestException> { call, _ -> call.respondError(ErrorCode.VALIDATION_FAILED) }
        exception<SerializationException> { call, _ -> call.respondError(ErrorCode.VALIDATION_FAILED) }
        exception<Throwable> { call, e ->
            // 5.6: the database unreachable (pool timeout, connection refused or lost) is an outage, not a bug:
            // answer 503 with a retry time so apps back off, and log it as such.
            if (e.isDatabaseUnavailable()) {
                log.error("Database unavailable: {}", e.javaClass.simpleName)
                call.respondError(ErrorCode.SERVICE_UNAVAILABLE, retryAfterSeconds = 5)
                return@exception
            }
            log.error("Unhandled error", e)
            call.respondError(ErrorCode.INTERNAL_ERROR)
        }
        status(HttpStatusCode.NotFound) { call, _ -> call.respondError(ErrorCode.NOT_FOUND) }
        status(HttpStatusCode.MethodNotAllowed) { call, _ -> call.respondError(ErrorCode.NOT_FOUND) }
        status(HttpStatusCode.UnsupportedMediaType) { call, _ -> call.respondError(ErrorCode.VALIDATION_FAILED) }
    }
}

/** The database couldn't be reached (pool timeout, connection refused or lost): an outage, answered as 503 (5.6). */
fun Throwable.isDatabaseUnavailable(): Boolean = generateSequence(this) { it.cause }.any {
    it is java.sql.SQLTransientConnectionException || (it is java.sql.SQLException && it.sqlState?.startsWith("08") == true)
}

suspend fun ApplicationCall.respondError(code: ErrorCode, fieldErrors: List<FieldError>? = null, retryAfterSeconds: Int? = null, message: String? = null) {
    if (retryAfterSeconds != null) response.header(HttpHeaders.RetryAfter, retryAfterSeconds.toString())
    val body = ErrorEnvelope(ErrorBody(code.wire, message ?: code.message, correlationId(), retryAfterSeconds, fieldErrors))
    respond(code.status, TextContent(ApiJson.encodeToString(ErrorEnvelope.serializer(), body), io.ktor.http.ContentType.Application.Json.withCharset(Charsets.UTF_8)))
}
