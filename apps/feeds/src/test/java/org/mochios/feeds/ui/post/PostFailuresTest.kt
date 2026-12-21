// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.feeds.api.FeedsApi
import org.mochios.feeds.api.MenuApi
import org.mochios.feeds.repository.FeedsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The post screen against a stand-in server: a refused reaction is said, not
 * answered by fetching the post again; and a frame about the post, which
 * arrives on the socket's own thread, waits while a tap waits on the server,
 * as a fetch landing first would put the old value back over the tap's guess.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PostFailuresTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var socket: MochiWebSocket
    private lateinit var session: SessionManager
    private lateinit var repository: FeedsRepository

    /** The server's address, as the session holds it. */
    private lateinit var base: String

    /** The post's feed's fingerprint, as the server writes it. */
    @Volatile private var fingerprint = ""

    /** Holds the pin's answer until released. */
    private val gate = CountDownLatch(1)

    /** Whether the reaction is refused. */
    @Volatile private var refuse = false

    /** When the server holds the post pinned; 0 for not. */
    @Volatile private var pinned = 0L

    /** The id of a comment the server shows on the post, if any. */
    @Volatile private var shown: String? = null

    /** Whether the comment shown is the reader's own, kept from a send the owner never answered. */
    @Volatile private var pending = false

    /** Each comment send, whole, in order. */
    private val commentBodies = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** How many comment sends the server fails before taking one. */
    private val commentFailures = AtomicInteger()

    /** How many post sends the server fails before taking one. */
    private val postFailures = AtomicInteger()

    /** The id each post send carried, in order. */
    private val postIds = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** The id each comment send carried, in order. */
    private val commentIds = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** How many times each path was asked for. */
    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    /** The server's end of each open socket, by key. */
    private val live = ConcurrentHashMap<String, WebSocket>()

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                counts.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                return when (path) {
                    "/feeds/f1/-/p1" -> {
                        val comments = shown?.let { """[{"id": "$it", "parent": "c0", "body": "Hello", "pending": $pending}]""" } ?: "[]"
                        ok("""{"posts": [{"id": "p1", "feed": "f1", "feed_fingerprint": "$fingerprint", "pinned": $pinned, "comments": $comments}], "permissions": {}}""")
                    }
                    "/feeds/f1/-/p1/pin" -> {
                        gate.await(5, TimeUnit.SECONDS)
                        pinned = 1_700_000_000L
                        ok("""{"post": "p1", "pinned": $pinned}""")
                    }
                    "/feeds/f1/-/p1/comment/create" -> {
                        val sent = request.body.readUtf8()
                        commentBodies.add(sent)
                        // The id part's own value: the line after its headers.
                        val part = Regex("name=\"id\"[^\\r\\n]*\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([^\\r\\n]*)")
                        commentIds.add(part.find(sent)?.groupValues?.get(1).orEmpty())
                        if (commentFailures.getAndDecrement() > 0) {
                            MockResponse().setResponseCode(502).setBody("""{"error": "Lost"}""")
                        } else {
                            ok("""{"id": "c1", "post": "p1"}""")
                        }
                    }
                    "/feeds/f1/-/post/create" -> {
                        val part = Regex("name=\"id\"[^\\r\\n]*\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([^\\r\\n]*)")
                        postIds.add(part.find(request.body.readUtf8())?.groupValues?.get(1).orEmpty())
                        if (postFailures.getAndDecrement() > 0) {
                            MockResponse().setResponseCode(502).setBody("""{"error": "Lost"}""")
                        } else {
                            ok("""{"id": "p2"}""")
                        }
                    }
                    "/feeds/f1/-/members/search" ->
                        MockResponse().setResponseCode(403).setBody("""{"error": "Not allowed"}""")
                    "/feeds/f1/-/p1/react" -> if (refuse) {
                        MockResponse().setResponseCode(403).setBody("""{"error": "Not allowed"}""")
                    } else {
                        ok("{}")
                    }
                    "/_/websocket" -> {
                        val key = request.requestUrl?.queryParameter("key").orEmpty()
                        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                live[key] = webSocket
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                webSocket.close(code, reason)
                            }
                        })
                    }
                    else -> if (request.method == "POST") ok("{}") else MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        base = server.url("/").toString().trimEnd('/')
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/feeds/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        session = SessionManager(context)
        runBlocking {
            session.setServerUrl(base)
            session.setBoundAccount("a1")
        }
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = "token"

            override suspend fun invalidate(app: String) {
            }
        })
        repository = FeedsRepository(
            retrofit.create(FeedsApi::class.java),
            retrofit.create(MenuApi::class.java),
            FileStore(context),
            context,
            session,
        )
    }

    @After
    fun end() {
        gate.countDown()
        socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun count(path: String): Int = counts[path]?.get() ?: 0

    /** Runs the main thread until [done]; an assertion fails if it never is. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out")
            Thread.sleep(10)
        }
    }

    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    private fun page(): PostDetailViewModel {
        val model = PostDetailViewModel(
            SavedStateHandle(mapOf("feedId" to "f1", "postId" to "p1")),
            repository,
            socket,
            session,
        )
        until { model.post.value != null && live.containsKey("f1") }
        settle()
        return model
    }

    @Test
    fun `a refused reaction is said, and the post is not fetched again`() {
        val model = page()
        val reads = count("/feeds/f1/-/p1")
        refuse = true
        model.reactToPost("like")
        until { model.actionError.value != null }
        settle()
        assertNotNull("THE POINT: the refusal is said", model.actionError.value)
        assertEquals("the post is not fetched again for it", reads, count("/feeds/f1/-/p1"))
        assertEquals("", model.post.value!!.myReaction)
    }

    @Test
    fun `a frame about the post waits while a tap waits, and is fetched once it is answered`() {
        val model = page()
        model.togglePin()
        until { count("/feeds/f1/-/p1/pin") == 1 }
        val reads = count("/feeds/f1/-/p1")
        live.getValue("f1").send("""{"type": "react/post", "feed": "f1", "post": "p1"}""")
        settle()
        assertEquals("THE POINT: no fetch goes out while the pin waits", reads, count("/feeds/f1/-/p1"))

        gate.countDown()
        until { count("/feeds/f1/-/p1") > reads }
        settle()
        assertEquals("the server's pin stands", 1_700_000_000L, model.post.value!!.pinned)
    }

    // A comment whose answer was lost was most likely made: sent again, it
    // goes under the same id, so the server answers with it, not a second.
    @Test
    fun `a comment sent again after a failed send goes under the same id`() {
        val model = page()
        commentFailures.set(1)
        model.setCommentText("Hello")
        model.sendComment()
        until { model.actionError.value != null }
        settle()
        model.sendComment()
        until { commentIds.size == 2 }
        settle()
        val (first, second) = commentIds.toList()
        assertTrue("an id went with the comment", first.matches(Regex("^[0-9a-f]{32}$")))
        assertEquals("THE POINT: the resend carries the first send's id", first, second)
    }

    // Taken, the comment is done with: the same words sent again are a new
    // comment, meant.
    @Test
    fun `a comment sent again once the first is taken goes under a new id`() {
        val model = page()
        model.setCommentText("Hello")
        model.sendComment()
        until { commentIds.size == 1 && !model.isSendingComment.value }
        settle()
        model.setCommentText("Hello")
        model.sendComment()
        until { commentIds.size == 2 }
        settle()
        val (first, second) = commentIds.toList()
        assertTrue("an id went with the comment", first.matches(Regex("^[0-9a-f]{32}$")))
        assertTrue("THE POINT: the second is a comment of its own", first != second)
    }

    // Shown on the post, the first was made though its answer was lost: the
    // send is settled as made, its draft cleared, and nothing is sent again.
    @Test
    fun `a failed send the post comes to show is settled as made, not sent again`() {
        val model = page()
        commentFailures.set(1)
        model.setCommentText("Hello")
        model.sendComment()
        until { model.actionError.value != null }
        settle()
        val first = commentIds.single()
        shown = first
        live.getValue("f1").send("""{"type": "comment/create", "feed": "f1", "post": "p1"}""")
        until { model.post.value?.comments.orEmpty().any { it.id == first } }
        settle()
        assertEquals("THE POINT: the draft the made comment was sent from is cleared", "", model.commentText.value)
        assertNull("and the failure no longer stands", model.actionError.value)
        model.sendComment()
        settle()
        assertEquals("THE POINT: nothing is sent a second time", 1, commentIds.size)

        // The same words written afresh are a comment of their own.
        model.setCommentText("Hello")
        model.sendComment()
        until { commentIds.size == 2 }
        assertTrue("a new comment goes under a new id", commentIds.last() != first)
    }

    // The post re-read before the retry no longer gives the retry a new id:
    // the same draft sent again is answered by the first, never made twice.
    @Test
    fun `a failed send re-sent after the post is read again keeps its id`() {
        val model = page()
        commentFailures.set(1)
        model.setCommentText("Hello")
        model.sendComment()
        until { model.actionError.value != null }
        settle()
        val first = commentIds.single()
        live.getValue("f1").send("""{"type": "react/post", "feed": "f1", "post": "p1"}""")
        until { count("/feeds/f1/-/p1") >= 2 }
        settle()
        model.sendComment()
        until { commentIds.size == 2 }
        settle()
        assertEquals("THE POINT: the resend carries the first send's id", first, commentIds.last())
    }

    // A send the owner never answered is kept on the reader's server and
    // listed pending: it is not made, so the draft and its id stay, and the
    // draft sent again goes under the same id for the owner to settle.
    @Test
    fun `a failed send the post lists as pending keeps its draft and its id`() {
        val model = page()
        commentFailures.set(1)
        model.setCommentText("Hello")
        model.sendComment()
        until { model.actionError.value != null }
        settle()
        val first = commentIds.single()
        shown = first
        pending = true
        live.getValue("f1").send("""{"type": "comment/create", "feed": "f1", "post": "p1"}""")
        until { model.post.value?.comments.orEmpty().any { it.id == first } }
        settle()
        assertTrue("the comment is listed as unsent", model.post.value!!.comments.single().pending)
        assertEquals("THE POINT: the draft of a send not made stays", "Hello", model.commentText.value)
        model.sendComment()
        until { commentIds.size == 2 }
        settle()
        assertEquals("THE POINT: and goes again under its id", first, commentIds.last())
    }

    // Retry on a listed unsent comment sends it again under its own id, with
    // its words and the comment it answers; the owner makes it, and the read
    // that follows lists it made and settles the draft it came from.
    @Test
    fun `Retry sends an unsent comment again under its id, and the read after settles it`() {
        val model = page()
        commentFailures.set(1)
        model.setCommentText("Hello")
        model.sendComment()
        until { model.actionError.value != null }
        settle()
        val first = commentIds.single()
        shown = first
        pending = true
        live.getValue("f1").send("""{"type": "comment/create", "feed": "f1", "post": "p1"}""")
        until { model.post.value?.comments.orEmpty().any { it.id == first } }
        settle()
        pending = false
        model.retryComment(model.post.value!!.comments.single())
        until { commentIds.size == 2 }
        assertEquals("THE POINT: the retry goes under the comment's own id", first, commentIds.last())
        val sent = commentBodies.last()
        assertTrue("with its words", Regex("name=\"body\"[^\\r\\n]*\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\nHello\\r\\n").containsMatchIn(sent))
        assertTrue("and the comment it answers", Regex("name=\"parent\"[^\\r\\n]*\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\nc0\\r\\n").containsMatchIn(sent))
        until { model.post.value?.comments.orEmpty().singleOrNull()?.pending == false }
        settle()
        assertEquals("THE POINT: the draft it came from is settled", "", model.commentText.value)
        assertTrue("and nothing is left sending", model.retrying.value.isEmpty())
    }

    // A draft cleared after a failed send lets that send go: the same words
    // written later are a comment of their own.
    @Test
    fun `a draft cleared after a failed send forgets its id`() {
        val model = page()
        commentFailures.set(1)
        model.setCommentText("Hello")
        model.sendComment()
        until { model.actionError.value != null }
        settle()
        val first = commentIds.single()
        model.setCommentText("")
        model.setCommentText("Hello")
        model.sendComment()
        until { commentIds.size == 2 }
        settle()
        assertTrue("THE POINT: a new id", commentIds.last() != first)
    }

    @Test
    fun `a refused mention search reaches the field instead of reading as no one found`() {
        val model = page()
        val failure = runCatching { runBlocking { model.searchMembers("al") } }.exceptionOrNull()
        assertNotNull("THE POINT: the comment field's search refusal is thrown", failure)
    }

    @Test
    fun `the post's address names its feed by fingerprint`() {
        fingerprint = "fp1"
        assertEquals("THE POINT: the feed's fingerprint, not the route's id", "$base/feeds/fp1/p1", page().postLink())
    }

    /** Sends "Hello" from [composer] and waits until it is answered. */
    private fun post(composer: CreatePostViewModel) {
        val before = postIds.size
        composer.setBody("Hello")
        composer.createPost()
        until { postIds.size == before + 1 && !composer.isPosting.value }
        settle()
    }

    /** The composer for f1, done with what it reads as it opens. */
    private fun composer(): CreatePostViewModel {
        val composer = CreatePostViewModel(SavedStateHandle(mapOf("feedId" to "f1")), repository, context)
        settle()
        return composer
    }

    /** Whether the composer's last send was taken, as the server answered it. */
    private fun taken(composer: CreatePostViewModel) = composer.postSuccess.value && composer.error.value == null

    // A post whose answer was lost was most likely made: sent again, it goes
    // under the same id, so the server answers with it, not a second.
    @Test
    fun `a post sent again after a failed send goes under the same id`() {
        val composer = composer()
        postFailures.set(1)
        post(composer)
        post(composer)
        // CONTROL: the resend was taken.
        assertTrue(taken(composer))
        val (first, second) = postIds.toList()
        assertTrue("an id went with the post", first.matches(Regex("^[0-9a-f]{32}$")))
        assertEquals("THE POINT: the resend carries the first send's id", first, second)
    }

    @Test
    fun `a post sent again once the first is taken goes under a new id`() {
        val composer = composer()
        post(composer)
        // CONTROL: the first was taken.
        assertTrue(taken(composer))
        post(composer)
        val (first, second) = postIds.toList()
        assertTrue("THE POINT: the second is a post of its own", first != second)
    }

    @Test
    fun `a refused mention search in the composer reaches the field instead of reading as no one found`() {
        val composer = CreatePostViewModel(SavedStateHandle(mapOf("feedId" to "f1")), repository, context)
        val failure = runCatching { runBlocking { composer.searchMembers("al") } }.exceptionOrNull()
        assertNotNull("THE POINT: the composer's search refusal is thrown", failure)
    }
}
