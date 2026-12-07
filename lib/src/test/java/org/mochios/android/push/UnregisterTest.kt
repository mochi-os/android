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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.notifications.NotificationsApi
import org.mochios.android.notifications.NotificationsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sign-out retires the UnifiedPush registration made for the signed-in
 * identity, which is the instance PushTransport registered - not the package
 * name, which was never registered, so the distributor kept a row for every
 * identity ever signed in. It drops the server's push account for the
 * identity first.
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
        runBlocking { sessions.clearAll() }
    }

    @Test
    fun `sign-out unregisters the bound identity`() {
        val retired = mutableListOf<String>()
        runBlocking {
            sessions.setBoundAccount("i1")
            MochiPushClient.unregisterBound(context, sessions) { instance -> retired += instance }
        }
        assertEquals(listOf("i1"), retired)
    }

    @Test
    fun `with no identity bound nothing is unregistered`() {
        val retired = mutableListOf<String>()
        runBlocking { MochiPushClient.unregisterBound(context, sessions) { instance -> retired += instance } }
        assertEquals(emptyList<String>(), retired)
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
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"data": {}}""")
            }
        }
        server.start()
        try {
            val api = Retrofit.Builder()
                .baseUrl(server.url("/notifications/"))
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(NotificationsApi::class.java)
            val store = PushAccountStore(context).apply { store("i1", "account1") }
            runBlocking { sessions.setBoundAccount("i1") }
            val went = AtomicBoolean(false)
            val removing = CoroutineScope(Dispatchers.IO).launch {
                PushService.removeAccount(sessions, store, NotificationsRepository(api))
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
