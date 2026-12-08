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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A UnifiedPush endpoint is registered for the account bound only. An
 * account switched away from through the account picker stays registered
 * with the distributor, which may announce its endpoint again: posted with
 * the bound account's token, it was registered to that account, and that
 * account's push account was kept under the other's instance, so the other's
 * sign-out removed it on the server. The account is checked again as the
 * token is minted and as the server answers, since it can be switched
 * between the check and either.
 *
 * A registration the distributor retires has its push account removed with
 * that account's credentials alone: retired while another account is bound,
 * the removal was sent with the bound account's token, and the record of it
 * forgotten before the server answered, so the push account was never
 * removed. It is owed until the account is bound again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EndpointAccountTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var deps: PushEntryPoint
    private val accounts by lazy { PushAccountStore(context) }

    /** The token each registration was posted with, in order. */
    private val posted = CopyOnWriteArrayList<String>()

    /** Each removal and registration the server was asked for, in order: `remove <id> <token>` or `register <token>`. */
    private val asked = CopyOnWriteArrayList<String>()

    /** How many notifications tokens were minted. */
    private val minted = AtomicInteger()

    /** Runs as a token is minted, before it is answered. */
    @Volatile private var minting: () -> Unit = {}

    /** Runs as a registration is posted, before it is answered. */
    @Volatile private var registering: () -> Unit = {}

    /** The status a removal is answered with. */
    @Volatile private var removal = 200

    private fun origin() = server.url("/").toString()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Before
    fun begin() {
        FakeKeystore.install()
        RegistrationStore(context).clear()
        forget()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val token = request.getHeader("Authorization").orEmpty().removePrefix("Bearer ")
                return when (request.path) {
                    // The token is the account's bound as it is asked for.
                    "/_/token" -> {
                        minted.incrementAndGet()
                        val bound = runBlocking { session.getBoundIdentity() }
                        minting()
                        json("""{"token": "token-$bound", "asset": ""}""")
                    }
                    "/notifications/-/push/register" -> {
                        posted += token
                        asked += "register $token"
                        registering()
                        json("""{"data": {"id": "push-${token.removePrefix("token-")}"}}""")
                    }
                    "/notifications/-/accounts/remove" -> {
                        asked += "remove ${request.body.readUtf8().removePrefix("id=")} $token"
                        json("{}").setResponseCode(removal)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        session = SessionManager(context)
        // B is the account bound, switched to from A.
        runBlocking {
            session.clearAll()
            session.setServerUrl(origin())
            session.saveSession("s1", origin = origin())
            session.setBoundAccount("B")
        }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        deps = object : PushEntryPoint {
            override fun sessionManager(): SessionManager = session
            override fun okHttpClient(): OkHttpClient = OkHttpClient()
            override fun authRepository(): AuthRepository = auth
            override fun notificationsRepository(): NotificationsRepository = error("not used")
            override fun pushAccountStore(): PushAccountStore = accounts
            override fun deviceStore(): DeviceStore = DeviceStore(context)
            override fun webSocket(): MochiWebSocket = error("not used")
        }
    }

    @After
    fun end() {
        server.shutdown()
        RegistrationStore(context).clear()
        forget()
    }

    /** Forget every push account held for A and B, owed or not. */
    private fun forget() {
        for (instance in listOf("A", "B")) {
            accounts.clear(instance)
            accounts.owed(instance).forEach { account -> accounts.settled(instance, account) }
        }
    }

    /** Bind [instance], as the account picker does. */
    private fun bind(instance: String) = runBlocking { session.setBoundAccount(instance) }

    /** The distributor announcing an endpoint for [instance]. */
    private fun announce(instance: String) = runBlocking {
        withTimeout(10_000) {
            MochiPushReceiver().register(context, deps, instance, "https://push.example/up/$instance", "auth", "key")
        }
    }

    /** The distributor retiring [instance]'s registration. */
    private fun retire(instance: String) = runBlocking {
        withTimeout(10_000) { MochiPushReceiver().unregistered(deps, instance) }
    }

    /**
     * What the announcements left: the tokens registrations were posted with,
     * the push account kept for A and for B, and whether a registration is
     * remembered as made.
     */
    private fun left(): List<Any?> =
        listOf(posted.toList(), accounts.read("A"), accounts.read("B"), RegistrationStore(context).last() != null)

    /** What a retirement left: what the server was asked, A's push account kept, and those A owes removals of. */
    private fun owed(): List<Any?> = listOf(asked.toList(), accounts.read("A"), accounts.owed("A"))

    @Test
    fun `an endpoint announced for an account not bound is neither posted nor kept`() {
        announce("A")
        assertEquals("THE POINT: nothing posted, nothing kept", listOf(emptyList<String>(), null, null, false), left())
    }

    // CONTROL: the bound account's endpoint is posted with its token, and its
    // push account kept under it.
    @Test
    fun `an endpoint announced for the account bound is posted, and its push account kept`() {
        announce("B")
        assertEquals(listOf(listOf("token-B"), null, "push-B", true), left())
    }

    // Switched as the token was minted: the token is the next account's, so
    // the endpoint was registered to it and its push account kept under B.
    @Test
    fun `an endpoint whose account is switched away from as its token is minted is neither posted nor kept`() {
        minting = { bind("A") }
        announce("B")
        assertEquals("THE POINT: nothing posted, nothing kept", listOf(emptyList<String>(), null, null, false), left())
    }

    @Test
    fun `an endpoint whose account is switched away from as it is posted keeps nothing of the answer`() {
        registering = { bind("A") }
        announce("B")
        assertEquals("THE POINT: posted with B's token, and nothing kept", listOf(listOf("token-B"), null, null, false), left())
    }

    @Test
    fun `a registration retired while another account is bound is removed with no other account's token, and stays owed`() {
        accounts.store("A", "old-A")
        retire("A")
        assertEquals("THE POINT: nothing asked, and the removal owed", listOf(emptyList<String>(), null, setOf("old-A")), owed())
        assertEquals("nor a token minted for the account bound", 0, minted.get())
    }

    @Test
    fun `an owed removal is settled with the account's own token once it is bound again, before it registers`() {
        accounts.store("A", "old-A")
        retire("A")
        bind("A")
        announce("A")
        assertEquals(
            "THE POINT: removed with A's token, then registered",
            listOf(listOf("remove old-A token-A", "register token-A"), "push-A", emptySet<String>()),
            owed(),
        )
    }

    // An owed removal whose account is switched away from as its token is
    // minted holds the next account's token.
    @Test
    fun `an owed removal is not sent once another account is bound as its token is minted`() {
        bind("A")
        accounts.store("A", "old-A")
        minting = { bind("B") }
        retire("A")
        assertEquals("THE POINT: nothing removed, and still owed", listOf(emptyList<String>(), null, setOf("old-A")), owed())
    }

    // CONTROL: a registration retired for the account bound is removed at
    // once with its token, and forgotten once the server confirms.
    @Test
    fun `a registration retired for the account bound is removed with its token`() {
        bind("A")
        accounts.store("A", "old-A")
        retire("A")
        assertEquals(listOf(listOf("remove old-A token-A"), null, emptySet<String>()), owed())
    }

    @Test
    fun `a removal the server does not confirm stays owed, and one it no longer holds is forgotten`() {
        bind("A")
        accounts.store("A", "old-A")
        removal = 503
        retire("A")
        assertEquals("THE POINT: refused, still owed", listOf(listOf("remove old-A token-A"), null, setOf("old-A")), owed())
        removal = 404
        retire("A")
        assertEquals(
            "already gone, forgotten",
            listOf(listOf("remove old-A token-A", "remove old-A token-A"), null, emptySet<String>()),
            owed(),
        )
    }
}
