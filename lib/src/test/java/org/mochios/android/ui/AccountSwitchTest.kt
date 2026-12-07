// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui

import android.accounts.AccountManager
import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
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
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.MochiError
import org.mochios.android.api.serverInterceptor
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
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
import org.mochios.android.ui.auth.AuthViewModel
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * The phone's accounts as the signed-in app sees them: one whose session the
 * keystore cannot open is still there, and not a sign-out; and switching to
 * another account on the same server signs in with that account's session,
 * not one a response left in memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccountSwitchTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var model: AppBootstrapViewModel
    private lateinit var base: String
    private lateinit var auth: AuthRepository
    private lateinit var preferences: PreferencesManager
    private lateinit var socket: MochiWebSocket
    private lateinit var store: NotificationsUnreadStore

    /** The session each identity read carried. */
    private val sent = CopyOnWriteArrayList<String>()

    /** How a test answers the token mints, in place of a token. */
    @Volatile
    private var minting: ((RecordedRequest) -> MockResponse)? = null

    @Before
    fun begin() {
        FakeKeystore.install()
        AppContext.set(context)
        server = MockWebServer()
        // Each session signs in its own identity; the identity read sets the
        // cookie it was sent again, as an older core did on every request.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cookie = request.getHeader("Cookie").orEmpty()
                val value = cookie.substringAfter("session=", "").substringBefore(';')
                return when (request.path) {
                    "/_/token" -> minting?.invoke(request) ?: MockResponse().setBody("""{"token": "t"}""")
                    "/_/identity" -> {
                        sent += value
                        val identity = when (value) {
                            "sb" -> "B"
                            "sy" -> "Y"
                            else -> "A"
                        }
                        MockResponse()
                            .addHeader("Set-Cookie", "session=$value; Path=/")
                            .setBody("""{"user": {"email": "", "status": "active"}, "identity": {"id": "$identity", "name": "$identity", "fingerprint": "fp"}}""")
                    }
                    else -> MockResponse().setResponseCode(404).setBody("""{"error": "not here"}""")
                }
            }
        }
        server.start()
        base = server.url("/").toString().trimEnd('/')
        session = SessionManager(context)
        runBlocking {
            session.clearAll()
            session.setServerUrl(base)
            session.saveSession("sa", origin = base)
        }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().addInterceptor(serverInterceptor { session.server.value }).cookieJar(session.cookieJar).build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        preferences = PreferencesManager(context, session, retrofit.create(PreferencesApi::class.java), auth, retrofit.create(ShellApi::class.java))
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = null

            override suspend fun invalidate(app: String) {
            }
        })
        store = NotificationsUnreadStore(NotificationsRepository(retrofit.create(NotificationsApi::class.java)), socket, session, context)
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

    /** Let what is queued run until [done], or five seconds have passed. */
    private fun idle(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    /** Whether the start has decided: past booting and bootstrapping. */
    private fun decided() = model.stage.value.let { stage -> stage !is AuthStage.Booting && stage !is AuthStage.Bootstrapping }

    /** Let what is queued run: an accounts update and what it starts. */
    private fun settle() {
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    private fun ready(epoch: Long) = (model.stage.value as? AuthStage.Ready)?.epoch == epoch

    @Test
    fun `an account whose session cannot be read is not a sign-out`() {
        model.start("feeds")
        until { ready(1) }
        assertNotNull("published", MochiAccount.byIdentity(context, "A"))
        // The keystore no longer opens A's sealed session.
        val garbled = "sealed:" + Base64.getEncoder().encodeToString(Random(5).nextBytes(48))
        context.getSharedPreferences("mochi_sessions", Context.MODE_PRIVATE).edit().putString("A", garbled).commit()
        // Any account change tells every app.
        MochiAccount.upsert(context, "C", "Cy", "", "https://elsewhere.example", null, "sc")
        settle()
        assertTrue("THE POINT: still signed in", model.stage.value is AuthStage.Ready)
        assertEquals("sa", runBlocking { session.currentToken.first() })
        val listed = MochiAccount.byIdentity(context, "A")
        assertNotNull("the account stays on the phone", listed)
        assertNull("needing sign-in", listed!!.session)
    }

    @Test
    fun `switching to another account on the same server signs in with its own session`() {
        model.start("feeds")
        until { ready(1) }
        assertEquals("sa", sent.last())
        MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
        settle()
        model.pickAccount(MochiAccount.byIdentity(context, "B")!!)
        until { ready(2) }
        assertEquals("THE POINT: B's session, not A's held from a response", "sb", sent.last())
        assertEquals("B", runBlocking { session.getBoundIdentity() })
        assertEquals("sa", MochiAccount.byIdentity(context, "A")!!.session)
        assertEquals("sb", MochiAccount.byIdentity(context, "B")!!.session)
    }

    // Two accounts on two servers picked one after the other, the second
    // before the first is taken up: taken up together, their server and
    // session writes interleave.
    @Test
    fun `an account picked while another is taken up is ignored`() {
        val other = MockWebServer()
        other.dispatcher = server.dispatcher
        other.start()
        try {
            val elsewhere = other.url("/").toString().trimEnd('/')
            MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
            MochiAccount.upsert(context, "Y", "Y", "", elsewhere, null, "sy")
            model.pickAccount(MochiAccount.byIdentity(context, "B")!!)
            model.pickAccount(MochiAccount.byIdentity(context, "Y")!!)
            until { ready(1) }
            settle()
            assertEquals("THE POINT: the first pick alone is taken up", base, session.server.value)
            assertEquals("sb", runBlocking { session.currentToken.first() })
            assertEquals("B", runBlocking { session.getBoundIdentity() })
            assertEquals("the other server is asked nothing", 0, other.requestCount)
            assertTrue(ready(1))
        } finally {
            other.shutdown()
        }
    }

    // Another server chosen while an account was taken up, as a sign-in
    // screen does: the account's session would be sent there.
    @Test
    fun `an account whose server is changed as it is taken up is not signed in`() {
        val other = MockWebServer()
        other.start()
        try {
            val elsewhere = other.url("/").toString().trimEnd('/')
            MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
            // Taken up on this thread until its server is being written, the
            // change of server it is taking waits for it to be done.
            model.pickAccount(MochiAccount.byIdentity(context, "B")!!)
            val changing = thread { runBlocking { session.setServerUrl(elsewhere) } }
            Thread.sleep(1_000)
            settle()
            changing.join(5_000)
            check(!changing.isAlive) { "the change of server never finished" }
            settle()
            assertEquals(elsewhere, session.server.value)
            assertNull("THE POINT: its session is not kept", runBlocking { session.currentToken.first() })
            assertNull("nor its account bound", runBlocking { session.getBoundIdentity() })
            assertTrue("THE POINT: the start goes on to the accounts", model.stage.value is AuthStage.NeedsAccountChoice)
            assertEquals("its server is asked nothing", 0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `a session kept for one account is not bound to another`() {
        runBlocking {
            session.saveSession("sb", "B", base)
            assertFalse("THE POINT: kept for B", session.bindSession("sb", "A"))
            assertTrue(session.bindSession("sb", "B"))
            // A sign-in's session names no account until its identity is read.
            session.saveSession("sx", origin = base)
            assertTrue(session.bindSession("sx", "A"))
            assertFalse("then it is A's", session.bindSession("sx", "B"))
            assertFalse("nor is a session replaced since it was read bound", session.bindSession("sb", "A"))
        }
    }

    // A server answering a sign-in with an identity the phone holds for
    // another server: published, it took that account's row and session,
    // which the sibling apps and the contacts and calendar sync follow.
    @Test
    fun `an identity the phone holds for another server is refused`() {
        MochiAccount.upsert(context, "A", "A", "", "https://honest.example", null, "honest")
        // The account bound before the sign-in, on this server, being signed
        // in again as its session can no longer be read: a sign-out in the
        // refusal's place would take it from the phone.
        MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
        val garbled = "sealed:" + Base64.getEncoder().encodeToString(Random(7).nextBytes(48))
        context.getSharedPreferences("mochi_sessions", Context.MODE_PRIVATE).edit().putString("B", garbled).commit()
        runBlocking { session.setBoundAccount("B") }
        settle()
        // The session the sign-in kept names no account yet.
        model.start("feeds")
        until { decided() }
        settle()
        val stage = model.stage.value
        assertEquals("THE POINT: the user is told", AuthStage.NeedsLogin(MochiError.Local(R.string.auth_error_other_server)), stage)
        val held = MochiAccount.byIdentity(context, "A")!!
        assertEquals("THE POINT: the account keeps its server", "https://honest.example", held.server)
        assertEquals("and its session", "honest", held.session)
        assertNull("THE POINT: not signed in on the server that claimed it", runBlocking { session.currentToken.first() })
        assertEquals("nor bound to it", "B", runBlocking { session.getBoundIdentity() })
        assertNull(session.account.value)
        assertNotNull("THE POINT: the account bound before stays", MochiAccount.byIdentity(context, "B"))
        // The sign-in screen says so.
        val screen = AuthViewModel(auth, session, PasskeyManager(context, session))
        screen.refuse((stage as AuthStage.NeedsLogin).failure!!)
        assertEquals(stage.failure, screen.uiState.value.error)
    }

    // An account written with its server's address as an older release kept
    // it signs in again on that server.
    @Test
    fun `the same identity on the same server is published`() {
        MochiAccount.upsert(context, "A", "A", "", "$base/", null, "older")
        settle()
        model.start("feeds")
        until { ready(1) }
        val held = MochiAccount.byIdentity(context, "A")!!
        assertEquals("THE POINT", "sa", held.session)
        assertEquals(base, held.server)
        assertEquals("A", runBlocking { session.getBoundIdentity() })
    }

    @Test
    fun `an account is not moved to another server`() {
        MochiAccount.upsert(context, "A", "A", "a@example.org", "https://honest.example", null, "honest")
        assertFalse("THE POINT", MochiAccount.upsert(context, "A", "A", "a@example.org", base, null, "claimed"))
        val held = MochiAccount.byIdentity(context, "A")!!
        assertEquals("https://honest.example", held.server)
        assertEquals("THE POINT: nor its session replaced", "honest", held.session)
        assertTrue("its own server refreshes it", MochiAccount.upsert(context, "A", "A", "a@example.org", "https://honest.example:443/", null, "renewed"))
        assertEquals("renewed", MochiAccount.byIdentity(context, "A")!!.session)
    }

    // Leaving the app while a sign-out waited on the server cancelled it
    // before the session went: the next start signed back in.
    @Test
    fun `a sign-out finishes though leaving the app cancels it`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(session, auth, preferences, socket, store, context) {
            asked.complete(Unit)
            answered.await()
        }
        model.start("feeds")
        until { ready(1) }
        assertNotNull(MochiAccount.byIdentity(context, "A"))
        model.logout()
        until { asked.isCompleted }
        // Leaving the app clears the view model, which cancels what it started.
        model.viewModelScope.cancel()
        answered.complete(Unit)
        idle { runBlocking { session.currentToken.first() } == null && MochiAccount.byIdentity(context, "A") == null }
        assertNull("THE POINT: signed out", runBlocking { session.currentToken.first() })
        assertNull("THE POINT: the account with it", MochiAccount.byIdentity(context, "A"))
    }

    // The mint was refused as another account's session was put in place:
    // signed out, that account went, its row and synced data with it.
    @Test
    fun `a start's mint refused as another account is taken up does not sign that one out`() {
        val refused = CompletableDeferred<Unit>()
        // Every mint is refused, the preferences' as well as the app's.
        minting = { _ ->
            runBlocking { session.saveSession("sb", "B", base) }
            refused.complete(Unit)
            MockResponse().setResponseCode(401).setBody("""{"error": "authentication_required"}""")
        }
        model.start("feeds")
        until { refused.isCompleted }
        settle()
        assertEquals("THE POINT", "sb", runBlocking { session.currentToken.first() })
    }

    @Test
    fun `a mint retried as another account is taken up does not sign that one out`() {
        val mints = AtomicInteger()
        // The app's own mints; the preferences' warm-up mints its own token.
        minting = { request ->
            when {
                !request.body.readUtf8().contains("\"feeds\"") -> MockResponse().setBody("""{"token": "t"}""")
                mints.incrementAndGet() == 1 -> MockResponse().setResponseCode(500).setBody("""{"error": "unreachable"}""")
                else -> {
                    runBlocking { session.saveSession("sb", "B", base) }
                    MockResponse().setResponseCode(401).setBody("""{"error": "authentication_required"}""")
                }
            }
        }
        model.start("feeds")
        until { ready(1) }
        // Retried five seconds on.
        until(15) { mints.get() >= 2 }
        settle()
        assertEquals("THE POINT", "sb", runBlocking { session.currentToken.first() })
    }
}
