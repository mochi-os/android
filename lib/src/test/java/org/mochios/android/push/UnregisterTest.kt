// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.notifications.NotificationsRepository
import org.mochios.android.websocket.MochiWebSocket
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sign-out drops the server's push accounts of the account its session signs
 * in before it retires the UnifiedPush registration made for it, which is the
 * instance PushTransport registered; which instance is retired is the
 * sign-out's, and its tests are [org.mochios.android.ui.AccountSwitchTest]'s
 * and [RetirementTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnregisterTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var sessions: SessionManager

    @Before
    fun begin() {
        FakeKeystore.install()
        sessions = SessionManager(context)
        runBlocking { sessions.signOut(sessions.occupant().session) }
    }

    // Swallowed with the failures, a cancellation let the sign-out around it
    // go on in a cancelled job, which stopped at its next suspension before
    // the session went.
    @Test
    fun `a push account's removal cancelled as it is asked does not go on as though it ended`() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/_/token") {
                    return MockResponse().setHeader("Content-Type", "application/json").setBody("""{"token": "t", "asset": ""}""")
                }
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"data": {}}""")
            }
        }
        server.start()
        try {
            val origin = server.url("/").toString().trimEnd('/')
            val store = PushAccountStore(context).apply { store("i1", "account1") }
            runBlocking { sessions.setBoundAccount("i1") }
            val deps = object : PushEntryPoint {
                override fun sessionManager(): SessionManager = sessions
                override fun okHttpClient(): OkHttpClient = error("not used")
                override fun authRepository(): AuthRepository = error("not used")
                override fun notificationsRepository(): NotificationsRepository = error("not used")
                override fun pushAccountStore(): PushAccountStore = store
                override fun deviceStore(): DeviceStore = error("not used")
                override fun webSocket(): MochiWebSocket = error("not used")
            }
            val went = AtomicBoolean(false)
            val removing = CoroutineScope(Dispatchers.IO).launch {
                PushService.removeAccount(deps, Departure("i1", "s1", origin))
                went.set(true)
            }
            check(asked.await(5, TimeUnit.SECONDS)) { "the removal was never asked" }
            runBlocking { removing.cancelAndJoin() }
            assertFalse("THE POINT", went.get())
            assertEquals("still held, for the next sign-out to remove", "account1", store.read("i1"))
        } finally {
            answer.countDown()
            server.shutdown()
        }
    }
}
