package com.smartcart.server.auth

import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.PASSWORD
import com.smartcart.server.support.assertContract
import com.smartcart.server.support.device
import com.smartcart.server.support.errorCode
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.loginBody
import com.smartcart.server.support.postJson
import com.smartcart.server.support.register
import com.smartcart.server.support.registerBody
import com.smartcart.server.support.testServices
import com.smartcart.server.support.withApp
import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CR-008: no email. An account is recovered with the full name and email given at sign-up (accepted risk A-18):
 * the person learns their user ID and sets a new password with a single-use token, which signs out every other
 * device. Limits and lockout bound guessing.
 */
class RecoveryTest {
    private val key get() = UUID.randomUUID().toString()
    private val clock = MutableClock()
    private suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private fun recover(name: String, email: String, dev: String = "dev-2") = """{"full_name":"$name","email":"$email","device":${device(dev)}}"""
    private fun setPassword(token: String, pw: String, dev: String = "dev-2") = """{"recovery_token":"$token","new_password":"$pw","device":${device(dev)}}"""

    private suspend fun HttpClient.recoverOk(name: String = "Priya Kumar", email: String = "priya@example.com", dev: String = "dev-2"): List<JsonObject> {
        val r = postJson("/v1/auth/recover", recover(name, email, dev)).assertContract("POST", "/v1/auth/recover")
        assertEquals(200, r.status.value, r.bodyAsText())
        return r.obj()["accounts"]!!.jsonArray.map { it.jsonObject }
    }

    @Test fun theNameAndEmailGivenAtSignUpRecoverTheAccount() = withApp(testServices(clock = clock)) {
        client.register()
        // Spaces and case don't matter.
        val found = client.recoverOk("  priya   KUMAR ", "Priya@Example.com")
        assertEquals(listOf("priya.k"), found.map { it.s("user_id") }, "the user ID is shown")
        assertTrue(Regex("^[A-Za-z0-9_-]{43}$").matches(found.single().s("recovery_token")))
    }

    @Test fun aWrongNameAndAnUnknownEmailAnswerTheSame() = withApp(testServices(clock = clock)) {
        client.register()
        val wrongName = client.postJson("/v1/auth/recover", recover("Priya Sharma", "priya@example.com")).assertContract("POST", "/v1/auth/recover")
        val unknown = client.postJson("/v1/auth/recover", recover("Priya Kumar", "nobody@example.com"), ).assertContract("POST", "/v1/auth/recover")
        assertEquals(401, wrongName.status.value)
        assertEquals(wrongName.status.value, unknown.status.value)
        assertEquals("invalid_credentials", wrongName.errorCode())
        assertEquals(wrongName.obj()["error"]!!.jsonObject.s("message"), unknown.obj()["error"]!!.jsonObject.s("message"))
    }

    @Test fun everyAccountWithThatNameAndEmailIsListed() = withApp(testServices(clock = clock)) {
        client.register()
        client.postJson("/v1/auth/register", registerBody("priya.work", "priya@example.com", deviceId = "dev-3"), key)
        client.postJson("/v1/auth/register", registerBody("someone.else", "priya@example.com", deviceId = "dev-4", fullName = "Someone Else"), key)
        assertEquals(listOf("priya.k", "priya.work"), client.recoverOk().map { it.s("user_id") }, "same email, but only the matching name")
    }

    @Test fun aNewPasswordSignsInHereAndSignsOutEveryOtherDevice() = withApp(testServices(clock = clock)) {
        val first = client.register()
        val token = client.recoverOk().single().s("recovery_token")
        val r = client.postJson("/v1/auth/recover/password", setPassword(token, "a whole new passphrase", "dev-2")).assertContract("POST", "/v1/auth/recover/password")
        assertEquals(200, r.status.value, r.bodyAsText())
        val fresh = r.obj()
        assertEquals("priya.k", fresh.s("user_id"))

        // The old device is signed out and told why on its next refresh.
        val refresh = client.postJson("/v1/auth/refresh", """{"refresh_token":"${first.tokens.refreshToken}","device_id":"dev-1"}""")
        assertEquals("session_expired", refresh.errorCode())
        assertTrue("changed on another device" in refresh.obj()["error"]!!.jsonObject.s("message"))
        assertEquals("invalid_credentials", client.postJson("/v1/auth/login", loginBody()).errorCode(), "the old password is gone")
        assertEquals(200, client.postJson("/v1/auth/login", loginBody(password = "a whole new passphrase", deviceId = "dev-5")).status.value)
        assertTrue("other devices were signed out" in client.getAuthed("/v1/me/activity", fresh["tokens"]!!.jsonObject.s("access_token")).bodyAsText())

        // The token works once.
        assertEquals("invalid_credentials", client.postJson("/v1/auth/recover/password", setPassword(token, "yet another passphrase")).errorCode())
    }

    @Test fun tokensLastTenMinutesAndANewerOneReplacesTheOlder() = withApp(testServices(clock = clock)) {
        client.register()
        val older = client.recoverOk().single().s("recovery_token")
        val newer = client.recoverOk().single().s("recovery_token")
        assertEquals("invalid_credentials", client.postJson("/v1/auth/recover/password", setPassword(older, "a whole new passphrase")).errorCode(), "replaced")
        clock.advance(Duration.ofMinutes(11))
        assertEquals("invalid_credentials", client.postJson("/v1/auth/recover/password", setPassword(newer, "a whole new passphrase")).errorCode(), "expired")
    }

    @Test fun aWeakPasswordIsRefusedWithoutSpendingTheToken() = withApp(testServices(clock = clock)) {
        client.register()
        val token = client.recoverOk().single().s("recovery_token")
        assertEquals("weak_password", client.postJson("/v1/auth/recover/password", setPassword(token, "priya.k123456")).errorCode())
        assertEquals(200, client.postJson("/v1/auth/recover/password", setPassword(token, "a whole new passphrase")).status.value, "the token still works")
    }

    @Test fun fiveAttemptsAnHourPerEmailThenAnHoursLock() = withApp(testServices(clock = clock)) {
        client.register()
        repeat(5) { i -> client.postJson("/v1/auth/recover", recover("Wrong Name $i", "priya@example.com", "dev-$i")) }
        val locked = client.postJson("/v1/auth/recover", recover("Priya Kumar", "priya@example.com", "dev-9"))
        assertEquals("rate_limited", locked.errorCode(), "even the right name waits: ${locked.bodyAsText()}")
        assertEquals("3600", locked.headers["Retry-After"])
        clock.advance(Duration.ofMinutes(61))
        assertEquals(listOf("priya.k"), client.recoverOk(dev = "dev-10").map { it.s("user_id") })
    }

    @Test fun theOldEmailOperationsAreGone() = withApp {
        for (path in listOf("/v1/auth/forgot-password", "/v1/auth/forgot-user-id", "/v1/auth/reset-password", "/v1/auth/verify-email", "/v1/auth/verify-email/resend")) {
            assertEquals(404, client.postJson(path, "{}").status.value, path)
        }
        assertTrue(PASSWORD.isNotEmpty())
    }
}
