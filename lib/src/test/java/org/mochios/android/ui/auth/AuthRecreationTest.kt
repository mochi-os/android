// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import android.accounts.AccountManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.MochiError
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.ui.AuthStage
import org.mochios.android.ui.LeaveSignIn
import org.mochios.android.ui.SignInStage
import org.mochios.android.ui.rememberSigningIn
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * The sign-in flow outliving its activity being recreated, as a rotation, a
 * theme change or a window resized recreates it: the view model survives, and
 * the flow keeps the step it is at and what it holds there - a pending
 * network sign-in, the email typed, the account's methods, the identity step -
 * where only entering the flow afresh starts it again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowCleartextPolicy::class])
class AuthRecreationTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var model: AuthViewModel
    private lateinit var restoration: StateRestorationTester

    private val held = "Enter your email address to finish signing in with Mastodon."

    @Before
    fun begin() {
        AppContext.set(context)
        FakeKeystore.install()
        server = MockWebServer()
        server.start()
        ShadowCleartextPolicy.hosts = setOf(server.hostName)
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        session = SessionManager(context)
        runBlocking { session.signOut(session.occupant().session) }
        model = fresh(saved)
        server.enqueue(MockResponse().setBody("""{"email": true, "oauth": {"mastodon": true}}"""))
        model.updateServerUrl(server.url("/").toString().trimEnd('/'))
        model.validateServer()
        until { model.uiState.value.serverValidated }
        server.takeRequest(5, TimeUnit.SECONDS)
        restoration = StateRestorationTester(rule)
    }

    /** What the activity saves for the view model, as the system keeps it for a process it ends. */
    private var saved = SavedStateHandle()

    /** A view model of its own over the server, as each process makes one, over [state]. */
    private fun fresh(state: SavedStateHandle = SavedStateHandle()): AuthViewModel {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val repository = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        return AuthViewModel(repository, session, PasskeyManager(context, SessionManager(context)), state)
    }

    /**
     * End the process as the system does, keeping what the activity saved:
     * the next process's view model is made over the saved state of the
     * last, whose own work ends.
     */
    private fun restart() {
        val restoring = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        model.viewModelScope.cancel()
        saved = restoring
        model = fresh(restoring)
    }

    @After
    fun end() {
        model.viewModelScope.cancel()
        ShadowCleartextPolicy.hosts = emptySet()
        server.shutdown()
    }

    /** Whether the screen has been set, and is run with the main thread. */
    private var composed = false

    /** Let the main thread, and the screen once set, run until [done], or five seconds have passed. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out at ${model.uiState.value}" }
            shadowOf(Looper.getMainLooper()).idle()
            if (composed) rule.waitForIdle()
            Thread.sleep(10)
        }
    }

    /** The next request the app makes, letting the main thread run meanwhile. */
    private fun take(): RecordedRequest {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            server.takeRequest(10, TimeUnit.MILLISECONDS)?.let { return it }
            shadowOf(Looper.getMainLooper()).idle()
            if (composed) rule.waitForIdle()
            check(System.currentTimeMillis() < deadline) { "no request was made, at ${model.uiState.value}" }
        }
    }

    private fun body(request: RecordedRequest): JsonObject = JsonParser.parseString(request.body.readUtf8()).asJsonObject

    /** Whether the flow is on screen: off, it has been left, as a signed-in app leaves it. */
    private var shown by mutableStateOf(true)

    /** Why the start-up refused the last sign-in, as the host passes it. */
    private var failure by mutableStateOf<MochiError?>(null)

    /** The app's entry into the flow, as the host passes it: a new one each time it shows the flow anew. */
    private var entry by mutableStateOf(1L)

    private fun show() {
        restoration.setContent {
            // Read whether shown or not, so a new entry recomposes the screen.
            val current = entry
            if (shown && !elsewhere) AuthNavigation(onAuthenticated = {}, oauthScheme = "mochi", failure = failure, entry = current, viewModel = model)
        }
        composed = true
        rule.waitForIdle()
    }

    /** The start-up's stage, as the host has it. */
    private var stage by mutableStateOf<AuthStage>(AuthStage.NeedsLogin())

    /** The flow as the host shows it through the sign-in stages, a finished sign-in moving the stage on. */
    private fun host() {
        restoration.setContent {
            val signingIn = rememberSigningIn(stage)
            SignInStage(stage, signingIn, onAuthSuccess = { stage = AuthStage.Bootstrapping }) { signing, onAuthenticated ->
                AuthNavigation(
                    onAuthenticated = onAuthenticated,
                    oauthScheme = "mochi",
                    signingIn = signing,
                    failure = (stage as? AuthStage.NeedsLogin)?.failure,
                    entry = entry,
                    viewModel = model,
                )
            }
        }
        composed = true
        rule.waitForIdle()
    }

    /** Whether the flow's email step is on screen. */
    private fun flowShown() = rule.onAllNodesWithText(context.getString(R.string.auth_login_title)).fetchSemanticsNodes().isNotEmpty()

    /** Recreate the screen, as the activity being recreated does. */
    private fun recreate() {
        restoration.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
    }

    /** Press back, and answer whether the activity is finishing: no step of the flow was left to go back to. */
    private fun back(): Boolean {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        return rule.activity.isFinishing
    }

    /** Sign in with a Mastodon account nobody holds; the exchange's request. */
    private fun pending(): JsonObject {
        model.startOAuth("mastodon", "mochi")
        model.updateNetworkValue("mastodon.example")
        server.enqueue(MockResponse().setBody("""{"url": "https://consent.example/authorize", "nonce": "n1"}"""))
        model.confirmNetworkPrompt()
        take()
        until { model.uiState.value.oauthLaunchUrl == null && !model.uiState.value.isLoading }
        server.enqueue(MockResponse().setBody("""{"pending": true, "network": "mastodon", "token": "pending-token"}"""))
        runBlocking { session.setOAuthReturn("exchange-1", null) }
        val exchange = body(take())
        until { model.uiState.value.networkHeld != null && model.uiState.value.networkPending == null }
        rule.waitForIdle()
        return exchange
    }

    @Test
    fun `a pending network sign-in outlives the activity being recreated`() {
        show()
        val exchange = pending()
        model.updateEmail("alice@example.com")
        rule.waitForIdle()
        rule.onNodeWithText(held).assertExists()

        recreate()
        assertEquals("THE POINT: the network the login joins is still held", "mastodon", model.uiState.value.networkHeld)
        assertEquals("the email typed stays", "alice@example.com", model.uiState.value.email)
        rule.onNodeWithText(held).assertExists("THE POINT: the email step still names it")

        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody("""{"has_identity": true}"""))
        model.updateCode("123456")
        model.verifyCode()
        val login = body(take())
        assertEquals("THE POINT: the login still carries the token", "pending-token", login.get("network")?.asString)
        assertEquals("and the verifier it is bound to", exchange.get("verifier")?.asString, login.get("proof")?.asString)
        // Spent by the login, which the screen hands on.
        until { model.uiState.value.networkHeld == null }
        assertTrue("THE POINT: no email step was stacked again by the recreation", back())
    }

    @Test
    fun `a pending network sign-in outlives the process ending with the flow on screen`() {
        show()
        val exchange = pending()
        rule.onNodeWithText(held).assertExists()

        restart()
        recreate()
        assertTrue("CONTROL: the new process's flow is entered beside its own view model", flowShown())
        assertEquals("THE POINT: the network the login joins is still held", "mastodon", model.uiState.value.networkHeld)
        rule.onNodeWithText(held).assertExists("THE POINT: the email step still names it")

        model.updateEmail("alice@example.com")
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody("""{"has_identity": true}"""))
        model.updateCode("123456")
        model.verifyCode()
        val login = body(take())
        assertEquals("THE POINT: the login still carries the token", "pending-token", login.get("network")?.asString)
        assertEquals("and the verifier it is bound to", exchange.get("verifier")?.asString, login.get("proof")?.asString)
    }

    @Test
    fun `a pending network sign-in a process ended with goes once the app shows a stage of its own`() {
        stage = AuthStage.NeedsLogin()
        restoration.setContent {
            LeaveSignIn(stage, model)
            if (stage is AuthStage.NeedsLogin) {
                AuthNavigation(onAuthenticated = {}, oauthScheme = "mochi", entry = entry, viewModel = model)
            }
        }
        composed = true
        rule.waitForIdle()
        pending()

        // The process ends with the flow on screen, and the next starts at
        // the account choice, as one with accounts on the device does.
        restart()
        assertEquals("CONTROL: the next process's view model holds what was saved", "mastodon", model.uiState.value.networkHeld)
        stage = AuthStage.NeedsAccountChoice(emptyList())
        recreate()
        assertFalse("CONTROL: the flow is not shown", flowShown())

        // The user goes on to sign in afresh, perhaps as someone else.
        entry = 2
        stage = AuthStage.NeedsLogin()
        rule.waitForIdle()
        assertNull("THE POINT: nothing is held", model.uiState.value.networkHeld)
        model.updateEmail("bob@example.com")
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody("""{"has_identity": true}"""))
        model.updateCode("123456")
        model.verifyCode()
        val login = body(take())
        assertNull("THE POINT: the login carries no token", login.get("network"))
    }

    @Test
    fun `the flow entered afresh starts again`() {
        // CONTROL: a pending sign-in left behind by a flow since left, as a
        // sign-out leaves the activity's view model holding it.
        show()
        pending()
        model.updateEmail("alice@example.com")
        rule.waitForIdle()
        shown = false
        rule.waitForIdle()
        assertEquals("CONTROL: held while the flow is away", "mastodon", model.uiState.value.networkHeld)

        entry = 2
        shown = true
        rule.waitForIdle()
        assertNull("THE POINT: entered afresh, no network is held", model.uiState.value.networkHeld)
        assertEquals("", model.uiState.value.email)
    }

    // The activity recreated as the start-up a sign-in began reaches the app,
    // as the account's language applied there recreates it: saved with the
    // flow on screen, restored into the app. What it saved of the flow then
    // waited, unclaimed, for the next sign-in screen.
    @Test
    fun `a flow saved on screen and restored off it is entered afresh at the next sign-in`() {
        val refusal = MochiError.Local(R.string.auth_error_other_server, listOf("other.example"))
        failure = refusal
        show()
        assertEquals("CONTROL: the refusal is told", refusal, model.uiState.value.error)
        model.updateEmail("alice@example.com")
        server.enqueue(MockResponse().setBody("""{"allowed": ["email", "passkey"], "has_passkey": true}"""))
        model.beginLogin()
        take()
        until { model.uiState.value.beginResult != null }
        rule.waitForIdle()

        elsewhere = true
        recreate()
        assertFalse("CONTROL: the flow is not shown", flowShown())
        assertEquals("CONTROL: the view model, kept, still holds the email", "alice@example.com", model.uiState.value.email)

        // Signed out: the flow shown again, for the app's next entry, which
        // the start-up refused in its turn.
        val again = MochiError.Local(R.string.auth_error_other_server, listOf("another.example"))
        failure = again
        elsewhere = false
        entry = 2
        rule.waitForIdle()
        assertTrue("THE POINT: the flow is shown at its email step", flowShown())
        assertEquals("THE POINT: the last user's email is gone", "", model.uiState.value.email)
        assertNull("THE POINT: and the account's methods", model.uiState.value.beginResult)
        assertEquals("THE POINT: the earlier entry's refusal, told, does not silence this one's", again, model.uiState.value.error)
        assertTrue("THE POINT: the email step alone is on the back stack", back())
    }

    @Test
    fun `the account step outlives the activity being recreated, once on the back stack`() {
        show()
        model.updateEmail("alice@example.com")
        server.enqueue(MockResponse().setBody("""{"allowed": ["email", "passkey"], "has_passkey": true}"""))
        model.beginLogin()
        take()
        until { model.uiState.value.beginResult != null }
        rule.waitForIdle()

        recreate()
        assertNotNull("THE POINT: the account's methods are still held", model.uiState.value.beginResult)
        assertEquals("alice@example.com", model.uiState.value.email)

        assertFalse("back goes to the email step", back())
        assertNull(model.uiState.value.beginResult)
        assertEquals("the email typed stays", "alice@example.com", model.uiState.value.email)
        assertTrue("THE POINT: no step was stacked again by the recreation", back())
    }

    @Test
    fun `the identity step outlives the activity being recreated, once on the back stack`() {
        show()
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=half-made; Path=/").setBody("""{"has_identity": false}"""))
        model.updateCode("123456")
        model.verifyCode()
        take()
        until { model.uiState.value.needsIdentity }
        rule.waitForIdle()
        model.updateIdentityName("Ann")
        rule.waitForIdle()
        rule.onNodeWithText(context.getString(R.string.auth_create_identity_title)).assertExists()

        recreate()
        assertTrue("THE POINT: the identity step is still open", model.uiState.value.needsIdentity)
        assertEquals("Ann", model.uiState.value.identityName)
        rule.onNodeWithText(context.getString(R.string.auth_create_identity_title)).assertExists()
        assertTrue("THE POINT: the identity step was not stacked again by the recreation", back())
    }

    @Test
    fun `a finished sign-in keeps the flow and its spinner through the start-up as the activity is recreated`() {
        host()
        model.updateEmail("alice@example.com")
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody("""{"has_identity": true}"""))
        model.updateCode("123456")
        model.verifyCode()
        take()
        until { stage is AuthStage.Bootstrapping }
        assertTrue("CONTROL: the flow stays through the start-up", flowShown())
        assertTrue("CONTROL: its button keeps its spinner", model.uiState.value.isLoading)

        recreate()
        assertTrue("THE POINT: the flow, not a loading screen", flowShown())
        assertTrue("THE POINT: its button keeps its spinner", model.uiState.value.isLoading)

        // The start-up ended without reaching the app, as a session dropped
        // while it ran ends it: the spinner stops, on the flow as it was.
        stage = AuthStage.NeedsLogin()
        rule.waitForIdle()
        assertFalse("THE POINT: the spinner stops once the start-up ends", model.uiState.value.isLoading)
        assertEquals("the flow is the one it was", "alice@example.com", model.uiState.value.email)
    }

    @Test
    fun `a login in flight keeps its spinner as the activity is recreated`() {
        show()
        // Answered a while after it is asked, so the screen is recreated meanwhile.
        server.enqueue(MockResponse().setHeadersDelay(3, TimeUnit.SECONDS).setResponseCode(401).setBody("""{"error": "invalid_code"}"""))
        model.updateCode("123456")
        model.verifyCode()
        take()
        assertTrue("CONTROL: the login is in flight", model.uiState.value.isLoading)

        recreate()
        assertTrue("THE POINT: its spinner stays", model.uiState.value.isLoading)
        assertNull(model.uiState.value.error)
        until { model.uiState.value.error != null }
        assertFalse(model.uiState.value.isLoading)
    }

    @Test
    fun `a refused sign-in is told once, not again as the activity is recreated`() {
        val refusal = MochiError.Local(R.string.auth_error_other_server, listOf("other.example"))
        failure = refusal
        show()
        assertEquals("CONTROL: the refusal is told", refusal, model.uiState.value.error)
        model.updateEmail("bob@example.com")
        rule.waitForIdle()

        recreate()
        assertEquals("THE POINT: the email typed since stays", "bob@example.com", model.uiState.value.email)
        assertNull("THE POINT: the refusal is not told again", model.uiState.value.error)

        // The next sign-in starting up, and refused in its turn, is told.
        failure = null
        rule.waitForIdle()
        val again = MochiError.Local(R.string.auth_error_other_server, listOf("another.example"))
        failure = again
        rule.waitForIdle()
        assertEquals("THE POINT: a later refusal is told", again, model.uiState.value.error)
    }

    /** Whether the screen, as it composes afresh, leaves the flow out: the activity restored into another stage. */
    private var elsewhere = false

    /**
     * Show the flow, telling [told] where it is a refusal, and lose the
     * process with the flow on screen: the activity is restored into a stage
     * without the flow, as the account choice is after a refusal, in a new
     * process whose own view model the identity stage then uses, making the
     * identity and leaving the primary button spinning as the start-up takes
     * over. The flow is off screen after.
     */
    private fun lose(told: MochiError?) {
        failure = told
        restoration.setContent {
            if (shown && !elsewhere) AuthNavigation(onAuthenticated = {}, oauthScheme = "mochi", failure = failure, viewModel = model)
        }
        composed = true
        rule.waitForIdle()
        assertEquals("CONTROL: the refusal, if any, is told", told, model.uiState.value.error)

        elsewhere = true
        recreate()
        assertFalse("CONTROL: the flow is not shown", flowShown())
        shown = false
        elsewhere = false
        failure = null
        rule.waitForIdle()
        val lost = model
        lost.viewModelScope.cancel()
        model = fresh()
        assertTrue("CONTROL: the new process's view model is another", model.instance != lost.instance)

        model.updateIdentityName("Ann")
        server.enqueue(MockResponse().setBody("""{"success": true}"""))
        model.createIdentity()
        take()
        until { model.uiState.value.authComplete }
        model.consumeAuthComplete()
        assertTrue("CONTROL: the identity stage left the spinner running", model.uiState.value.isLoading)
    }

    @Test
    fun `the flow a lost process saved is entered afresh beside the next view model`() {
        lose(null)

        // The start-up ends without reaching the app, and the flow shows.
        shown = true
        rule.waitForIdle()
        assertTrue("CONTROL: the flow is shown", flowShown())
        assertFalse("THE POINT: entered afresh, its button does not spin", model.uiState.value.isLoading)
        assertEquals("THE POINT: entered afresh, the identity stage's name is gone", "", model.uiState.value.identityName)
    }

    @Test
    fun `a refusal the flow of a lost process told does not silence the next view model's`() {
        lose(MochiError.Local(R.string.auth_error_other_server, listOf("other.example")))

        // The start-up refuses the sign-in in turn, and the flow shows.
        val again = MochiError.Local(R.string.auth_error_other_server, listOf("another.example"))
        failure = again
        shown = true
        rule.waitForIdle()
        assertTrue("CONTROL: the flow is shown", flowShown())
        assertEquals("THE POINT: the refusal is told", again, model.uiState.value.error)
        assertFalse("and its button does not spin", model.uiState.value.isLoading)
    }
}
