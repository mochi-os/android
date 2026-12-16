// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.saved

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.ApiClient
import org.mochios.android.auth.SessionManager
import org.mochios.feeds.api.FeedsApi
import org.mochios.feeds.model.SavedKey
import org.mochios.feeds.repository.SavedRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Collections

/**
 * A saved post is the server's row: its feed and its post, which the list
 * names whatever wrote the post's snapshot. Two feeds' posts sharing an id
 * are two saved posts, shown, opened and removed apart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedKeysTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: SavedRepository

    /** The bodies of the removals asked for. */
    private val removals: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/feeds/")) {
                    // Post s of feed fa and post s of feed fb, as the server
                    // lists two saved rows whose posts share an id; each
                    // titled, which the card shows as text.
                    "-/saved/list" -> MockResponse().setBody(
                        """{"data": {"saved": [{"post": {"id": "s", "feedId": "fa", "body": "From A", "data": {"rss": {"title": "From A"}}}, "created": 2}, {"post": {"id": "s", "feedId": "fb", "body": "From B", "data": {"rss": {"title": "From B"}}}, "created": 1}]}}""",
                    )
                    "-/saved/remove" -> {
                        removals.add(request.body.readUtf8())
                        MockResponse().setBody("""{"data": {"saved": false}}""")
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
        val gson = ApiClient.provideGson()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/feeds/"))
            .addConverterFactory(GsonConverterFactory.create(gson))
            .build()
            .create(FeedsApi::class.java)
        repository = SavedRepository(api, gson, session)
        // The watcher's first look at the account, which empties the mirror.
        Thread.sleep(300)
        runBlocking { repository.load() }
    }

    @After
    fun end() {
        server.shutdown()
    }

    @Test
    fun `two feeds' posts sharing an id are saved apart, and removing one names its feed`() {
        assertTrue("CONTROL: the list was read", repository.saved.value.size == 2)
        assertTrue("THE POINT: the post of the first feed is saved", repository.isSaved("fa", "s"))
        assertTrue("THE POINT: and the post of the second", repository.isSaved("fb", "s"))
        assertFalse("a third feed's post of that id is not", repository.isSaved("fc", "s"))
        runBlocking { repository.remove("fa", "s") }
        assertEquals(1, removals.size)
        assertTrue("THE POINT: the removal names its feed", "feed=fa" in removals[0] && "post=s" in removals[0])
        assertFalse(repository.isSaved("fa", "s"))
        assertTrue("THE POINT: the other feed's post stays saved", repository.isSaved("fb", "s"))
        assertEquals(setOf(SavedKey("fb", "s")), repository.savedKeys.value)
    }

    @Test
    fun `two saved posts sharing an id are listed both, and each opens its own feed's post`() {
        var opened: Pair<String, String>? = null
        rule.setContent {
            SavedScreen(
                onNavigateBack = {},
                onOpenPost = { feed, post -> opened = feed to post },
                viewModel = SavedViewModel(repository),
            )
        }
        rule.onNodeWithText("From A").assertExists()
        rule.onNodeWithText("From B").assertExists().performClick()
        rule.runOnIdle { assertEquals("THE POINT: the post of its own feed", "fb" to "s", opened) }
    }
}
