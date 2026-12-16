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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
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

/**
 * A sign-out removes the push accounts of the account its session signs in,
 * on that session's server, with a token minted from that session. It removed
 * the bound account's instead, through the shared client, which sends to
 * whichever server is chosen by then, with whatever token was cached, and
 * forgot the record on any answer: core answers a removal of a push account
 * the caller does not hold as done, so the record went while the server kept
 * pushing. The removals the account owed went unsent, and a push account kept
 * by a registration as the removal was asked was forgotten with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetirementTest {
    private val context = RuntimeEnvironment.getApplication()

    // Two servers on two sites: one reached as localhost, the other as
    // 127.0.0.1, both listening on the loopback.
    private lateinit var near: MockWebServer
    private lateinit var far: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var deps: PushEntryPoint
    private val accounts by lazy { PushAccountStore(context) }

    /** What a server was asked, in order: `here:mint <session>` or `here:remove <id> <token>`. */
    private val asked = CopyOnWriteArrayList<String>()

    /** The status a removal is answered with. */
    @Volatile private var removal = 200

    /** Runs as the removal of the push account it is given reaches a server, before it is answered. */
    @Volatile private var answering: (String) -> Unit = {}

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    /** A server called [name]: a session `s-X` mints the token `token-X`. */
    private fun serving(name: String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val cookie = request.getHeader("Cookie").orEmpty().substringAfter("session=", "").substringBefore(';')
            val token = request.getHeader("Authorization").orEmpty().removePrefix("Bearer ")
            return when (request.path) {
                "/_/token" -> {
                    asked += "$name:mint $cookie"
                    if (cookie.isEmpty()) {
                        MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json").setBody("""{"error": "authentication_required"}""")
                    } else {
                        json("""{"token": "token-${cookie.removePrefix("s-")}", "asset": ""}""")
                    }
                }
                "/notifications/-/accounts/remove" -> {
                    val id = request.body.readUtf8().removePrefix("id=")
                    asked += "$name:remove $id $token"
                    answering(id)
                    json("{}").setResponseCode(removal)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Before
    fun begin() {
        FakeKeystore.install()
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
        // A signs out of here. By the time its push accounts are removed,
        // another server is chosen and B, on it, signed in and bound.
        runBlocking {
            session.setServerUrl(there())
            session.saveSession("s-B", "B", there())
            session.setBoundAccount("B")
        }
        // The app's shared client: every request to the server chosen as it
        // goes, as its server interceptor sends it.
        val client = OkHttpClient.Builder()
            .addInterceptor(serverInterceptor { session.server.value })
            .cookieJar(session.cookieJar)
            .build()
        val retrofit = Retrofit.Builder()
            .baseUrl(there() + "/")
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
        // A holds a push account and owes the removal of one before it; B
        // holds its own.
        accounts.store("A", "old-A")
        accounts.owe("A")
        accounts.store("A", "push-A")
        accounts.store("B", "push-B")
    }

    @After
    fun end() {
        near.shutdown()
        far.shutdown()
    }

    /** The server A signs out of, whose site is localhost. */
    private fun here() = "http://localhost:${near.port}"

    /** The server chosen since, whose site is 127.0.0.1. */
    private fun there() = "http://127.0.0.1:${far.port}"

    /** The sign-out's removal of the push accounts of [departure]. */
    private fun retire(departure: Departure = Departure("A", "s-A", here())) = runBlocking {
        withTimeout(10_000) { PushService.removeAccount(deps, departure) }
    }

    @Test
    fun `a sign-out removes its own account's push accounts on its own server with a token from its own session`() {
        retire()
        assertEquals(
            "THE POINT: A's server alone is asked, with a token minted from A's session",
            listOf("here:mint s-A", "here:remove push-A token-A", "here:remove old-A token-A"),
            asked.toList(),
        )
        assertNull("THE POINT: A's push account is forgotten once removed", accounts.read("A"))
        assertEquals("THE POINT: and so are those it owed", emptySet<String>(), accounts.owed("A"))
        assertEquals("THE POINT: the account bound keeps its own", "push-B", accounts.read("B"))
    }

    @Test
    fun `a removal the server does not confirm is kept, and one it no longer holds is forgotten`() {
        removal = 503
        retire()
        assertEquals("THE POINT: refused, still held", "push-A", accounts.read("A"))
        assertEquals("THE POINT: and still owed", setOf("old-A"), accounts.owed("A"))
        removal = 404
        retire()
        assertNull("already gone, forgotten", accounts.read("A"))
        assertEquals(emptySet<String>(), accounts.owed("A"))
    }

    // A registration's answer kept as the removal was asked is another push
    // account, which the server still holds.
    @Test
    fun `a push account kept as the one before it is removed is not forgotten with it`() {
        answering = { id -> if (id == "push-A") accounts.store("A", "push-A2") }
        retire()
        assertEquals("THE POINT", "push-A2", accounts.read("A"))
    }

    // The session signs in an account not yet known: the binding names the
    // account before it, whose push accounts are not the session's to remove.
    @Test
    fun `a sign-out whose session's account is not known asks nothing`() {
        retire(Departure(null, "s-A", here()))
        assertEquals("THE POINT", emptyList<String>(), asked.toList())
        assertEquals("push-B", accounts.read("B"))
    }

    @Test
    fun `a sign-out whose session's server is not known asks nothing`() {
        retire(Departure("A", "s-A", null))
        assertEquals("THE POINT", emptyList<String>(), asked.toList())
        assertEquals("push-A", accounts.read("A"))
    }
}
