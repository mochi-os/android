// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui

import android.accounts.AccountManager
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.userMessage
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.ShellApi
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.i18n.PreferencesApi
import org.mochios.android.i18n.PreferencesManager
import org.mochios.android.notifications.NotificationsApi
import org.mochios.android.notifications.NotificationsRepository
import org.mochios.android.notifications.NotificationsUnreadStore
import org.mochios.android.ui.auth.NetworkStore
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The start-up's stages for an account that needs something first: one with
 * no identity goes to making it, and a closing account whose reactivation
 * fails stays on the interstitial with the reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootstrapStagesTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var model: AppBootstrapViewModel

    // What the server answers: the account's status and identity, and the
    // closure's cancel.
    @Volatile private var status = "active"
    @Volatile private var identity = """{"id": "i1", "name": "Ann", "fingerprint": "fp"}"""
    @Volatile private var cancel: MockResponse = MockResponse().setBody("{}")

    @Before
    fun begin() {
        FakeKeystore.install()
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/_/token" -> MockResponse().setBody("""{"token": "t"}""")
                "/_/identity" -> MockResponse().setBody(
                    """{"user": {"email": "ann@example.com", "status": "$status", "purge": 99}, "identity": $identity}"""
                )
                "/_/auth/close/cancel" -> cancel
                else -> MockResponse().setResponseCode(404).setBody("""{"error": "not here"}""")
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        session = SessionManager(context)
        runBlocking {
            session.signOut(session.occupant().session)
            session.setServerUrl(base)
            session.saveSession("s1", origin = base)
        }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        val preferences = PreferencesManager(context, session, retrofit.create(PreferencesApi::class.java), auth, retrofit.create(ShellApi::class.java))
        val socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = null

            override suspend fun invalidate(app: String) {
            }
        })
        val store = NotificationsUnreadStore(NotificationsRepository(retrofit.create(NotificationsApi::class.java)), socket, session, context)
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        model = AppBootstrapViewModel(session, auth, preferences, socket, store, context)
    }

    @After
    fun end() {
        // Never cleared, a test's view model would go on following the
        // session store, which the next test shares, and act on its changes.
        model.viewModelScope.cancel()
        server.shutdown()
    }

    private fun until(seconds: Int = 5, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + seconds * 1_000L
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out at ${model.stage.value}" }
            Thread.sleep(10)
        }
    }

    /** Let what is queued run until [done], or [seconds] have passed. */
    private fun idle(seconds: Int = 5, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + seconds * 1_000L
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    /** The session held. */
    private fun held(): String? = runBlocking { session.currentToken.first() }

    @Test
    fun `a session with no identity goes to making one, not into the app`() {
        identity = "null"
        model.start("feeds")
        until { model.stage.value !is AuthStage.Booting && model.stage.value !is AuthStage.Bootstrapping }
        assertEquals(AuthStage.NeedsIdentity, model.stage.value)
    }

    @Test
    fun `abandoning the identity leaves the stage with the session`() {
        identity = "null"
        model.start("feeds")
        until { model.stage.value is AuthStage.NeedsIdentity }
        runBlocking { session.signOut(session.occupant().session) }
        until { model.stage.value is AuthStage.NeedsLogin }
    }

    @Test
    fun `abandoning the identity signs out the session it was entered for`() {
        identity = "null"
        model.start("feeds")
        until { model.stage.value is AuthStage.NeedsIdentity }
        val base = server.url("/").toString().trimEnd('/')
        NetworkStore.set(context, base, "bluesky", "ann.bsky.social")
        model.abandonIdentity()
        idle { model.stage.value is AuthStage.NeedsLogin }
        assertNull("THE POINT: signed out", held())
        // The stage moves as the session goes, before the rest of the sign-out is done.
        idle { NetworkStore.get(context, base, "bluesky").isEmpty() }
        assertEquals("a sign-out the user made forgets the network sign-in", "", NetworkStore.get(context, base, "bluesky"))
        assertEquals("the stage follows the session", AuthStage.NeedsLogin(), (model.stage.value as? AuthStage.NeedsLogin)?.copy(entry = 0))
    }

    // Another account taken up while the identity stage was up was signed
    // out in the half-made account's place: its session, and its row with
    // its synced contacts and calendars.
    @Test
    fun `abandoning the identity after another account is taken up leaves that account signed in`() {
        identity = "null"
        model.start("feeds")
        until { model.stage.value is AuthStage.NeedsIdentity }
        val base = server.url("/").toString().trimEnd('/')
        MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
        runBlocking { assertTrue(session.saveSession("sb", "B", base)) }
        model.abandonIdentity()
        idle(2) { held() != "sb" && MochiAccount.byIdentity(context, "B") == null }
        assertEquals("THE POINT: B's session stays", "sb", held())
        assertNotNull("THE POINT: and its account", MochiAccount.byIdentity(context, "B"))
    }

    // The identity stage entered by the retry of a mint that could not reach
    // the server, rather than by the start itself.
    @Test
    fun `abandoning the identity a remint found missing signs its session out`() {
        val refusing = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/_/token" && refusing.get() ->
                    MockResponse().setResponseCode(403).setBody("""{"error": "identity_required"}""")
                else -> MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
            }
        }
        model.start("feeds")
        until { model.stage.value is AuthStage.Ready }
        refusing.set(true)
        // Retried five seconds on.
        until(15) { model.stage.value is AuthStage.NeedsIdentity }
        model.abandonIdentity()
        idle { held() == null }
        assertNull("THE POINT: signed out", held())
    }

    @Test
    fun `a reactivation that fails stays on the interstitial and says why`() {
        status = "closing"
        cancel = MockResponse().setResponseCode(500).setBody("""{"error": "x", "message": "Could not cancel the closure"}""")
        model.start("feeds")
        until { model.stage.value is AuthStage.NeedsReactivation }
        model.reactivate()
        until { (model.stage.value as? AuthStage.NeedsReactivation)?.failure != null }
        val stage = model.stage.value as AuthStage.NeedsReactivation
        assertEquals(99L, stage.purge)
        assertEquals("Could not cancel the closure", stage.failure!!.userMessage())
    }

    @Test
    fun `a reactivation that works goes on into the app`() {
        status = "closing"
        model.start("feeds")
        until { model.stage.value is AuthStage.NeedsReactivation }
        status = "active"
        model.reactivate()
        until { model.stage.value is AuthStage.Ready }
        assertTrue(model.stage.value is AuthStage.Ready)
    }

    @Test
    fun `an identity read that fails is not taken for none`() {
        identity = "null"
        // The read answers nothing usable.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/_/token" -> MockResponse().setBody("""{"token": "t"}""")
                else -> MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
            }
        }
        model.start("feeds")
        until { model.stage.value is AuthStage.Ready }
        assertTrue(model.stage.value !is AuthStage.NeedsIdentity)
    }

    /**
     * [change], made to the session store as the sign-in screen makes it: on
     * a thread of its own, with the main looper run until it is done. Made
     * with the main thread blocked, it could wait for ever on an edit a view
     * model had asked for on the main looper.
     */
    private fun <T> aside(change: suspend () -> T): T {
        val outcome = AtomicReference<Result<T>?>(null)
        thread { outcome.set(runCatching { runBlocking { change() } }) }
        until(seconds = 15) { outcome.get() != null }
        return outcome.get()!!.getOrThrow()
    }

    /** Come to the sign-in stage from the app, the session gone; its entry. */
    private fun signedOut(): Long {
        aside { session.signOut(session.occupant().session) }
        until { model.stage.value is AuthStage.NeedsLogin || model.stage.value is AuthStage.NeedsAccountChoice }
        if (model.stage.value is AuthStage.NeedsAccountChoice) model.useDifferentServer()
        return (model.stage.value as AuthStage.NeedsLogin).entry
    }

    // The sign-in flow is composed afresh for each entry into it: so one
    // kept through the start-up a sign-in it made begins returns to the flow
    // as it was, and each come from another stage starts it again.
    @Test
    fun `the sign-in stage keeps its entry through its own start-up, and takes a new one from another stage`() {
        val answering = server.dispatcher
        model.start("feeds")
        until { model.stage.value is AuthStage.Ready }
        val first = signedOut()

        // A sign-in the flow made, which its start-up refuses.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(401).setBody("""{"error": "authentication_required"}""")
        }
        val base = server.url("/").toString().trimEnd('/')
        aside { session.saveSession("s2", origin = base) }
        model.onAuthSuccess()
        until { model.stage.value is AuthStage.NeedsLogin }
        assertEquals("THE POINT: the flow's own entry", first, (model.stage.value as AuthStage.NeedsLogin).entry)

        // The flow left for the app, and come back to from it.
        server.dispatcher = answering
        aside { session.saveSession("s3", origin = base) }
        model.onAuthSuccess()
        until { model.stage.value is AuthStage.Ready }
        val second = signedOut()
        assertTrue("THE POINT: a new entry, $second after $first", second > first)
    }

    // The account's publishing was best-effort, its every failure swallowed,
    // the start's cancellation among them: a start cancelled as it published
    // the account went on to Ready.
    @Test
    fun `a start cancelled as it publishes the account does not go on to Ready`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
        }
        // Leaving the app as the start goes on with the cached credentials,
        // which it says just before it publishes the account.
        val left = AtomicBoolean(false)
        val before = ShadowLog.stream
        ShadowLog.stream = object : PrintStream(OutputStream.nullOutputStream()) {
            override fun println(line: String?) {
                if (line?.contains("Token mint unreachable") == true && left.compareAndSet(false, true)) model.viewModelScope.cancel()
            }
        }
        try {
            model.start("feeds")
            until { left.get() }
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
        } finally {
            ShadowLog.stream = before
        }
        assertEquals("THE POINT", AuthStage.Bootstrapping, model.stage.value)
    }
}
