// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.market.api.MarketApi
import org.mochios.market.model.Listing
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A save whose screen is left while the server is asked: its cancellation
 * was taken for the save failing, so the bookmark was taken back though the
 * server may have kept the listing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedCancelTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: SavedRepository

    /** Counted down as the save reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the save's answer until the test lets it go. */
    private val gate = CountDownLatch(1)

    /** Whether the server refuses the save. */
    @Volatile private var refusing = false

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/market/")) {
                    "-/saved/add" -> {
                        reached.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        if (refusing) {
                            MockResponse().setResponseCode(500).setBody("""{"error": "Not saved"}""")
                        } else {
                            MockResponse().setBody("""{"data": {"saved": true}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        val session = SessionManager(context)
        runBlocking {
            session.signOut(session.occupant().session)
            session.setServerUrl(server.url("/").toString().trimEnd('/'))
            session.setBoundAccount("first")
        }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/market/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(MarketApi::class.java)
        repository = SavedRepository(api, session)
        // The watcher's first look at the account.
        Thread.sleep(300)
    }

    @After
    fun end() {
        gate.countDown()
        server.shutdown()
    }

    /** Saves a listing, and cancels the save once it has reached the server, then lets the server answer. */
    private fun saveAndLeave() {
        val saving = CoroutineScope(Dispatchers.Default).launch { repository.toggle(Listing(id = "l2", title = "Kettle")) }
        assertTrue("the save reached the server", reached.await(5, TimeUnit.SECONDS))
        saving.cancel()
        gate.countDown()
        runBlocking { withTimeout(5_000) { saving.join() } }
    }

    @Test
    fun `a save left while the server is asked stays saved once the server takes it`() {
        saveAndLeave()
        assertEquals("THE POINT: the save the server took is kept", listOf("l2"), repository.saved.value.map { listing -> listing.id })
    }

    @Test
    fun `a save left while the server is asked is taken back once the server refuses it`() {
        refusing = true
        saveAndLeave()
        assertEquals(
            "THE POINT: the server's answer is awaited, and the refused save taken back",
            emptyList<String>(),
            repository.saved.value.map { listing -> listing.id },
        )
    }
}
