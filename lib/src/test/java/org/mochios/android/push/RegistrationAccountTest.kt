// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import kotlinx.coroutines.runBlocking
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The phone's FCM installation and keys are the same for every account
 * signed in on one server, so the memo of a registration names the account
 * it was posted for: another account switched to through the account picker
 * was judged registered, and its registration was not posted for a day.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RegistrationAccountTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer

    /** The app token each registration was posted with, in order. */
    private val posted = CopyOnWriteArrayList<String>()

    @Before
    fun begin() {
        RegistrationStore(context).clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                posted += request.getHeader("Authorization").orEmpty().removePrefix("Bearer ")
                return MockResponse().setBody("""{"data":{"id":"account"}}""")
            }
        }
        server.start()
    }

    @After
    fun end() {
        server.shutdown()
        RegistrationStore(context).clear()
    }

    /** This phone's FCM registration as [identity] makes it, with that account's token. */
    private fun register(identity: String): FcmRegistrar.Outcome = runBlocking {
        FcmRegistrar.registerWith(
            context,
            OkHttpClient(),
            server.url("/").toString(),
            "installation",
            identity = identity,
            token = { "token-$identity" },
            device = { "device-0001" },
            accepted = { },
            keys = { FcmKeys.Public("auth", "key") },
        )
    }

    @Test
    fun `an account switched to on the same server has its registration posted`() {
        assertEquals(FcmRegistrar.Outcome.REGISTERED, register("A"))
        assertEquals("THE POINT: B's registration is posted", FcmRegistrar.Outcome.REGISTERED, register("B"))
        assertEquals(listOf("token-A", "token-B"), posted.toList())
    }

    @Test
    fun `the same account is not posted again`() {
        assertEquals(FcmRegistrar.Outcome.REGISTERED, register("A"))
        assertEquals("THE POINT: held for a day", FcmRegistrar.Outcome.FRESH, register("A"))
        assertEquals(FcmRegistrar.Outcome.REGISTERED, register("B"))
        assertEquals("and so is the account switched to", FcmRegistrar.Outcome.FRESH, register("B"))
        assertEquals(listOf("token-A", "token-B"), posted.toList())
    }
}
