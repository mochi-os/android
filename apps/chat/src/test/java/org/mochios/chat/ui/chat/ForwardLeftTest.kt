// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chat.ui.chat

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.chat.api.ChatApi
import org.mochios.chat.data.PinnedChatsStore
import org.mochios.chat.data.UnreadChatsStore
import org.mochios.chat.repository.ChatRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The forward sheet's friends, read as the chat is left: the read's
 * cancellation, taken for a failed read, showed the sheet loaded, and in the
 * catch around it, an error.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForwardLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var socket: MochiWebSocket
    private lateinit var session: SessionManager
    private lateinit var api: ChatApi

    /** Counted down as the friends are asked for. */
    private val reached = CountDownLatch(1)

    /** Holds the friends' answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty().substringBefore("?")) {
                    "/chat/c1/-/view" -> ok("""{"chat": {"id": "c1", "key": "k1", "name": "Chat"}, "identity": "a1"}""")
                    "/chat/c1/-/messages" -> ok("""{"messages": [{"id": "m1", "chat": "c1", "body": "Hello"}], "more": false}""")
                    "/chat/-/list" -> ok("""[{"id": "c2", "key": "k2", "name": "Other", "status": "active"}]""")
                    "/chat/-/new" -> {
                        reached.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        ok("""{"friends": []}""")
                    }
                    "/_/websocket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) = Unit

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
            .baseUrl(server.url("/chat/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ChatApi::class.java)
        session = SessionManager(context)
        runBlocking { session.setServerUrl(base) }
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = "token"

            override suspend fun invalidate(app: String) {
            }
        })
    }

    @After
    fun end() {
        gate.countDown()
        socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun open() = ChatViewModel(
        SavedStateHandle(mapOf("chatId" to "c1")),
        ChatRepository(api, FileStore(context), context),
        socket,
        session,
        PinnedChatsStore(context, session),
        context,
        UnreadChatsStore(context, session),
    )

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Clears [model], as leaving its screen does: its scope is cancelled, with whatever it waits on. */
    private fun clear(model: ViewModel) {
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
    }

    @Test
    fun `the forward sheet left while its friends are read shows nothing of them`() {
        val model = open()
        until { !model.uiState.value.isLoading && model.uiState.value.messages.isNotEmpty() }
        model.openForward("m1")
        until { reached.count == 0L }
        clear(model)
        gate.countDown()
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        val state = model.uiState.value
        assertTrue("THE POINT: the sheet is not shown loaded once left", state.forwardLoading)
        assertTrue(state.forwardChats.isEmpty())
        assertNull("nor an error over it", state.error)
    }
}
