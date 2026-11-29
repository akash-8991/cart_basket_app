package com.smartcart.server.security

import com.smartcart.server.chat.allowAi
import com.smartcart.server.chat.newChat
import com.smartcart.server.chat.say
import com.smartcart.server.providers.approve
import com.smartcart.server.providers.setFlag
import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.errorCode
import com.smartcart.server.support.loginBody
import com.smartcart.server.support.postJson
import com.smartcart.server.support.putJson
import com.smartcart.server.support.register
import com.smartcart.server.support.registerBody
import com.smartcart.server.support.testServices
import com.smartcart.server.support.tokenPair
import com.smartcart.server.support.withApp
import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * Phase 5.6 (audit §5.3, §17.4 credential stuffing): each row of the audit's rate-limit table, checked at its
 * boundary — the last allowed attempt passes, the next is refused with `rate_limited` and a Retry-After header.
 * Per-IP limits are deliberately looser than the audit suggests (CGNAT, D-043), so they aren't tested here.
 */
class RateLimitMatrixTest {
    private val key get() = UUID.randomUUID().toString()
    private val clock = MutableClock()

    private suspend fun HttpResponse.assertLimited(what: String) {
        assertEquals("rate_limited", errorCode(), "$what: ${bodyAsText()}")
        assertEquals(429, status.value, what)
        assertNotNull(headers["Retry-After"], "$what: Retry-After")
    }

    private suspend fun HttpResponse.assertNotLimited(what: String) = assertNotEquals("rate_limited", errorCode(), what)

    @Test fun signInPerDeviceIs20In15Minutes() = withApp(testServices(clock = clock)) {
        repeat(20) { i -> client.postJson("/v1/auth/login", loginBody("nobody.$i", "wrong password 123", deviceId = "dev-x")).assertNotLimited("attempt ${i + 1}") }
        client.postJson("/v1/auth/login", loginBody("nobody.21", "wrong password 123", deviceId = "dev-x")).assertLimited("the 21st")
        clock.advance(Duration.ofMinutes(16))
        client.postJson("/v1/auth/login", loginBody("nobody.22", "wrong password 123", deviceId = "dev-x")).assertNotLimited("after 15 minutes")
    }

    @Test fun anAccountLocksAfter5FailuresIn15Minutes() = withApp(testServices(clock = clock)) {
        client.register()
        repeat(5) { client.postJson("/v1/auth/login", loginBody(password = "wrong password 123", deviceId = "dev-$it")) }
        val sixth = client.postJson("/v1/auth/login", loginBody(deviceId = "dev-9"))
        assertEquals("account_locked", sixth.errorCode(), "even the right password waits: ${sixth.bodyAsText()}")
    }

    @Test fun accountCreationPerDeviceIs3AnHour() = withApp(testServices(clock = clock)) {
        repeat(3) { i -> assertEquals(201, client.postJson("/v1/auth/register", registerBody("user.$i", "u$i@example.com", deviceId = "dev-r"), key).status.value) }
        client.postJson("/v1/auth/register", registerBody("user.3", "u3@example.com", deviceId = "dev-r"), key).assertLimited("the 4th account from one device")
    }

    @Test fun sessionRefreshPerDeviceIs30AnHour() = withApp(testServices(clock = clock)) {
        var refresh = client.register().tokens.refreshToken
        repeat(30) { i ->
            val r = client.postJson("/v1/auth/refresh", """{"refresh_token":"$refresh","device_id":"dev-1"}""")
            assertEquals(200, r.status.value, "refresh ${i + 1}: ${r.bodyAsText()}")
            refresh = r.tokenPair().refreshToken
        }
        client.postJson("/v1/auth/refresh", """{"refresh_token":"$refresh","device_id":"dev-1"}""").assertLimited("the 31st refresh")
    }

    @Test fun accountRecoveryIs5AnHourPerEmail() = withApp(testServices(clock = clock)) {
        client.register()
        fun body(dev: String) = """{"full_name":"Somebody","email":"priya@example.com","device":${com.smartcart.server.support.device(dev)}}"""
        repeat(5) { client.postJson("/v1/auth/recover", body("dev-$it")).assertNotLimited("attempt ${it + 1}") }
        client.postJson("/v1/auth/recover", body("dev-9")).assertLimited("the 6th for one email")
    }

    @Test fun chatIs60MessagesAnHour() = withApp(testServices(clock = clock)) {
        val t = client.register().tokens.accessToken
        client.allowAi(t)
        val chat = client.newChat(t)
        repeat(60) { i ->
            if (i > 0 && i % 25 == 0) clock.advance(Duration.ofSeconds(61)) // stay under the 30-a-minute burst limit
            client.say(t, chat, "2 x eggs").assertNotLimited("message ${i + 1}")
        }
        client.say(t, chat, "2 x eggs").assertLimited("the 61st message in an hour")
    }

    private suspend fun HttpClient.unlockAutomation(t: String) {
        setFlag("automation.global.enabled", true); setFlag("provider.blinkit.enabled", true); approve("blinkit")
        putJson("/v1/me/consents/automation.blinkit", """{"granted":true,"version":"2026-11"}""", t)
    }

    private suspend fun HttpClient.quote(t: String) = postJson(
        "/v1/comparison/quotes",
        """{"category":"grocery","cart_lines":[{"line_id":"x1","name":"Eggs","quantity":2,"size":"12 pack"}],"eligible_providers":["blinkit","bigbasket"],"objective":"lowest_total"}""",
        key, t,
    )

    @Test fun comparisonsAre30AnHour() = withApp(testServices(clock = clock)) {
        val t = client.register().tokens.accessToken
        repeat(30) { client.quote(t).assertNotLimited("comparison ${it + 1}") }
        client.quote(t).assertLimited("the 31st comparison")
    }

    @Test fun cartTasksAre10AnHour() = withApp(testServices(clock = clock)) {
        val t = client.register().tokens.accessToken
        client.unlockAutomation(t)
        suspend fun task(): HttpResponse {
            val q = Regex("\"quote_id\":\"([^\"]+)\"").find(client.quote(t).bodyAsText())!!.groupValues[1]
            client.postJson("/v1/comparison/quotes/$q/confirm", """{"provider":"blinkit","acknowledged_switch":true}""", key, t)
            return client.postJson("/v1/cart-tasks", """{"quote_id":"$q","provider":"blinkit","task_type":"add_to_cart"}""", key, t)
        }
        repeat(10) { assertEquals(201, task().status.value, "task ${it + 1}") }
        task().assertLimited("the 11th task in an hour")
    }

    @Test fun historyImportsAre2ADayPerProvider() = withApp(testServices(clock = clock)) {
        val t = client.register().tokens.accessToken
        client.setFlag("history.import.enabled", true)
        listOf("blinkit", "zomato").forEach { client.putJson("/v1/me/consents/history.$it", """{"granted":true,"version":"2026-11"}""", t) }
        fun body(p: String) = """{"providers":["$p"],"fields":["order_date","amounts"],"upload_mode":"device_only"}"""
        repeat(2) { client.postJson("/v1/history/import", body("blinkit"), key, t).assertNotLimited("import ${it + 1}") }
        client.postJson("/v1/history/import", body("blinkit"), key, t).assertLimited("a 3rd Blinkit import today")
        client.postJson("/v1/history/import", body("zomato"), key, t).assertNotLimited("Zomato has its own allowance")
    }
}
