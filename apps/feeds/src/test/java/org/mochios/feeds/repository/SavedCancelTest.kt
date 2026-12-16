// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.repository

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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.ApiClient
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.catching
import org.mochios.feeds.api.FeedsApi
import org.mochios.feeds.model.Post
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
 * server may have kept the post.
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
                when (request.path.orEmpty().substringBefore("?").removePrefix("/feeds/")) {
                    // Post p1's save is held and answered as [refusing] says;
                    // any other is taken at once.
                    "-/saved/add" -> if ("post=p1" in request.body.readUtf8()) {
                        reached.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        if (refusing) {
                            MockResponse().setResponseCode(500).setBody("""{"error": "Not saved"}""")
                        } else {
                            MockResponse().setBody("""{"data": {}}""")
                        }
                    } else {
                        MockResponse().setBody("""{"data": {}}""")
                    }
                    // Post x timed by a server clock well ahead of the phone's.
                    "-/saved/list" -> MockResponse().setBody(
                        """{"data": {"saved": [{"post": {"id": "x", "feedId": "f1"}, "created": 4102444800}, {"post": {"id": "y", "feedId": "f1"}, "created": 1}]}}""",
                    )
                    "-/saved/remove" -> MockResponse().setResponseCode(500).setBody("""{"error": "Not removed"}""")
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
        val gson = ApiClient.provideGson()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/feeds/"))
            .addConverterFactory(GsonConverterFactory.create(gson))
            .build()
            .create(FeedsApi::class.java)
        repository = SavedRepository(api, gson, session)
        // The watcher's first look at the account, which empties the mirror.
        Thread.sleep(300)
    }

    @After
    fun end() {
        gate.countDown()
        server.shutdown()
    }

    /** Saves a post, and cancels the save once it has reached the server, then lets the server answer. */
    private fun saveAndLeave() {
        val saving = CoroutineScope(Dispatchers.Default).launch { repository.add(Post(id = "p1", feed = "f1")) }
        assertTrue("the save reached the server", reached.await(5, TimeUnit.SECONDS))
        saving.cancel()
        gate.countDown()
        runBlocking { withTimeout(5_000) { saving.join() } }
    }

    @Test
    fun `a save left while the server is asked stays saved once the server takes it`() {
        saveAndLeave()
        assertTrue("THE POINT: the save the server took is kept", repository.isSaved("f1", "p1"))
    }

    @Test
    fun `a save left while the server is asked is taken back once the server refuses it`() {
        refusing = true
        saveAndLeave()
        assertFalse("THE POINT: the server's answer is awaited, and the refused save taken back", repository.isSaved("f1", "p1"))
    }

    // A slow save, refused, put the whole list back as it was before it,
    // dropping a post another screen saved while it waited.
    @Test
    fun `a refused save takes back its own post alone, not one saved meanwhile`() {
        refusing = true
        val saving = CoroutineScope(Dispatchers.Default).launch { catching { repository.add(Post(id = "p1", feed = "f1")) } }
        assertTrue("the save reached the server", reached.await(5, TimeUnit.SECONDS))
        runBlocking { repository.add(Post(id = "p2", feed = "f1")) }
        gate.countDown()
        runBlocking { withTimeout(5_000) { saving.join() } }
        assertFalse("the refused post is taken back", repository.isSaved("f1", "p1"))
        assertTrue("THE POINT: the post saved meanwhile stays", repository.isSaved("f1", "p2"))
    }

    // A refused removal put its post back and sorted the whole list again by
    // the times saved: a post saved here, timed by the phone's clock, moved
    // among those the server timed.
    @Test
    fun `a refused removal puts its post back without moving the others`() {
        runBlocking { repository.load() }
        runBlocking { repository.add(Post(id = "z", feed = "f1")) }
        runBlocking { catching { repository.remove("f1", "y") } }
        assertEquals(
            "THE POINT: the post comes back, the others where they were",
            listOf("z", "x", "y"),
            repository.saved.value.map { item -> item.post.id },
        )
    }
}
