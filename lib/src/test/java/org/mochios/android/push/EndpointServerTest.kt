// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.Pinned
import org.mochios.android.api.serverInterceptor
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.notifications.NotificationsRepository
import org.mochios.android.websocket.MochiWebSocket
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A UnifiedPush endpoint's registration, an FCM installation's, this device's,
 * the push setup asked for and the push account removals an account owes are
 * posted with that account's notifications token through the shared client,
 * which sends each request to whichever server is chosen as it goes. Another
 * server chosen after the account was asked after had the token sent there,
 * which could replay it to the account's own server as the account. Each goes
 * to the server its token is for or to none, and the removals stop once
 * another account is taken up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EndpointServerTest {
    private val context = RuntimeEnvironment.getApplication()

    // Two servers on two sites: one reached as localhost, the other as
    // 127.0.0.1, both listening on the loopback.
    private lateinit var near: MockWebServer
    private lateinit var far: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var deps: PushEntryPoint
    private val accounts by lazy { PushAccountStore(context) }

    /** Each removal and registration a server was asked for: `here:remove <id> <token>` or `there:register <token>`. */
    private val asked = CopyOnWriteArrayList<String>()

    /** Runs as a removal or registration reaches a server, before it is answered. */
    @Volatile private var answering: () -> Unit = {}

    /** Runs as a removal or registration sets out, before the client sends it to the server chosen. */
    @Volatile private var sending: () -> Unit = {}

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    /** A server called [name]: its tokens are the account's whose session asks for one. */
    private fun serving(name: String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val token = request.getHeader("Authorization").orEmpty().removePrefix("Bearer ")
            return when (request.path) {
                "/_/token" -> json("""{"token": "token-${runBlocking { session.occupant().identity }}", "asset": ""}""")
                "/notifications/-/accounts/remove" -> {
                    asked += "$name:remove ${request.body.readUtf8().removePrefix("id=")} $token"
                    answering()
                    json("{}")
                }
                "/notifications/-/push/register" -> {
                    asked += "$name:register $token"
                    answering()
                    json("""{"data": {"id": "push-${token.removePrefix("token-")}"}}""")
                }
                "/notifications/-/push/register/fcm" -> {
                    asked += "$name:fcm $token"
                    json("""{"data": {"id": "fcm-${token.removePrefix("token-")}"}}""")
                }
                "/notifications/-/device/register" -> {
                    asked += "$name:device $token"
                    json("{}")
                }
                "/notifications/-/push/setup" -> {
                    asked += "$name:setup $token"
                    json("""{"data": {"transport": "unifiedpush"}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Before
    fun begin() {
        FakeKeystore.install()
        RegistrationStore(context).clear()
        forget()
        near = MockWebServer().apply {
            dispatcher = serving("here")
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        far = MockWebServer().apply {
            dispatcher = serving("there")
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        session = SessionManager(context)
        runBlocking { session.signOut(session.occupant().session) }
        adopt("A", here())
        // The app's shared client: every request to the server chosen as it
        // goes, as its server interceptor sends it.
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath.startsWith("/notifications/")) sending()
                chain.proceed(chain.request())
            }
            .addInterceptor(serverInterceptor { session.server.value })
            .build()
        val retrofit = Retrofit.Builder()
            .baseUrl(here() + "/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        deps = object : PushEntryPoint {
            override fun sessionManager(): SessionManager = session
            override fun okHttpClient(): OkHttpClient = client
            override fun authRepository(): AuthRepository = auth
            override fun notificationsRepository(): NotificationsRepository = error("not used")
            override fun pushAccountStore(): PushAccountStore = accounts
            override fun deviceStore(): DeviceStore = DeviceStore(context)
            override fun webSocket(): MochiWebSocket = error("not used")
        }
    }

    @After
    fun end() {
        near.shutdown()
        far.shutdown()
        RegistrationStore(context).clear()
        forget()
    }

    /** Forget every push account held for A, B and C, owed or not. */
    private fun forget() {
        for (instance in listOf("A", "B", "C")) {
            accounts.clear(instance)
            accounts.owed(instance).forEach { account -> accounts.settled(instance, account) }
        }
    }

    /** The server A signs in to, whose site is localhost. */
    private fun here() = "http://localhost:${near.port}"

    /** Another server, whose site is 127.0.0.1. */
    private fun there() = "http://127.0.0.1:${far.port}"

    /** Take up [instance] on [server], as the account picker does: the server chosen, the account's session kept, then the account bound. */
    private fun adopt(instance: String, server: String) = runBlocking {
        session.setServerUrl(server)
        session.saveSession("s-$instance", instance, server)
        session.setBoundAccount(instance)
    }

    /** Choose [there], which signs out of [here]. */
    private fun move() = runBlocking { session.setServerUrl(there()) }

    /** [block], the first time the hook it is made into runs and never again. */
    private fun once(block: () -> Unit): () -> Unit {
        val done = AtomicBoolean(false)
        return { if (done.compareAndSet(false, true)) block() }
    }

    /** A owing removals of [ids], as the distributor retiring each registration that kept one leaves it. */
    private fun owing(vararg ids: String) {
        for (id in ids) {
            accounts.store("A", id)
            accounts.owe("A")
        }
    }

    /** A's owed removals settled, as when A is next bound; what that threw, if anything. */
    private fun settle(): Throwable? =
        runCatching { runBlocking { withTimeout(10_000) { settleRemovals(deps, "A") } } }.exceptionOrNull()

    /** The distributor announcing an endpoint for A; what posting it threw, if anything. */
    private fun announce(): Throwable? = runCatching {
        runBlocking {
            withTimeout(10_000) { MochiPushReceiver().register(context, deps, "A", "https://push.example/up/A", "auth", "key") }
        }
    }.exceptionOrNull()

    /** The ids of the push accounts a server was asked to remove. */
    private fun removed(): List<String> = asked.map { entry -> entry.substringAfter("remove ").substringBefore(' ') }

    // CONTROL: nothing switches, and each removal reaches A's server with A's
    // token.
    @Test
    fun `owed removals are sent to the account's server with its token`() {
        owing("old-1", "old-2")
        assertNull(settle())
        assertEquals(setOf("here:remove old-1 token-A", "here:remove old-2 token-A"), asked.toSet())
        assertEquals(emptySet<String>(), accounts.owed("A"))
    }

    // An account on another server taken up as the first removal was asked:
    // the next went there with A's token.
    @Test
    fun `owed removals send A's token to no server chosen as one is asked`() {
        owing("old-1", "old-2")
        answering = once { adopt("C", there()) }
        settle()
        assertEquals("THE POINT: the other server is asked nothing", emptyList<String>(), asked.filter { entry -> entry.startsWith("there:") })
        assertEquals("A's server is asked the first alone", 1, asked.size)
        assertEquals("the other is owed still", setOf("old-1", "old-2") - removed().toSet(), accounts.owed("A"))
    }

    // Another server chosen once A was asked after, as the removal set out.
    @Test
    fun `an owed removal is sent to no server chosen as it sets out`() {
        owing("old-1")
        sending = once { move() }
        val thrown = settle()
        assertEquals("THE POINT: neither server is asked", emptyList<String>(), asked.toList())
        assertTrue("refused unsent", thrown is Pinned.Refused)
        assertEquals("owed still", setOf("old-1"), accounts.owed("A"))
    }

    // Another account on the same server taken up as the first removal was
    // asked: the next was asked with A's token while B was bound.
    @Test
    fun `owed removals stop once another account is taken up as one is asked`() {
        owing("old-1", "old-2")
        answering = once { adopt("B", here()) }
        settle()
        assertEquals("THE POINT: the first alone is asked", 1, asked.size)
        assertEquals("the other is owed still", setOf("old-1", "old-2") - removed().toSet(), accounts.owed("A"))
    }

    // CONTROL: nothing switches, and the endpoint reaches A's server.
    @Test
    fun `an endpoint is posted to the account's server with its token`() {
        assertNull(announce())
        assertEquals(listOf("here:register token-A"), asked.toList())
        assertEquals("push-A", accounts.read("A"))
    }

    // Another server chosen once A was asked after, as the endpoint set out.
    @Test
    fun `an endpoint is posted to no server chosen as it sets out`() {
        sending = once { move() }
        val thrown = announce()
        assertEquals("THE POINT: neither server is asked", emptyList<String>(), asked.toList())
        assertTrue("refused unsent", thrown is Pinned.Refused)
        assertNull("nothing kept", accounts.read("A"))
        assertNull(RegistrationStore(context).last())
    }

    /** This phone's FCM registration, as A makes it on its server. */
    private fun install(): FcmRegistrar.Outcome = runBlocking {
        withTimeout(10_000) {
            FcmRegistrar.registerFor(deps, context, deps.okHttpClient(), here(), "installation", keys = { FcmKeys.Public("auth", "key") })
        }
    }

    /** This device's registration, as push's configure makes it on A's server. */
    private fun device(): Boolean = runBlocking {
        withTimeout(10_000) { DeviceRegistrar.register(deps, context, deps.okHttpClient(), here()) }
    }

    /** A's server's push setup, as push's configure asks for it; what asking threw, if anything. */
    private fun setup(): Result<String?> = runCatching {
        runBlocking {
            withTimeout(10_000) { PushTransport.fetchSetup(deps.authRepository(), deps.okHttpClient(), here())?.optString("transport") }
        }
    }

    // CONTROL: nothing switches, and the installation reaches A's server.
    @Test
    fun `an FCM registration is posted to the account's server with its token`() {
        assertEquals(FcmRegistrar.Outcome.REGISTERED, install())
        assertEquals(listOf("here:fcm token-A"), asked.toList())
        assertEquals("fcm-A", accounts.read("A"))
    }

    @Test
    fun `an FCM registration is posted to no server chosen as it sets out`() {
        sending = once { move() }
        val outcome = install()
        assertEquals("THE POINT: neither server is asked", emptyList<String>(), asked.toList())
        assertEquals("refused unsent", FcmRegistrar.Outcome.FAILED, outcome)
        assertNull("nothing kept", accounts.read("A"))
        assertNull(RegistrationStore(context).last())
    }

    // CONTROL: nothing switches, and the device reaches A's server.
    @Test
    fun `a device registration is posted to the account's server with its token`() {
        assertTrue(device())
        assertEquals(listOf("here:device token-A"), asked.toList())
    }

    @Test
    fun `a device registration is posted to no server chosen as it sets out`() {
        sending = once { move() }
        val accepted = device()
        assertEquals("THE POINT: neither server is asked", emptyList<String>(), asked.toList())
        assertFalse("refused unsent", accepted)
    }

    // CONTROL: nothing switches, and the setup is asked of A's server.
    @Test
    fun `push setup is asked of the account's server with its token`() {
        assertEquals("unifiedpush", setup().getOrThrow())
        assertEquals(listOf("here:setup token-A"), asked.toList())
    }

    @Test
    fun `push setup is asked of no server chosen as it sets out`() {
        sending = once { move() }
        val thrown = setup().exceptionOrNull()
        assertEquals("THE POINT: neither server is asked", emptyList<String>(), asked.toList())
        assertTrue("refused unsent", thrown is Pinned.Refused)
    }
}
