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
 *
 * An account switch keeps the next account's session before it moves the
 * binding, so in between the binding names the account switched away from
 * while a token minted is the next account's: neither a registration nor a
 * removal is posted for the account bound then, nor anything kept for it.
 * The same holds for an FCM registration's answer, which is kept under the
 * account it was posted for, and only while that account is still the one
 * bound and signed in. With no account bound, an FCM registration is not
 * posted at all.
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

    /** Runs once, as the next token is asked for, before the mint begins. */
    @Volatile private var asking: () -> Unit = {}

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
                    // The token is the account's whose session asks for it.
                    "/_/token" -> {
                        minted.incrementAndGet()
                        val signed = runBlocking { session.occupant().identity }
                        minting()
                        json("""{"token": "token-$signed", "asset": ""}""")
                    }
                    "/notifications/-/push/register", "/notifications/-/push/register/fcm" -> {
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
            session.signOut(session.occupant().session)
            session.setServerUrl(origin())
        }
        adopt("B")
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        deps = object : PushEntryPoint {
            override fun sessionManager(): SessionManager = session
            override fun okHttpClient(): OkHttpClient = OkHttpClient()
            override fun authRepository(): AuthRepository {
                val hook = asking
                asking = {}
                hook()
                return auth
            }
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

    /** Bind [instance], leaving the session held as it is. */
    private fun bind(instance: String) = runBlocking { session.setBoundAccount(instance) }

    /** Keep [instance]'s session, the first half of a switch to it, which binds it after. */
    private fun enter(instance: String) = runBlocking { session.saveSession("s-$instance", instance, origin()) }

    /** Switch to [instance], as the account picker does: its session kept, then the account bound. */
    private fun adopt(instance: String) {
        enter(instance)
        bind(instance)
    }

    /** This phone's FCM registration, as the account bound makes it. */
    private fun install(): FcmRegistrar.Outcome = runBlocking {
        withTimeout(10_000) {
            FcmRegistrar.registerFor(deps, context, OkHttpClient(), origin(), "installation", keys = { FcmKeys.Public("auth", "key") })
        }
    }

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
        adopt("A")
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
        adopt("A")
        accounts.store("A", "old-A")
        minting = { bind("B") }
        retire("A")
        assertEquals("THE POINT: nothing removed, and still owed", listOf(emptyList<String>(), null, setOf("old-A")), owed())
    }

    // CONTROL: a registration retired for the account bound is removed at
    // once with its token, and forgotten once the server confirms.
    @Test
    fun `a registration retired for the account bound is removed with its token`() {
        adopt("A")
        accounts.store("A", "old-A")
        retire("A")
        assertEquals(listOf(listOf("remove old-A token-A"), null, emptySet<String>()), owed())
    }

    @Test
    fun `a removal the server does not confirm stays owed, and one it no longer holds is forgotten`() {
        adopt("A")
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

    // A switch from A to B part way: B's session kept, A still bound. The
    // binding alone let A's endpoint be posted with B's token, tying A's
    // endpoint to B on the server.
    @Test
    fun `an endpoint announced for the account bound while the next account's session is kept is neither posted nor kept`() {
        adopt("A")
        enter("B")
        announce("A")
        assertEquals("THE POINT: nothing posted, nothing kept", listOf(emptyList<String>(), null, null, false), left())
        assertEquals("nor a token minted", 0, minted.get())
    }

    @Test
    fun `a registration retired for the account bound while the next account's session is kept is not removed, and stays owed`() {
        adopt("A")
        accounts.store("A", "old-A")
        enter("B")
        retire("A")
        assertEquals("THE POINT: nothing asked, and the removal owed", listOf(emptyList<String>(), null, setOf("old-A")), owed())
        assertEquals("nor a token minted", 0, minted.get())
    }

    // The switch begins once the account is checked, before the token is
    // minted: the token is B's, though A is still bound.
    @Test
    fun `an endpoint whose next account's session is kept as its token is asked for is neither posted nor kept`() {
        adopt("A")
        asking = { enter("B") }
        announce("A")
        assertEquals("THE POINT: nothing posted, nothing kept", listOf(emptyList<String>(), null, null, false), left())
    }

    @Test
    fun `an owed removal whose next account's session is kept as its token is asked for is not sent`() {
        adopt("A")
        accounts.store("A", "old-A")
        asking = { enter("B") }
        retire("A")
        assertEquals("THE POINT: nothing removed, and still owed", listOf(emptyList<String>(), null, setOf("old-A")), owed())
    }

    @Test
    fun `an endpoint whose next account's session is kept as it is posted keeps nothing of the answer`() {
        adopt("A")
        registering = { enter("B") }
        announce("A")
        assertEquals("THE POINT: posted with A's token, and nothing kept", listOf(listOf("token-A"), null, null, false), left())
    }

    // CONTROL: the FCM registration of the account bound keeps its push
    // account under it, and the memo.
    @Test
    fun `an FCM registration keeps its push account under the account bound`() {
        assertEquals(FcmRegistrar.Outcome.REGISTERED, install())
        assertEquals(listOf(listOf("token-B"), null, "push-B", true), left())
    }

    // Posted with no account bound, the registration made the session's
    // account a push account no sign-out knew to remove: nothing was kept.
    @Test
    fun `an FCM registration with no account bound posts nothing`() {
        runBlocking { session.unbind("B", null) }
        assertEquals("THE POINT", FcmRegistrar.Outcome.UNBOUND, install())
        assertEquals("THE POINT: nothing posted, nothing kept", listOf(emptyList<String>(), null, null, false), left())
        assertEquals("nor a token minted", 0, minted.get())
    }

    // The answer was kept under whichever account was bound when it came:
    // B's push account filed under A, whose sign-out then removed B's push,
    // while B's own sign-out found nothing to remove.
    @Test
    fun `an FCM registration whose account is switched away from as it is posted keeps nothing of the answer`() {
        registering = { adopt("A") }
        install()
        assertEquals("THE POINT: posted with B's token, and nothing kept", listOf(listOf("token-B"), null, null, false), left())
    }

    @Test
    fun `an FCM registration whose next account's session is kept as it is posted keeps nothing of the answer`() {
        registering = { enter("A") }
        install()
        assertEquals("THE POINT: posted with B's token, and nothing kept", listOf(listOf("token-B"), null, null, false), left())
    }
}
