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

/**
 * A UnifiedPush endpoint is registered for the account bound only. An
 * account switched away from through the account picker stays registered
 * with the distributor, which may announce its endpoint again: posted with
 * the bound account's token, it was registered to that account, and that
 * account's push account was kept under the other's instance, so the other's
 * sign-out removed it on the server.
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

    private fun origin() = server.url("/").toString()

    @Before
    fun begin() {
        FakeKeystore.install()
        RegistrationStore(context).clear()
        accounts.clear("A")
        accounts.clear("B")
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/_/token" -> MockResponse().setHeader("Content-Type", "application/json").setBody("""{"token": "token-B", "asset": ""}""")
                "/notifications/-/push/register" -> {
                    posted += request.getHeader("Authorization").orEmpty().removePrefix("Bearer ")
                    MockResponse().setHeader("Content-Type", "application/json").setBody("""{"data": {"id": "push-B"}}""")
                }
                else -> MockResponse().setResponseCode(404)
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
        accounts.clear("A")
        accounts.clear("B")
    }

    /** The distributor announcing an endpoint for [instance]. */
    private fun announce(instance: String) = runBlocking {
        withTimeout(10_000) {
            MochiPushReceiver().register(context, deps, instance, "https://push.example/up/$instance", "auth", "key")
        }
    }

    /**
     * What the announcements left: the tokens registrations were posted with,
     * the push account kept for A and for B, and whether a registration is
     * remembered as made.
     */
    private fun left(): List<Any?> =
        listOf(posted.toList(), accounts.read("A"), accounts.read("B"), RegistrationStore(context).last() != null)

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
}
