// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.post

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
import org.junit.Assert.assertNotEquals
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A comment whose answer was lost was most likely made: sent again, it goes
 * under the same id, so the server answers with it rather than making a
 * second. Once taken, or once the post shows it, the same words sent again
 * are a new comment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommentResendTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var socket: MochiWebSocket
    private lateinit var repository: ForumsRepository

    /** How many comment sends the server fails before taking one. */
    private val failures = AtomicInteger()

    /** The id each comment send carried, in order. */
    private val ids = ConcurrentLinkedQueue<String>()

    /** The id of a comment the server shows on the post, if any. */
    @Volatile private var shown: String? = null

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty().substringBefore("?")) {
                    "/forums/f1/-/p1" -> {
                        val comments = shown?.let { """[{"id": "$it", "post": "p1", "body": "Hello"}]""" } ?: "[]"
                        ok("""{"forum": {"id": "f1", "fingerprint": "fp1", "name": "Forum"}, "post": {"id": "p1", "forum": "f1"}, "comments": $comments}""")
                    }
                    "/forums/f1/-/p1/create" -> {
                        // The id part's own value: the line after its headers.
                        val part = Regex("name=\"id\"[^\\r\\n]*\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([^\\r\\n]*)")
                        ids.add(part.find(request.body.readUtf8())?.groupValues?.get(1).orEmpty())
                        if (failures.getAndDecrement() > 0) {
                            MockResponse().setResponseCode(502).setBody("""{"error": "Lost"}""")
                        } else {
                            ok("""{"id": "c1"}""")
                        }
                    }
                    "/_/websocket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        // Answer the client's close, or the server waits on it.
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onOpen(webSocket: WebSocket, response: Response) {
                        }
                    })
                    else -> if (request.method == "POST") ok("{}") else MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val api = Retrofit.Builder()
            .baseUrl(server.url("/forums/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ForumsApi::class.java)
        val session = SessionManager(context)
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
        repository = ForumsRepository(api, FileStore(context), context, session)
        page = { PostViewModel(SavedStateHandle(mapOf("forumId" to "f1", "postId" to "p1")), repository, session, socket) }
    }

    private lateinit var page: () -> PostViewModel

    @After
    fun end() {
        socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    /** Runs the main thread until [done]; an assertion fails if it never is. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Lets everything already under way finish. */
    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    /** The post's screen, its post read. */
    private fun opened(): PostViewModel {
        val model = page()
        until { model.uiState.value.post.id == "p1" }
        settle()
        return model
    }

    /** Sends "Hello" and waits until its send has been answered. */
    private fun send(model: PostViewModel) {
        val before = ids.size
        model.submitComment("Hello")
        until { ids.size == before + 1 && !model.uiState.value.isSending }
        settle()
    }

    @Test
    fun `a comment sent again after a failed send goes under the same id`() {
        val model = opened()
        failures.set(1)
        send(model)
        send(model)
        val (first, second) = ids.toList()
        assertTrue("an id went with the comment", first.matches(Regex("^[0-9a-f]{32}$")))
        assertEquals("THE POINT: the resend carries the first send's id", first, second)
    }

    @Test
    fun `a comment sent again once the first is taken goes under a new id`() {
        val model = opened()
        send(model)
        send(model)
        val (first, second) = ids.toList()
        assertNotEquals("THE POINT: the second is a comment of its own", first, second)
    }

    // Listed in the thread, the first was made though its answer was lost: the
    // send is settled as made, the composer told it was sent, and nothing goes again.
    @Test
    fun `a failed send the thread comes to list is settled as made, not sent again`() {
        val model = opened()
        failures.set(1)
        var cleared = 0
        model.submitComment("Hello") { cleared += 1 }
        until { ids.size == 1 && !model.uiState.value.isSending }
        settle()
        assertEquals("the failed send keeps its draft", 0, cleared)
        val first = ids.single()
        shown = first
        model.refresh()
        until { model.uiState.value.comments.any { it.id == first } }
        settle()
        assertEquals("THE POINT: the composer is told the comment was sent", 1, cleared)

        // The same words written afresh are a comment of their own.
        send(model)
        assertNotEquals("a new comment goes under a new id", first, ids.last())
    }

    // A thread read again before the retry no longer gives the retry a new id.
    @Test
    fun `a failed send re-sent after the thread is read again keeps its id`() {
        val model = opened()
        failures.set(1)
        send(model)
        val first = ids.single()
        model.refresh()
        settle()
        send(model)
        assertEquals("THE POINT: the resend carries the first send's id", first, ids.last())
    }

    @Test
    fun `a draft cleared after a failed send forgets its id`() {
        val model = opened()
        failures.set(1)
        send(model)
        val first = ids.single()
        model.draftCleared()
        send(model)
        assertNotEquals("THE POINT: a new id", first, ids.last())
    }
}
