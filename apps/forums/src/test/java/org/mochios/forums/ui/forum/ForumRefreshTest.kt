// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.forum

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.forums.api.ForumsApi
import org.mochios.forums.repository.ForumsRepository
import org.mochios.forums.repository.SavedRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import org.mochios.android.ui.components.LastViewedStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A forum against a server and its websocket: the posts that arrive while the
 * list is on screen are counted on the refresh button, and a refresh that
 * brings them in clears the count.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForumRefreshTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var socket: MochiWebSocket
    private lateinit var model: ForumViewModel

    /** The server's end of the forum's websocket, once the client has connected. */
    @Volatile private var live: WebSocket? = null

    /** How many times the list has been asked for. */
    private val lists = AtomicInteger()

    /** Whether the server answers the list at all. */
    @Volatile private var down = false

    /** Holds the list's answer until released. */
    @Volatile private var hold: CountDownLatch? = null

    /** The sort saved for the forum. */
    @Volatile private var stored = "new"

    /** The account's default sort, behind any forum's own. */
    @Volatile private var standard = ""

    /** The sort each list was asked for in, "" for none. */
    private val sorts = ConcurrentLinkedQueue<String>()

    /** Each request for a post by itself. */
    private val views = ConcurrentLinkedQueue<String>()

    /** How many times the forum's tags have been asked for. */
    private val tags = AtomicInteger()

    private lateinit var api: ForumsApi
    private lateinit var session: SessionManager

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                return when (path) {
                    "/forums/f1/-/posts" -> {
                        sorts.add(request.requestUrl?.queryParameter("sort").orEmpty())
                        // Each answer holds one post more than the last.
                        val posts = (1..lists.incrementAndGet()).joinToString { number -> """{"id": "p$number"}""" }
                        hold?.await(10, TimeUnit.SECONDS)
                        if (down) MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
                        else ok("""{"forum": {"id": "f1", "fingerprint": "fp1", "name": "Forum", "sort": "$stored"}, "posts": [$posts]}""")
                    }
                    "/forums/f1/-/p1" -> {
                        views.add(request.path.orEmpty())
                        ok("""{"post": {"id": "p1", "title": "Changed", "comments": 4}}""")
                    }
                    "/forums/f1/-/p2" -> {
                        views.add(request.path.orEmpty())
                        MockResponse().setResponseCode(404).setBody("""{"error": "Post not found"}""")
                    }
                    "/forums/f1/-/tags" -> {
                        tags.incrementAndGet()
                        ok("""{"tags": []}""")
                    }
                    "/forums/-/information" -> ok("""{"forums": [], "settings": {"sort": "$standard"}}""")
                    "/forums/-/list" -> {
                        sorts.add(request.requestUrl?.queryParameter("sort").orEmpty())
                        lists.incrementAndGet()
                        ok("""{"forums": [], "posts": [{"id": "p1", "forum": "f1"}], "settings": {"sort": "$standard"}}""")
                    }
                    "/_/websocket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            live = webSocket
                        }

                        // Answer the client's close, or the server waits on it.
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        api = Retrofit.Builder()
            .baseUrl(server.url("/forums/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ForumsApi::class.java)
        session = SessionManager(context)
        runBlocking { session.setServerUrl(base) }
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = "token"

            override suspend fun invalidate(app: String) {
            }
        })
        model = build("f1")
        until { live != null }
    }

    /** The screen for [forum], as it opens. */
    private fun build(forum: String) = ForumViewModel(
        SavedStateHandle(mapOf("forumId" to forum)),
        ForumsRepository(api, FileStore(context), context, session),
        SavedRepository(api, Gson(), session),
        socket,
        session,
    )

    /** Opens [forum] afresh and waits for its list, past the first resume. */
    private fun reopen(forum: String) {
        model = build(forum)
        until { model.uiState.value.posts.isNotEmpty() && !model.uiState.value.isLoading }
        model.reloadOnForeground()
    }

    /** The reader leaves the app and comes back, and the list is read again. */
    private fun comeBack() {
        val before = lists.get()
        model.reloadOnForeground()
        until { lists.get() > before && !model.uiState.value.isLoading }
        settle()
    }

    /** Lets everything already under way finish, a debounce included. */
    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    @Test
    fun `the forum reads its posts again when its socket comes back`() {
        until { model.uiState.value.posts.isNotEmpty() && socket.isLive("fp1") }
        settle()
        val before = lists.get()
        socket.background()
        socket.foreground()
        until { lists.get() > before }
    }

    @After
    fun end() {
        socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    /**
     * Runs the main thread until [done], the server answering on its own. Its
     * clock is moved on each turn, or a debounced reload would never come due.
     */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Somebody else posts to the forum. */
    private fun arrive(post: String) {
        val before = model.newPostsCount.value
        live!!.send("""{"type": "post/create", "post": "$post"}""")
        until { model.newPostsCount.value == before + 1 }
    }

    /** Refreshes as the button and the pull do, and waits for the answer. */
    private fun refresh() {
        val before = lists.get()
        model.refresh()
        until { lists.get() > before && !model.uiState.value.isRefreshing }
    }

    @Test
    fun `posts that arrive are counted, and a refresh that brings them in clears the count`() {
        arrive("p2")
        arrive("p3")
        assertEquals(2, model.newPostsCount.value)
        refresh()
        assertEquals(0, model.newPostsCount.value)
    }

    @Test
    fun `a refresh that fails leaves the count, the posts still being unseen`() {
        arrive("p2")
        down = true
        refresh()
        assertEquals(1, model.newPostsCount.value)
    }

    /**
     * Starts a refresh the server sits on, then has somebody edit a post: the
     * reload that follows replaces the refresh under way. Returns with that
     * reload asked for and both still unanswered.
     */
    private fun overtake(): CountDownLatch {
        val held = CountDownLatch(1)
        hold = held
        model.refresh()
        until { lists.get() == 2 }
        assertTrue(model.uiState.value.isRefreshing)
        live!!.send("""{"type": "post/edit", "post": "p1"}""")
        until { lists.get() == 3 }
        return held
    }

    @Test
    fun `a refresh overtaken by a change to the forum ends as that change's reload lands`() {
        val held = overtake()
        held.countDown()
        until { model.uiState.value.posts.size == 3 }
        assertFalse(model.uiState.value.isRefreshing)
    }

    @Test
    fun `a refresh overtaken by a reload that then fails still ends`() {
        val held = overtake()
        down = true
        held.countDown()
        until { !model.uiState.value.isRefreshing }
        assertEquals(1, model.uiState.value.posts.size)
    }

    @Test
    fun `a change to the forum while a post covers it is read once on coming back`() {
        model.reloadOnForeground()
        settle()
        model.pauseLiveRefresh()
        val before = lists.get()
        live!!.send("""{"type": "post/delete", "post": "p1"}""")
        settle()
        assertEquals(before, lists.get())
        comeBack()
        assertEquals(before + 1, lists.get())
    }

    @Test
    fun `a post arriving that the list already holds is neither counted nor read again`() {
        settle()
        val before = lists.get()
        live!!.send("""{"type": "post/create", "post": "p1"}""")
        settle()
        assertEquals(0, model.newPostsCount.value)
        assertEquals(before, lists.get())
        arrive("p9")
        assertEquals(1, model.newPostsCount.value)
    }

    /** The forum tells of a change of [type] to [post]. */
    private fun tell(type: String, post: String) {
        live!!.send("""{"type": "$type", "post": "$post"}""")
    }

    private fun titles() = model.uiState.value.posts.map { post -> post.id to post.title }

    @Test
    fun `a change to a post changes it where it stands, and the posts waiting stay counted`() {
        refresh()
        settle()
        arrive("p9")
        val before = lists.get()
        val asked = tags.get()
        tell("tag/add", "p1")
        tell("tag/add", "p1")
        until { titles() == listOf("p1" to "Changed", "p2" to "") }
        settle()
        assertEquals(4, model.uiState.value.posts.first().comments)
        assertEquals(listOf("/forums/f1/-/p1?listed=true"), views.toList())
        assertEquals(asked + 1, tags.get())
        assertEquals(before, lists.get())
        assertEquals(1, model.newPostsCount.value)
    }

    @Test
    fun `a post deleted, or removed from the reader's sight, leaves the list alone`() {
        refresh()
        settle()
        arrive("p9")
        val before = lists.get()
        tell("post/remove", "p2")
        until { titles() == listOf("p1" to "") }
        tell("post/delete", "p1")
        until { titles().isEmpty() }
        settle()
        assertEquals(before, lists.get())
        assertEquals(1, model.newPostsCount.value)
    }

    @Test
    fun `a post waiting is no longer counted once deleted or removed, and is again when restored`() {
        settle()
        val before = lists.get()
        arrive("p8")
        arrive("p9")
        tell("post/delete", "p8")
        until { model.newPostsCount.value == 1 }
        tell("post/remove", "p9")
        until { model.newPostsCount.value == 0 }
        tell("post/restore", "p9")
        until { model.newPostsCount.value == 1 }
        settle()
        assertEquals(before, lists.get())
        assertTrue(views.isEmpty())
    }

    @Test
    fun `a forum read again from its owner lists the posts waiting and ends the count`() {
        settle()
        arrive("p2")
        live!!.send("""{"type": "forum/resynced", "forum": "f1"}""")
        until { model.uiState.value.posts.size == 2 }
        assertEquals(0, model.newPostsCount.value)
    }

    /** Loads the list as [change] asks, and waits for the answer. */
    private fun load(change: () -> Unit) {
        val before = lists.get()
        change()
        until { lists.get() > before && !model.uiState.value.isLoading }
        settle()
    }

    @Test
    fun `a new sort lists the posts waiting and ends the count, and one that cannot be read leaves it standing`() {
        settle()
        arrive("p8")
        down = true
        load { model.setSort("hot") }
        assertEquals(1, model.newPostsCount.value)
        down = false
        load { model.setSort("top") }
        assertEquals(0, model.newPostsCount.value)
    }

    @Test
    fun `a tag filter leaves the count standing, and lifting it ends the count`() {
        settle()
        arrive("p8")
        load { model.setTagFilter("news") }
        assertEquals("a filtered list may not hold them", 1, model.newPostsCount.value)
        load { model.setTagFilter(null) }
        assertEquals(0, model.newPostsCount.value)
    }

    @Test
    fun `a sort saved for the forum elsewhere lists it in that order on coming back`() {
        model.reloadOnForeground()
        stored = "top"
        comeBack()
        assertEquals("top", model.uiState.value.sort)
        assertEquals("top", sorts.last())
    }

    @Test
    fun `a change to the forum arriving as the reader comes back still lists it in the sort saved elsewhere`() {
        model.reloadOnForeground()
        stored = "top"
        val before = lists.get()
        model.reloadOnForeground()
        // Its reload replaces the one the return asked for.
        live!!.send("""{"type": "post/edit", "post": "p1"}""")
        until { lists.get() > before && model.uiState.value.sort == "top" && !model.uiState.value.isLoading }
        settle()
        assertEquals("top", sorts.last())
    }

    @Test
    fun `a default sort saved elsewhere applies on coming back to a forum with none of its own`() {
        stored = ""
        reopen("f1")
        standard = "top"
        comeBack()
        assertEquals("top", model.uiState.value.sort)
        assertEquals("top", sorts.last())
    }

    @Test
    fun `coming back with the sort as it was refreshes the list in it`() {
        model.reloadOnForeground()
        comeBack()
        assertEquals("new", model.uiState.value.sort)
        assertEquals("new", sorts.last())
    }

    @Test
    fun `every forum at once opens in the default sort saved for it`() {
        standard = "top"
        reopen(LastViewedStore.ALL)
        assertEquals("top", model.uiState.value.sort)
        assertEquals("top", sorts.last())
    }

    @Test
    fun `every forum at once follows a default sort saved elsewhere on coming back`() {
        reopen(LastViewedStore.ALL)
        assertEquals("new", model.uiState.value.sort)
        standard = "top"
        comeBack()
        assertEquals("top", model.uiState.value.sort)
        assertEquals("top", sorts.last())
    }
}
