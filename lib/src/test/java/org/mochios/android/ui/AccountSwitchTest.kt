// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui

import android.accounts.AccountManager
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import org.mochios.android.api.userMessage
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
import org.mochios.android.push.Departure
import org.mochios.android.push.FcmKeys
import org.mochios.android.push.FcmRegistrar
import org.mochios.android.push.PushTransport
import org.mochios.android.push.Registration
import org.mochios.android.push.RegistrationStore
import org.mochios.android.ui.auth.AuthViewModel
import org.mochios.android.ui.auth.NetworkStore
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    private lateinit var base: String

    /** Every view model the test has made, so its end can finish what each began ([finish]). */
    private val models = mutableListOf<AppBootstrapViewModel>()

    /** The view model in use: the one made last. */
    private var model: AppBootstrapViewModel
        get() = models.last()
        set(value) {
            models += value
        }

    private lateinit var auth: AuthRepository
    private lateinit var preferences: PreferencesManager
    private lateinit var socket: MochiWebSocket
    private lateinit var store: NotificationsUnreadStore

    /** The session each identity read carried. */
    private val sent = CopyOnWriteArrayList<String>()

    /** How a test answers the token mints, in place of a token. */
    @Volatile
    private var minting: ((RecordedRequest) -> MockResponse)? = null

    /** How many push registrations the server was sent. */
    private val registrations = AtomicInteger()

    /** Whether the identity read answers; a test has it fail. */
    @Volatile
    private var answering = true

    /** Each account taken off the phone whose UnifiedPush registration was retired, in order. */
    private val unregistered = CopyOnWriteArrayList<String>()

    /** Runs as an account is taken off the phone, once it has been heard. */
    @Volatile
    private var removing: (String) -> Unit = {}

    @Before
    fun begin() {
        FakeKeystore.install()
        AppContext.set(context)
        RegistrationStore(context).clear()
        server = MockWebServer()
        // Each session signs in its own identity; the identity read sets the
        // cookie it was sent again, as an older core did on every request.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cookie = request.getHeader("Cookie").orEmpty()
                val value = cookie.substringAfter("session=", "").substringBefore(';')
                return when (request.path) {
                    "/_/token" -> minting?.invoke(request) ?: MockResponse().setBody("""{"token": "t"}""")
                    "/notifications/-/push/register/fcm" -> {
                        registrations.incrementAndGet()
                        MockResponse().setBody("""{"data": {"id": "push"}}""")
                    }
                    "/_/identity" -> if (!answering) {
                        MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
                    } else {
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
        session = SessionManager(context) { identity ->
            unregistered += identity
            removing(identity)
        }
        runBlocking {
            session.signOut(session.occupant().session)
            session.setServerUrl(base)
            session.saveSession("sa", origin = base)
        }
        unregistered.clear()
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
        finish()
        server.shutdown()
    }

    /**
     * Cancel every view model the test made, and run what cancelling does
     * not stop until it ends: a sign-out, or a start undoing a binding, goes
     * on to its end once begun. Never cleared, a view model would go on
     * following the session store, which the next test shares, and act on
     * its changes. Left running, that work's next edit of the store waits on
     * the main looper, as the store runs each edit on its caller's
     * dispatcher, and holds every edit after it until it has run. Nothing
     * runs it once the test has ended: the looper's queue is emptied before
     * the next test, whose [begin] then waited for ever on its own edit.
     */
    private fun finish() {
        val jobs = models.map { each -> each.viewModelScope.coroutineContext.job }
        for (each in models) each.viewModelScope.cancel()
        idle(seconds = 30) { jobs.all { job -> job.isCompleted } }
        check(jobs.all { job -> job.isCompleted }) { "a view model's work outlived the test" }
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

    /**
     * [change], made to the session store as the sign-in screen or another
     * app makes it: on a thread of its own, with the main looper run until it
     * is done. Made with the main thread blocked, it could wait for ever: the
     * store makes its edits one at a time, each on the dispatcher of the one
     * asking, and an edit a view model had asked for on the main looper held
     * every edit after it until the looper ran it.
     */
    private fun <T> aside(change: suspend () -> T): T {
        val outcome = AtomicReference<Result<T>?>(null)
        thread { outcome.set(runCatching { runBlocking { change() } }) }
        until(seconds = 15) { outcome.get() != null }
        return outcome.get()!!.getOrThrow()
    }

    /** This phone's FCM registration, as push makes it on the server held; what it came to. */
    private fun register(identity: String = ""): FcmRegistrar.Outcome = runBlocking {
        FcmRegistrar.registerWith(
            context,
            OkHttpClient(),
            base,
            "installation",
            identity = identity,
            token = { "t" },
            device = { "device-0001" },
            accepted = { },
            keys = { FcmKeys.Public("auth", "key") },
        )
    }

    /** A view model whose sign-out waits on the server until [answered], [asked] once it does. */
    private fun waiting(
        asked: CompletableDeferred<Unit>,
        answered: CompletableDeferred<Unit>,
        teardown: suspend (Context) -> Unit = { },
    ): AppBootstrapViewModel {
        model.viewModelScope.cancel()
        return AppBootstrapViewModel(session, auth, preferences, socket, store, context, teardown = teardown) {
            asked.complete(Unit)
            answered.await()
        }
    }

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
        aside {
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
        aside { session.setBoundAccount("B") }
        settle()
        // The session the sign-in kept names no account yet.
        model.start("feeds")
        until { decided() }
        settle()
        val stage = model.stage.value
        assertEquals(
            "THE POINT: the user is told which server holds it",
            AuthStage.NeedsLogin(MochiError.Local(R.string.auth_error_other_server, listOf("https://honest.example"))),
            (stage as? AuthStage.NeedsLogin)?.copy(entry = 0),
        )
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
        assertEquals(
            "THE POINT: named on screen",
            "This account is already signed in on https://honest.example. Remove that account to sign in here.",
            screen.uiState.value.error!!.userMessage(),
        )
    }

    // The account turned out to be another server's between the start's check
    // and its write: the app stayed bound to it, with this server's session.
    @Test
    fun `an identity found held for another server as its account is written is refused`() {
        // A's row, this server's when the start checks it.
        MochiAccount.upsert(context, "A", "A", "", base, null, "older")
        MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
        val garbled = "sealed:" + Base64.getEncoder().encodeToString(Random(11).nextBytes(48))
        context.getSharedPreferences("mochi_sessions", Context.MODE_PRIVATE).edit().putString("B", garbled).commit()
        aside { session.setBoundAccount("B") }
        settle()
        // Once the session is bound to A, past the check, A's row names
        // another server. Its user data changes, which tells no listener.
        val moved = AtomicBoolean(false)
        val watching = CoroutineScope(Dispatchers.Unconfined).launch {
            session.account.collect { account ->
                if (account == "A $base" && moved.compareAndSet(false, true)) {
                    val manager = AccountManager.get(context)
                    val row = manager.getAccountsByType(MochiAccount.TYPE).first { row -> manager.getUserData(row, "identity") == "A" }
                    manager.setUserData(row, "server", "https://honest.example")
                }
            }
        }
        try {
            model.start("feeds")
            until { decided() }
            settle()
        } finally {
            watching.cancel()
        }
        assertTrue("moved past the check", moved.get())
        assertEquals(
            "THE POINT: refused, naming the server",
            AuthStage.NeedsLogin(MochiError.Local(R.string.auth_error_other_server, listOf("https://honest.example"))),
            (model.stage.value as? AuthStage.NeedsLogin)?.copy(entry = 0),
        )
        assertNull("THE POINT: its session is not kept", runBlocking { session.currentToken.first() })
        assertNull(session.account.value)
        assertEquals("THE POINT: nor is it bound: the binding before is put back", "B", runBlocking { session.getBoundIdentity() })
        val held = MochiAccount.byIdentity(context, "A")!!
        assertEquals("https://honest.example", held.server)
        assertEquals("its row keeps its session", "older", held.session)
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

    // An account signed in on the sign-in screen while a sign-out waited on
    // the server was signed out in the other's place: its session, its row
    // and synced data, and its push.
    @Test
    fun `an account signed in as another's sign-out waits on the server stays signed in`() {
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
        // B signs in on the screen the sign-out left up.
        aside { session.saveSession("sb", origin = base) }
        model.onAuthSuccess()
        until { ready(2) }
        assertEquals("sb", MochiAccount.byIdentity(context, "B")?.session)
        answered.complete(Unit)
        idle { MochiAccount.byIdentity(context, "A") == null && unregistered.isNotEmpty() }
        settle()
        assertEquals("THE POINT: B's session stays", "sb", runBlocking { session.currentToken.first() })
        assertEquals("and its binding", "B", runBlocking { session.getBoundIdentity() })
        assertEquals("THE POINT: and its account", "sb", MochiAccount.byIdentity(context, "B")?.session)
        assertTrue("still signed in", model.stage.value is AuthStage.Ready)
        assertNull("THE POINT: A is signed out", MochiAccount.byIdentity(context, "A"))
        assertEquals("THE POINT: A's push alone is retired", listOf("A"), unregistered.toList())
    }

    // The sign-in screen offered the signed-out user's Mastodon server or
    // Bluesky handle while the sign-out waited on the server, and the late
    // forgetting took what the next person typed there meanwhile.
    @Test
    fun `a sign-out forgets the network sign-in at the tap and keeps what is typed while it waits`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(session, auth, preferences, socket, store, context) {
            asked.complete(Unit)
            answered.await()
        }
        model.start("feeds")
        until { ready(1) }
        NetworkStore.set(context, base, "mastodon", "mastodon.example")
        model.logout()
        assertEquals("THE POINT: forgotten at the tap", "", NetworkStore.get(context, base, "mastodon"))
        until { asked.isCompleted }
        // The next person begins a Bluesky sign-in on the screen the sign-out left up.
        NetworkStore.set(context, base, "bluesky", "next.bsky.social")
        answered.complete(Unit)
        idle { MochiAccount.byIdentity(context, "A") == null }
        settle()
        assertNull("signed out", runBlocking { session.currentToken.first() })
        assertEquals("THE POINT: what was typed meanwhile stays", "next.bsky.social", NetworkStore.get(context, base, "bluesky"))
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

    // A remint whose mint the session was replaced during went on retrying,
    // each mint then for the session in its place, whose own start mints.
    @Test
    fun `a remint whose session is replaced as it mints mints no more`() {
        val mints = AtomicInteger()
        // The app's own mints; the preferences' warm-up mints its own token.
        minting = { request ->
            when {
                !request.body.readUtf8().contains("\"feeds\"") -> MockResponse().setBody("""{"token": "t"}""")
                else -> when (mints.incrementAndGet()) {
                    1 -> MockResponse().setResponseCode(500).setBody("""{"error": "unreachable"}""")
                    2 -> {
                        // B is taken up as the retry's mint is answered.
                        runBlocking { session.saveSession("sb", "B", base) }
                        MockResponse().setBody("""{"token": "t"}""")
                    }
                    else -> MockResponse().setBody("""{"token": "t"}""")
                }
            }
        }
        model.start("feeds")
        until { ready(1) }
        // Retried five seconds on.
        until(15) { mints.get() >= 2 }
        // Were it retried again, it would be ten seconds on.
        idle(13) { mints.get() > 2 }
        assertEquals("THE POINT: no mint after the one replaced", 2, mints.get())
        assertEquals("sb", runBlocking { session.currentToken.first() })
        assertNull("the retry's token was refused as the session's replacement's", runBlocking { session.getToken("feeds") })
    }

    // A remint that worked ended there: the start it stood in for went
    // without its identity read, and a sign-in just made stayed bound to no
    // account, with no row on the phone, until the app was started again.
    @Test
    fun `a remint that works finishes the start it stood in for`() {
        val mints = AtomicInteger()
        // The app's own mints; the preferences' warm-up mints its own token.
        minting = { request ->
            when {
                !request.body.readUtf8().contains("\"feeds\"") -> MockResponse().setBody("""{"token": "t"}""")
                mints.incrementAndGet() == 1 -> MockResponse().setResponseCode(500).setBody("""{"error": "unreachable"}""")
                else -> MockResponse().setBody("""{"token": "t"}""")
            }
        }
        model.start("feeds")
        until { ready(1) }
        settle()
        assertNull("CONTROL: the start bound no account", session.account.value)
        assertNull("CONTROL: and wrote no row", MochiAccount.byIdentity(context, "A"))
        // Retried five seconds on.
        until(15) { mints.get() >= 2 }
        idle { MochiAccount.byIdentity(context, "A") != null && session.account.value != null }
        assertEquals("THE POINT: the account's row holds the session", "sa", MochiAccount.byIdentity(context, "A")?.session)
        assertEquals("THE POINT: the session is bound to it", "A $base", session.account.value)
        assertTrue("the app stays up, at ${model.stage.value}", ready(1))
    }

    /**
     * A's start minting as B signs in, B's own start going on with the
     * cached credentials as its mint fails, and A's mint then answered, as B's
     * session is held: A's start is stale. [mints] counts the app's mints;
     * every one after B's is refused.
     */
    private fun replaced(mints: AtomicInteger) {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        // The app's own mints; the preferences' warm-up mints its own token.
        minting = { request ->
            when {
                !request.body.readUtf8().contains("\"feeds\"") -> MockResponse().setBody("""{"token": "t"}""")
                else -> when (mints.incrementAndGet()) {
                    1 -> {
                        asked.complete(Unit)
                        runBlocking { withTimeout(10_000) { answer.await() } }
                        MockResponse().setBody("""{"token": "t"}""")
                    }
                    2 -> MockResponse().setResponseCode(500).setBody("""{"error": "unreachable"}""")
                    else -> MockResponse().setResponseCode(401).setBody("""{"error": "authentication_required"}""")
                }
            }
        }
        model.start("feeds")
        until { asked.isCompleted }
        aside { session.saveSession("sb", origin = base) }
        model.onAuthSuccess()
        until { ready(1) }
        answer.complete(Unit)
        settle()
    }

    // A start whose mint the session was replaced during was taken for one
    // that could not reach the server: it went on to Ready and to a remint
    // of its own, cancelling the next start's.
    @Test
    fun `a start whose session is replaced as it mints leaves the stage alone`() {
        replaced(AtomicInteger())
        assertTrue("THE POINT: the next start's Ready stays, at ${model.stage.value}", ready(1))
    }

    @Test
    fun `a start whose session is replaced as it mints leaves the next start's remint alone`() {
        val mints = AtomicInteger()
        replaced(mints)
        // B's start retries five seconds on, and is refused.
        until(15) { mints.get() >= 3 }
        settle()
        assertNull("THE POINT: B's remint signs B's dead session out", runBlocking { session.currentToken.first() })
    }

    // The session ended on the server: the push account's removal was
    // answered 401, which cleared the session before the sign-out could, and
    // push stayed up for an account signed out.
    @Test
    fun `push goes when the session is cleared as the sign-out waits on the server`() {
        val torn = AtomicInteger()
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(session, auth, preferences, socket, store, context, teardown = { torn.incrementAndGet() }) {
            // As the invalidation interceptor does on a 401 about the session.
            session.clearIfHeld("sa")
        }
        model.start("feeds")
        until { ready(1) }
        model.logout()
        idle { torn.get() > 0 }
        settle()
        assertEquals("THE POINT", 1, torn.get())
        assertNull(runBlocking { session.currentToken.first() })
        assertNull(MochiAccount.byIdentity(context, "A"))
    }

    @Test
    fun `push goes when another server is chosen as the sign-out waits on the server`() {
        val torn = AtomicInteger()
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(session, auth, preferences, socket, store, context, teardown = { torn.incrementAndGet() }) {
            session.setServerUrl("https://elsewhere.example")
        }
        model.start("feeds")
        until { ready(1) }
        model.logout()
        idle { torn.get() > 0 }
        settle()
        assertEquals("THE POINT", 1, torn.get())
        assertNull(runBlocking { session.currentToken.first() })
        assertNull("the account is signed out", MochiAccount.byIdentity(context, "A"))
    }

    // An account signed in while another's sign-out waited on the server
    // was judged registered by a memo that did not name the account,
    // though the sign-out had removed the push account the memo recorded.
    @Test
    fun `an account signed in as another's sign-out waits on the server has its push registered`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val torn = AtomicInteger()
        model = waiting(asked, answered, teardown = { torn.incrementAndGet() })
        model.start("feeds")
        until { ready(1) }
        assertEquals(FcmRegistrar.Outcome.REGISTERED, register())
        assertEquals("held for a day", FcmRegistrar.Outcome.FRESH, register())
        model.logout()
        until { asked.isCompleted }
        // B signs in on the screen the sign-out left up.
        aside { session.saveSession("sb", origin = base) }
        model.onAuthSuccess()
        until { ready(2) }
        answered.complete(Unit)
        idle { RegistrationStore(context).last() == null }
        settle()
        assertEquals("sb", runBlocking { session.currentToken.first() })
        assertEquals("B's push stays up", 0, torn.get())
        assertEquals("THE POINT: B's registration is posted", FcmRegistrar.Outcome.REGISTERED, register())
        assertEquals(2, registrations.get())
    }

    // The account signing out signed in again while its sign-out waited on
    // the server: the memo, keyed by account, still names it, but retire
    // removed the push account it records, so its registration must be
    // posted again.
    @Test
    fun `an account signed in again as its sign-out waits on the server has its push registered again`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val torn = AtomicInteger()
        model = waiting(asked, answered, teardown = { torn.incrementAndGet() })
        model.start("feeds")
        until { ready(1) }
        assertEquals(FcmRegistrar.Outcome.REGISTERED, register("A"))
        assertEquals("held for a day", FcmRegistrar.Outcome.FRESH, register("A"))
        model.logout()
        until { asked.isCompleted }
        aside { session.saveSession("sa2", origin = base) }
        model.onAuthSuccess()
        until { ready(2) }
        answered.complete(Unit)
        idle { RegistrationStore(context).last() == null }
        settle()
        assertEquals("sa2", runBlocking { session.currentToken.first() })
        assertEquals("its push stays up", 0, torn.get())
        assertEquals("THE POINT: its registration is posted again", FcmRegistrar.Outcome.REGISTERED, register("A"))
        assertEquals(2, registrations.get())
    }

    // The account signing out signed in again while its sign-out waited on
    // the server, its identity not yet read: taken for another account's
    // session, the sign-out took its row, its synced contacts and calendars
    // and its push.
    @Test
    fun `an account signed in again as its sign-out waits on the server keeps its row`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = waiting(asked, answered)
        model.start("feeds")
        until { ready(1) }
        assertNotNull(MochiAccount.byIdentity(context, "A"))
        // Cleared as the sign-out ends.
        RegistrationStore(context).success(Registration(base, PushTransport.TRANSPORT_FCM, "credential", System.currentTimeMillis()))
        model.logout()
        until { asked.isCompleted }
        aside { session.saveSession("sa2", origin = base) }
        answered.complete(Unit)
        idle { RegistrationStore(context).last() == null }
        settle()
        assertEquals("sa2", runBlocking { session.currentToken.first() })
        assertNotNull("THE POINT: its row stays", MochiAccount.byIdentity(context, "A"))
        assertTrue("THE POINT: and its push", unregistered.isEmpty())
    }

    // Another account signed in on the screen the sign-out left up, its
    // identity not yet read as the sign-out ended: the account signed out
    // stayed on the phone, its sealed session still live, once the session
    // turned out to be the other's.
    @Test
    fun `an account signed out as another signs in goes once the other is known`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = waiting(asked, answered)
        model.start("feeds")
        until { ready(1) }
        // Cleared as the sign-out ends.
        RegistrationStore(context).success(Registration(base, PushTransport.TRANSPORT_FCM, "credential", System.currentTimeMillis()))
        model.logout()
        until { asked.isCompleted }
        aside { session.saveSession("sb", origin = base) }
        answered.complete(Unit)
        idle { RegistrationStore(context).last() == null }
        settle()
        assertNotNull("the session may be A's", MochiAccount.byIdentity(context, "A"))
        assertTrue(unregistered.isEmpty())
        model.onAuthSuccess()
        until { ready(2) }
        settle()
        assertEquals("B", runBlocking { session.getBoundIdentity() })
        assertNull("THE POINT: A goes once the session is known to be B's", MochiAccount.byIdentity(context, "A"))
        assertEquals("THE POINT: and its push", listOf("A"), unregistered.toList())
        assertEquals("sb", MochiAccount.byIdentity(context, "B")?.session)
    }

    // A sign-in whose identity read failed keeps the binding of the account
    // before it: signing it out took that account off the phone, and its
    // push.
    @Test
    fun `a sign-out after an identity read that failed leaves the account before it on the phone`() {
        val torn = CompletableDeferred<Unit>()
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(
            session, auth, preferences, socket, store, context,
            teardown = { torn.complete(Unit) },
        ) { }
        model.start("feeds")
        until { ready(1) }
        answering = false
        aside { session.saveSession("sb", origin = base) }
        model.onAuthSuccess()
        until { ready(2) }
        assertEquals("the account before stays bound", "A", runBlocking { session.getBoundIdentity() })
        model.logout()
        until { torn.isCompleted }
        settle()
        assertNull(runBlocking { session.currentToken.first() })
        assertEquals("THE POINT: A stays on the phone", "sa", MochiAccount.byIdentity(context, "A")?.session)
        assertTrue("THE POINT: and keeps its push", unregistered.isEmpty())
    }

    /**
     * A view model whose sign-out, [asked] once it waits on the server, asks
     * for an edit of the session store the moment [answered] lets it go, on
     * the main looper, as each of the sign-out's own edits is asked for.
     */
    private fun editing(asked: CompletableDeferred<Unit>, answered: CompletableDeferred<Unit>): AppBootstrapViewModel {
        model.viewModelScope.cancel()
        return AppBootstrapViewModel(session, auth, preferences, socket, store, context, teardown = { }) {
            asked.complete(Unit)
            answered.await()
            session.clearOAuthReturn()
        }
    }

    /** A view model whose sign-out hands [departed] the account whose push accounts it removes. */
    private fun hearing(departed: CompletableDeferred<Departure>): AppBootstrapViewModel {
        model.viewModelScope.cancel()
        return AppBootstrapViewModel(session, auth, preferences, socket, store, context, teardown = { }) { departure ->
            departed.complete(departure)
        }
    }

    // The sign-out removed the push account of the account bound, through
    // whichever server was held as the removal was sent.
    @Test
    fun `a sign-out removes the push accounts of the account its session signs in, on that session's server`() {
        val departed = CompletableDeferred<Departure>()
        model = hearing(departed)
        model.start("feeds")
        until { ready(1) }
        model.logout()
        until { departed.isCompleted }
        val departure = runBlocking { departed.await() }
        assertEquals("THE POINT: A's", "A", departure.identity)
        assertEquals("THE POINT: with A's session", "sa", departure.session)
        assertEquals("THE POINT: on its server", base, departure.server)
    }

    // A sign-in whose identity read failed keeps the binding of the account
    // before it: its sign-out removed that account's push account, with a
    // token for the session signing out.
    @Test
    fun `a sign-out after an identity read that failed removes no push account of the account before it`() {
        val departed = CompletableDeferred<Departure>()
        model = hearing(departed)
        model.start("feeds")
        until { ready(1) }
        answering = false
        aside { session.saveSession("sb", origin = base) }
        model.onAuthSuccess()
        until { ready(2) }
        assertEquals("the account before stays bound", "A", runBlocking { session.getBoundIdentity() })
        model.logout()
        until { departed.isCompleted }
        val departure = runBlocking { departed.await() }
        assertNull("THE POINT: no account is named", departure.identity)
        assertEquals("sb", departure.session)
    }

    // A sign-out still under way as the test above ended had an edit of the
    // session store waiting on the main looper, which nothing ran again: the
    // store held every edit after it, and the next test's start, which keeps
    // its session with the main thread blocked, waited for ever.
    @Test
    fun `a sign-out under way as a test ends is finished with it`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = editing(asked, answered)
        model.start("feeds")
        until { ready(1) }
        model.logout()
        until { asked.isCompleted }
        // Let go here, on the main thread, the sign-out asks for its edit at
        // once, and the main looper is run no more.
        answered.complete(Unit)
        finish()
        // Asked for with the main thread blocked, as the next test's start asks.
        val kept = runBlocking { withTimeoutOrNull(5_000) { session.clearOAuthReturn() } }
        assertNotNull("THE POINT: the store takes the next edit", kept)
        assertNull("the sign-out has ended", runBlocking { session.currentToken.first() })
    }

    // A start's edit of the session store waited on the main looper as the
    // test kept another session, as the sign-in screen does, with the main
    // thread blocked: the store held the session's edit behind the start's,
    // and the main thread waited on it for ever.
    @Test
    fun `a session kept as a view model's edit waits on the main looper is kept`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = editing(asked, answered)
        model.start("feeds")
        until { ready(1) }
        model.logout()
        until { asked.isCompleted }
        // Let go here, on the main thread, the sign-out asks for its edit at
        // once, which waits for the main looper to run it.
        answered.complete(Unit)
        assertTrue("THE POINT: kept", aside { session.saveSession("sb", origin = base) })
        assertEquals("sb", runBlocking { session.currentToken.first() })
    }

    // An accounts change heard as a sign-out waited on the server took up the
    // session it was taking, and the app went back to Ready until it ended.
    @Test
    fun `a session being signed out is not taken up again as it waits on the server`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = waiting(asked, answered)
        model.start("feeds")
        until { ready(1) }
        model.logout()
        until { asked.isCompleted }
        // Any account change tells every app.
        MochiAccount.upsert(context, "C", "Cy", "", "https://elsewhere.example", null, "sc")
        settle()
        assertEquals("THE POINT: still signing out", AuthStage.NeedsLogin(), (model.stage.value as? AuthStage.NeedsLogin)?.copy(entry = 0))
        answered.complete(Unit)
        idle { runBlocking { session.currentToken.first() } == null && MochiAccount.byIdentity(context, "A") == null }
        assertNull(runBlocking { session.currentToken.first() })
        assertNull(MochiAccount.byIdentity(context, "A"))
    }

    // A sign-in landing once the sign-out had cleared the session, before
    // push was torn down for no session being held: its push went.
    @Test
    fun `a sign-in landing as a sign-out ends keeps its push`() {
        val torn = AtomicInteger()
        val landed = AtomicBoolean(false)
        // Heard once the session is cleared, before push is torn down.
        removing = { _ ->
            runBlocking { session.saveSession("sb", origin = base) }
            landed.set(true)
        }
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(
            session, auth, preferences, socket, store, context,
            teardown = { torn.incrementAndGet() },
        ) { }
        model.start("feeds")
        until { ready(1) }
        model.logout()
        idle { landed.get() }
        settle()
        assertTrue(landed.get())
        assertEquals("sb", runBlocking { session.currentToken.first() })
        assertEquals("THE POINT: its push stays", 0, torn.get())
    }

    // A sign-in landing as push was torn down for no session being held: the
    // teardown went on with the sign-in's session in place, taking the push
    // it set up.
    @Test
    fun `a sign-in waits for push to be torn down`() {
        val during = AtomicReference<String?>("unread")
        val signed = CompletableDeferred<Unit>()
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(
            session, auth, preferences, socket, store, context,
            teardown = {
                thread {
                    runBlocking { session.saveSession("sb", origin = base) }
                    signed.complete(Unit)
                }
                // A second of the clock's, not the main looper's.
                withContext(Dispatchers.IO) { withTimeoutOrNull(1_000) { signed.await() } }
                during.set(session.currentToken.first())
            },
        ) { }
        model.start("feeds")
        until { ready(1) }
        model.logout()
        idle { during.get() != "unread" && signed.isCompleted }
        assertNull("THE POINT: no session is kept as push is torn down", during.get())
        assertEquals("the sign-in lands once it is", "sb", runBlocking { session.currentToken.first() })
    }

    // Push's teardown waits for a configure in flight, whose requests and
    // Firebase calls can take minutes, and a sign-in waited for all of it,
    // where it could be neither cancelled nor move the screen on.
    @Test
    fun `a sign-in is held off by push's teardown for a few seconds at most`() {
        val tearing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val torn = AtomicBoolean(false)
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(
            session, auth, preferences, socket, store, context,
            teardown = {
                tearing.complete(Unit)
                release.await()
                torn.set(true)
            },
        ) { }
        model.start("feeds")
        until { ready(1) }
        model.logout()
        until { tearing.isCompleted }
        val signed = AtomicBoolean(false)
        thread {
            runBlocking { session.saveSession("sb", origin = base) }
            signed.set(true)
        }
        try {
            // Past the patience on the clock, which the sign-in alone waits out.
            idle(seconds = 20) { signed.get() }
            assertTrue("THE POINT: the sign-in lands as the teardown goes on", signed.get())
            assertFalse(torn.get())
            assertEquals("sb", runBlocking { session.currentToken.first() })
        } finally {
            release.complete(Unit)
        }
        idle { torn.get() }
        assertTrue("THE POINT: the teardown, let go, goes on to its end", torn.get())
    }

    // Push's teardown switched threads before it asked for the lock every
    // configure takes: a sign-in let through as it did could have its
    // configure take the lock first, and its push taken by the teardown after.
    @Test
    fun `push's teardown holds the configure lock before it first suspends`() {
        check(!PushTransport.configureMutex.isLocked)
        val held = AtomicBoolean(false)
        runBlocking {
            val tearing = launch(start = CoroutineStart.UNDISPATCHED) { PushTransport.tearDown(context) }
            held.set(PushTransport.configureMutex.isLocked)
            withTimeout(10_000) { tearing.join() }
        }
        assertTrue("THE POINT", held.get())
        assertFalse(PushTransport.configureMutex.isLocked)
    }

    // A configure that finished just before a sign-out's teardown, for the
    // account then signed in again, had the sign-in's own configure skipped
    // as already made: push stayed off until a resume ten seconds on.
    @Test
    fun `push's teardown forgets the configure before it`() {
        val key = "$base|A"
        try {
            PushTransport.configured = PushTransport.Configured(key, SystemClock.elapsedRealtime())
            assertFalse("the configure just made stands", PushTransport.due(key))
            runBlocking { withTimeout(10_000) { PushTransport.tearDown(context) } }
            assertTrue("THE POINT", PushTransport.due(key))
        } finally {
            PushTransport.configured = null
        }
    }

    // A sign-in refused before it was bound, as the account signed out while
    // it was held waited to learn whose it was: the account stayed on the
    // phone, still bound, and the next start signed it back in.
    @Test
    fun `an account signed out as another signs in is not signed in again once the other is refused`() {
        // Y is the phone's for another server.
        MochiAccount.upsert(context, "Y", "Y", "", "https://elsewhere.example", null, "sy-there")
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = waiting(asked, answered)
        model.start("feeds")
        until { ready(1) }
        // Cleared as the sign-out ends.
        RegistrationStore(context).success(Registration(base, PushTransport.TRANSPORT_FCM, "credential", System.currentTimeMillis()))
        model.logout()
        until { asked.isCompleted }
        // Y signs in here on the screen the sign-out left up.
        aside { session.saveSession("sy", origin = base) }
        answered.complete(Unit)
        idle { RegistrationStore(context).last() == null }
        settle()
        assertNotNull("the session may be A's", MochiAccount.byIdentity(context, "A"))
        model.onAuthSuccess()
        until { runBlocking { session.currentToken.first() } == null }
        settle()
        // The next start.
        model.viewModelScope.cancel()
        model = AppBootstrapViewModel(session, auth, preferences, socket, store, context) { }
        model.start("feeds")
        until { decided() }
        settle()
        assertNull("THE POINT: A is not signed in again", runBlocking { session.currentToken.first() })
        assertNull("THE POINT: nor left on the phone", MochiAccount.byIdentity(context, "A"))
        assertEquals("THE POINT: and its push is retired", listOf("A"), unregistered.toList())
    }

    // A start refused with a 401 signed out its session and the account
    // signed out while it was held, but left that account's UnifiedPush
    // registration with the distributor: only the app's own sign-out retired it.
    @Test
    fun `an account signed out as another signs in has its push retired when the other's start is refused`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = waiting(asked, answered)
        model.start("feeds")
        until { ready(1) }
        // Cleared as the sign-out ends.
        RegistrationStore(context).success(Registration(base, PushTransport.TRANSPORT_FCM, "credential", System.currentTimeMillis()))
        model.logout()
        until { asked.isCompleted }
        aside { session.saveSession("sb", origin = base) }
        answered.complete(Unit)
        idle { RegistrationStore(context).last() == null }
        settle()
        assertTrue(unregistered.isEmpty())
        // B's session has ended on the server.
        minting = { _ -> MockResponse().setResponseCode(401).setBody("""{"error": "authentication_required"}""") }
        model.onAuthSuccess()
        until { runBlocking { session.currentToken.first() } == null }
        settle()
        assertNull(MochiAccount.byIdentity(context, "A"))
        assertEquals("THE POINT", listOf("A"), unregistered.toList())
    }

    // A session kept by an earlier release, which recorded no identity with
    // it, signed out as another account signed in: the sign-out could not
    // tell whose it was, and its account stayed on the phone.
    @Test
    fun `an account whose session predates recorded identities is signed out though another signs in as it waits`() {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        model = waiting(asked, answered)
        model.start("feeds")
        until { ready(1) }
        assertEquals("sa", MochiAccount.byIdentity(context, "A")?.session)
        // As an earlier release left A's session: no identity recorded with it.
        aside { session.saveSession("sa", origin = base) }
        model.logout()
        until { asked.isCompleted }
        aside { session.saveSession("sb", origin = base) }
        answered.complete(Unit)
        settle()
        model.onAuthSuccess()
        until { ready(2) }
        settle()
        assertEquals("B", runBlocking { session.getBoundIdentity() })
        assertNull("THE POINT", MochiAccount.byIdentity(context, "A"))
        assertEquals(listOf("A"), unregistered.toList())
    }

    // Another app signed the account bound out, and another account was taken
    // up before this app heard: that one was signed out in its place.
    @Test
    fun `an account taken up as another app signs out the one bound keeps its session`() {
        MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
        model.start("feeds")
        until { ready(1) }
        settle()
        // B's session is kept, and the binding not yet moved, as taking B up does.
        MochiAccount.remove(context, "A")
        // On the main thread, not aside: the removal has already started the
        // accounts handler, parked on the main looper, and B's session must
        // land before it runs, or the handler meets A still bound and this
        // test no longer turns on the owner check. No edit of a view model's
        // waits on the looper here, so blocking it cannot hang.
        runBlocking { session.saveSession("sb", "B", base) }
        settle()
        assertEquals("THE POINT: B's session stays", "sb", runBlocking { session.currentToken.first() })
        assertNotNull(MochiAccount.byIdentity(context, "B"))
    }

    // Leaving the app cancelled the start once the refused account was bound,
    // before the binding could be undone: it stayed bound, with this server's
    // session.
    @Test
    fun `a refused identity's binding is undone though leaving the app cancels the start`() {
        MochiAccount.upsert(context, "A", "A", "", base, null, "older")
        MochiAccount.upsert(context, "B", "B", "", base, null, "sb")
        val garbled = "sealed:" + Base64.getEncoder().encodeToString(Random(13).nextBytes(48))
        context.getSharedPreferences("mochi_sessions", Context.MODE_PRIVATE).edit().putString("B", garbled).commit()
        aside { session.setBoundAccount("B") }
        settle()
        // Once the session is bound to A, past the check, A's row names
        // another server, as in the test above.
        val moved = AtomicBoolean(false)
        val watching = CoroutineScope(Dispatchers.Unconfined).launch {
            session.account.collect { account ->
                if (account == "A $base" && moved.compareAndSet(false, true)) {
                    val manager = AccountManager.get(context)
                    val row = manager.getAccountsByType(MochiAccount.TYPE).first { row -> manager.getUserData(row, "identity") == "A" }
                    manager.setUserData(row, "server", "https://honest.example")
                }
            }
        }
        // Binding A forgets what the phone held for B, the image cache among
        // it: the app is left there, once A is bound and before the binding
        // is undone.
        val left = AtomicBoolean(false)
        val memory = MemoryCache.Builder().maxSizeBytes(1 shl 20).build()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context).memoryCache {
                object : MemoryCache by memory {
                    override fun clear() {
                        memory.clear()
                        if (moved.get() && left.compareAndSet(false, true)) model.viewModelScope.cancel()
                    }
                }
            }.build()
        )
        try {
            model.start("feeds")
            idle { left.get() && runBlocking { session.getBoundIdentity() } == "B" }
            settle()
        } finally {
            watching.cancel()
            SingletonImageLoader.reset()
        }
        assertTrue("left once A was bound", left.get())
        assertEquals("THE POINT: the binding before is put back", "B", runBlocking { session.getBoundIdentity() })
        val held = MochiAccount.byIdentity(context, "A")!!
        assertEquals("https://honest.example", held.server)
        assertEquals("its row keeps its session", "older", held.session)
    }

    // The server holding the identity is another app's word: one stored with
    // a user name and password was named on screen as stored.
    @Test
    fun `a server stored with a password is named without it`() {
        MochiAccount.upsert(context, "A", "A", "", "https://user:secret@honest.example", null, "honest")
        settle()
        model.start("feeds")
        until { decided() }
        settle()
        val failure = (model.stage.value as AuthStage.NeedsLogin).failure
        assertEquals("THE POINT: its host alone", MochiError.Local(R.string.auth_error_other_server, listOf("honest.example")), failure)
        assertFalse(failure!!.userMessage().contains("secret"))
    }

    // Named inside a right-to-left sentence, an address unisolated had its
    // parts reordered among the sentence's.
    @Test
    fun `the server holding the identity is isolated for its direction`() {
        MochiAccount.upsert(context, "A", "A", "", "https://honest.example", null, "honest")
        settle()
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ar"))
        try {
            model.start("feeds")
            until { decided() }
            settle()
        } finally {
            Locale.setDefault(before)
        }
        val named = ((model.stage.value as AuthStage.NeedsLogin).failure as MochiError.Local).arguments.single()
        // Left-to-right embedding, and the pop that ends it.
        val embedded = "${Char(0x202A)}https://honest.example${Char(0x202C)}"
        assertTrue("THE POINT: embedded left to right in $named", named.contains(embedded))
    }
}
