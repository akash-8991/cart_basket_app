package com.smartcart.app

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smartcart.app.feature.auth.LoginScreen
import com.smartcart.app.feature.auth.RecoverAccountScreen
import com.smartcart.app.feature.auth.RegisterScreen
import com.smartcart.app.feature.settings.PrivacyScreen
import com.smartcart.app.security.InMemoryTokenStore
import com.smartcart.app.ui.AppNavHost
import com.smartcart.app.ui.common.LocalAppContainer
import com.smartcart.data.ApiResult
import com.smartcart.data.mock.MockConfig
import com.smartcart.data.mock.RecoveryScenario
import com.smartcart.data.mock.SessionRestoreScenario
import com.smartcart.designsystem.SmartCartTheme
import com.smartcart.model.AccountState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * CR-008 in the app: no email. Sign-up asks for the full name; the name and email recover the account (user ID
 * shown, new password set here, other devices signed out and told why); exports are saved to the phone through
 * the system's save dialog. Shared: JVM and device.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class Cr008UiTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private fun s(id: Int, vararg args: Any) = ctx.getString(id, *args)

    private fun container(cfg: MockConfig = MockConfig(latencyMs = 0), tokens: InMemoryTokenStore = InMemoryTokenStore()) =
        AppContainer(null, TestFixtures.source(), cfg, tokens)

    private fun show(c: AppContainer, content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(LocalAppContainer provides c) { SmartCartTheme(darkTheme = false) { content() } }
    }

    private fun waitForText(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    private fun gone(text: String) = rule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    private fun type(label: String, text: String) = rule.onNode(hasText(label) and hasSetTextAction()).performScrollTo().performTextInput(text)

    @Test fun signUpAsksForTheFullNameAndSaysEmailIsNeverSent() {
        val c = container()
        var done = false
        show(c) { RegisterScreen(onDone = { done = true }, onBack = {}, onLogin = {}) }
        waitForText(s(R.string.register_email_hint))
        type(s(R.string.auth_user_id), "priya.k")
        type(s(R.string.auth_email), "priya@example.com")
        type(s(R.string.auth_password), "correct horse battery")
        type(s(R.string.register_confirm_password), "correct horse battery")
        rule.onNodeWithText(s(R.string.register_terms)).performScrollTo().performClick()
        rule.onNode(hasText(s(R.string.register_submit)) and hasClickAction()).performScrollTo().performClick() // the title says it too
        waitForText(s(R.string.problem_full_name_required))
        assertFalse("nothing is sent without a name", done)

        type(s(R.string.register_full_name), "Priya Kumar")
        rule.onNode(hasText(s(R.string.register_submit)) and hasClickAction()).performScrollTo().performClick()
        rule.waitUntil(5_000) { done }
        assertEquals(AccountState.SignedIn("priya.k"), c.auth.state.value)
    }

    @Test fun signInOffersOneRecoverAccountLink() {
        var recover = false
        show(container()) { LoginScreen(onSignedIn = {}, onRecover = { recover = true }, onBack = {}) }
        rule.onNodeWithText(s(R.string.login_recover)).performClick()
        assertTrue(recover)
    }

    @Test fun theNameAndEmailShowTheUserIdAndANewPasswordSignsInHere() {
        val c = container()
        val before = runBlocking { (c.auth.sessions() as ApiResult.Success).value.size }
        var signedIn = false
        show(c) { RecoverAccountScreen(onSignedIn = { signedIn = true }, onSignIn = {}, onBack = {}) }
        type(s(R.string.auth_full_name_given), "Priya Kumar")
        type(s(R.string.auth_registered_email), "priya@example.com")
        rule.onNodeWithText(s(R.string.recover_submit)).performClick()

        waitForText(s(R.string.recover_user_id, "priya.k"))
        rule.onNodeWithText(s(R.string.recover_set_password_for, "priya.k")).performClick()
        waitForText(s(R.string.reset_for, "priya.k"))
        type(s(R.string.reset_new_password), "a whole new passphrase")
        type(s(R.string.register_confirm_password), "a whole new passphrase")
        rule.onNodeWithText(s(R.string.reset_submit)).performClick()

        rule.waitUntil(5_000) { signedIn }
        assertEquals(AccountState.SignedIn("priya.k"), c.auth.state.value)
        val after = runBlocking { (c.auth.sessions() as ApiResult.Success).value }
        assertTrue("other devices are signed out", after.size < before && after.all { it.current })
    }

    @Test fun noMatchSaysSoWithoutSayingWhichDetailWasWrong() {
        show(container(MockConfig(latencyMs = 0, recovery = RecoveryScenario.NO_MATCH))) { RecoverAccountScreen({}, {}, {}) }
        type(s(R.string.auth_full_name_given), "Priya Sharma")
        type(s(R.string.auth_registered_email), "priya@example.com")
        rule.onNodeWithText(s(R.string.recover_submit)).performClick()
        waitForText(s(R.string.recover_no_match))
        assertTrue(gone("priya.k"))
    }

    @Test fun anExpiredRecoveryStartsAgain() {
        show(container(MockConfig(latencyMs = 0, recovery = RecoveryScenario.EXPIRED_TOKEN))) { RecoverAccountScreen({}, {}, {}) }
        type(s(R.string.auth_full_name_given), "Priya Kumar")
        type(s(R.string.auth_registered_email), "priya@example.com")
        rule.onNodeWithText(s(R.string.recover_submit)).performClick()
        waitForText(s(R.string.recover_set_password_for, "priya.k"))
        rule.onNodeWithText(s(R.string.recover_set_password_for, "priya.k")).performClick()
        type(s(R.string.reset_new_password), "a whole new passphrase")
        type(s(R.string.register_confirm_password), "a whole new passphrase")
        rule.onNodeWithText(s(R.string.reset_submit)).performClick()
        waitForText(s(R.string.reset_expired))
        rule.onNodeWithText(s(R.string.reset_start_again)).performClick()
        waitForText(s(R.string.recover_intro))
    }

    @Test fun aDeviceSignedOutByRecoveryElsewhereIsToldWhy() {
        val tokens = InMemoryTokenStore().apply { save("priya.k", "rt-old", remember = true) }
        val c = container(MockConfig(latencyMs = 0, sessionRestore = SessionRestoreScenario.PASSWORD_CHANGED_ELSEWHERE), tokens)
        show(c) { AppNavHost(pendingLink = MutableStateFlow(null), consumeLink = {}) }
        rule.onNodeWithText(s(R.string.unlock_continue)).performClick()
        waitForText(s(R.string.signed_out_elsewhere_title))
        rule.onNodeWithText(s(R.string.login_recover)).assertExists()
        assertEquals(AccountState.SignedOut, c.auth.state.value)
    }

    @Test fun aReadyExportIsSavedToThePhoneThroughTheSystemDialog() {
        val c = container()
        runBlocking {
            c.auth.register("priya.k", "Priya Kumar", "priya@example.com", "correct horse battery")
            // "Prepare my data" with the password. (The step-up dialog itself never settles under Robolectric, so it
            // isn't driven here; the request it makes is.)
            assertTrue(c.account.export("correct horse battery") is ApiResult.Success)
        }
        val target = File(ctx.cacheDir, "export-test.json").apply { delete() }
        var suggested: String? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                suggested = input as String
                dispatchResult(requestCode, Uri.fromFile(target))
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        rule.setContent {
            CompositionLocalProvider(LocalAppContainer provides c, LocalActivityResultRegistryOwner provides owner) {
                SmartCartTheme(darkTheme = false) { PrivacyScreen(onBack = {}, onOrders = {}) }
            }
        }
        waitForText(s(R.string.privacy_export_save))
        rule.onNodeWithText(s(R.string.privacy_export_save)).performScrollTo().performClick()
        waitForText(s(R.string.privacy_export_saved))
        assertTrue("suggested name: $suggested", suggested!!.startsWith("smartcart-data-") && suggested!!.endsWith(".json"))
        val saved = target.readText()
        assertTrue(saved, "\"user_id\": \"priya.k\"" in saved && "\"full_name\": \"Priya Kumar\"" in saved)
    }
}
