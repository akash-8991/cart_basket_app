package com.smartcart.server

import com.smartcart.server.chat.allowAi
import com.smartcart.server.chat.newChat
import com.smartcart.server.chat.say
import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.assertContract
import com.smartcart.server.support.errorCode
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.login
import com.smartcart.server.support.postJson
import com.smartcart.server.support.putJson
import com.smartcart.server.support.register
import com.smartcart.server.support.testServices
import com.smartcart.server.support.withApp
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** CR-003 (backend): email verification, terms/privacy re-acceptance, consents tied to their text version. */
class Cr003Test {
    @Test fun termsAndPrivacyAreAcceptedNeverWithdrawnAndOnlyInTheCurrentVersion() = withApp {
        val t = client.register().tokens.accessToken
        assertEquals(200, client.putJson("/v1/me/consents/terms", """{"granted":true,"version":"2026-11"}""", t).assertContract("PUT", "/v1/me/consents/{consentKey}").status.value)
        assertEquals("validation_failed", client.putJson("/v1/me/consents/terms", """{"granted":false,"version":"2026-11"}""", t).errorCode())
        assertEquals("validation_failed", client.putJson("/v1/me/consents/privacy", """{"granted":true,"version":"2025-01"}""", t).errorCode())
    }

    @Test fun grantsForOutdatedConsentTextsStopCounting() = withApp { s ->
        val t = client.register().tokens.accessToken
        client.allowAi(t)
        client.putJson("/v1/me/consents/automation.blinkit", """{"granted":true,"version":"2026-11"}""", t)
        assertFalse("\"degraded\":true" in client.say(t, client.newChat(t), "Milk and eggs").bodyAsText())

        // The consent texts change: grants given for the old texts no longer count anywhere.
        s.db.connection.use { it.createStatement().execute("update consents set version = '2026-10'") }
        assertTrue("\"degraded\":true" in client.say(t, client.newChat(t), "Milk and eggs").bodyAsText(), "AI consent must be given again")
        val blinkit = Regex("\\{\"key\":\"blinkit\".*?\"consent\":\\{\"automation\":(true|false)").find(client.getAuthed("/v1/providers", t).bodyAsText())!!.groupValues[1]
        assertEquals("false", blinkit)
    }
}
