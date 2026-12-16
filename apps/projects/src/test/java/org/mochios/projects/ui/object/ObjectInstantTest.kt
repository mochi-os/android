// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import android.os.Looper
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
import org.mochios.android.api.MochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.model.ProjectObject
import org.mochios.projects.repository.ProjectsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An object's sheet, as the web panel has it: a picked value, a new parent and
 * watching show on the tap, and go back with the error if the server refuses.
 * Typed text stays as typed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ObjectInstantTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var socket: MochiWebSocket
    private lateinit var model: ObjectDetailViewModel

    /** Holds every write until released, so a test sees the sheet before the answer. */
    private val gate = CountDownLatch(1)

    /** Holds a repository merge until released, so a test can close the sheet while it runs. */
    private val merging = CountDownLatch(1)

    /** Whether the server refuses the writes it is sent. */
    @Volatile private var refuse = false

    /** Each write the server has been sent: its path and body. */
    private val writes = ConcurrentLinkedQueue<Pair<String, String>>()

    private val failures = mutableListOf<MochiError>()
    private val jobs = mutableListOf<Job>()

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                return when {
                    path == "/projects/p1/-/objects/o1" -> ok("""{"object": {"id": "o1", "project": "p1", "parent": "x1"},
                        "values": {"status": "open", "title": "Old"}}""")
                    path == "/projects/p1/-/objects/o1/watchers" -> ok("""{"watchers": [], "watching": false}""")
                    path.startsWith("/projects/p1/-/objects/o1/values/") ||
                        path == "/projects/p1/-/objects/o1/update" ||
                        path.startsWith("/projects/p1/-/objects/o1/watchers/") -> {
                        writes.add(path to request.body.readUtf8())
                        gate.await(5, TimeUnit.SECONDS)
                        if (refuse) MockResponse().setResponseCode(500).setBody("""{"error": "Refused"}""") else ok("{}")
                    }
                    path.endsWith("/merge") -> {
                        writes.add(path to request.body.readUtf8())
                        merging.await(5, TimeUnit.SECONDS)
                        ok("""{"success": true, "recorded": true}""")
                    }
                    path.contains("/requests/") && path.endsWith("/update") -> {
                        writes.add(path to request.body.readUtf8())
                        ok("{}")
                    }
                    path == "/projects/-/users/search" ->
                        MockResponse().setResponseCode(403).setBody("""{"error": "Not allowed"}""")
                    path == "/_/websocket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                    else -> ok("{}")
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val api = Retrofit.Builder()
            .baseUrl(server.url("/projects/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProjectsApi::class.java)
        val session = SessionManager(context)
        runBlocking { session.setServerUrl(base) }
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = "token"

            override suspend fun invalidate(app: String) {
            }
        })
        model = ObjectDetailViewModel(ProjectsRepository(api, FileStore(context), context, session), session, socket)
        jobs += CoroutineScope(Dispatchers.Main).launch { model.saveFailed.collect { failures += it } }
        jobs += CoroutineScope(Dispatchers.Main).launch { model.actionFailed.collect { failures += it } }
        val start = ProjectObject(id = "o1", project = "p1", parent = "x1", values = mapOf("status" to "open", "title" to "Old"))
        model.loadWithInitialObject("p1", "o1", start)
        settle()
    }

    @After
    fun end() {
        gate.countDown()
        merging.countDown()
        jobs.forEach { it.cancel() }
        socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    private fun value(field: String) = model.uiState.value.obj?.values?.get(field)

    private fun refused() {
        refuse = true
        gate.countDown()
        until { failures.isNotEmpty() }
    }

    @Test
    fun `a picked value shows on the tap, and the server's goes back when refused`() {
        model.setValue("status", "done", "enumerated")
        assertEquals("done", value("status"))
        until { writes.any { it.first.endsWith("/values/status") } }
        refused()
        assertEquals("open", value("status"))
        assertEquals("Old", value("title"))
    }

    @Test
    fun `quick picks of one field save once, and a refusal puts back what the server had`() {
        model.setValue("status", "doing", "enumerated")
        model.setValue("status", "done", "enumerated")
        until { writes.any { it.first.endsWith("/values/status") } }
        settle()
        assertEquals(1, writes.count { it.first.endsWith("/values/status") })
        refused()
        assertEquals("open", value("status"))
    }

    @Test
    fun `an accepted pick stays`() {
        model.setValue("status", "done", "enumerated")
        gate.countDown()
        until { writes.any { it.first.endsWith("/values/status") } }
        settle()
        assertEquals("done", value("status"))
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `typed text stays as typed when refused`() {
        model.setValue("title", "New")
        until { writes.any { it.first.endsWith("/values/title") } }
        refused()
        assertEquals("New", value("title"))
    }

    @Test
    fun `a new parent shows on the tap, and the old one comes back when refused`() {
        model.updateParent("x2")
        assertEquals("x2", model.uiState.value.obj?.parent)
        until { writes.any { it.first.endsWith("/update") } }
        refused()
        assertEquals("x1", model.uiState.value.obj?.parent)
    }

    @Test
    fun `watching flips on the tap, and back with the error when refused`() {
        until { writes.isEmpty() && !model.uiState.value.isWatching }
        model.toggleWatch()
        assertTrue(model.uiState.value.isWatching)
        until { writes.any { it.first.endsWith("/watchers/add") } }
        refused()
        assertEquals(false, model.uiState.value.isWatching)
    }

    // The merge names its request, and the server records it merged in the
    // same call: a sheet closed while the merge runs leaves nothing for the
    // client to send after it, and the merge is still reported done.
    @Test
    fun `a merge closed while it runs names the request of the object it began on`() {
        model.performMerge("r1", "feature", "main", "Merge", "merge", "q1")
        until { writes.any { it.first.endsWith("/merge") } }
        model.close()
        merging.countDown()
        until { model.mergeSuccess.value || failures.isNotEmpty() }
        val sent = writes.first { it.first.endsWith("/merge") }.second
        assertTrue("THE POINT: the merge names the request, which the server records", sent.contains("request=q1"))
        assertTrue("and the project the merge began on", sent.contains("project=p1"))
        assertEquals("no status update follows: the server alone sets a request merged", null,
            writes.firstOrNull { it.first.endsWith("/requests/q1/update") })
        assertTrue("and the merge is reported done", model.mergeSuccess.value && failures.isEmpty())
    }

    @Test
    fun `a refused mention search reaches the field instead of reading as no one found`() {
        val failure = runCatching { runBlocking { model.searchUsers("al") } }.exceptionOrNull()
        assertTrue("THE POINT: the search's refusal is thrown, got $failure", failure != null)
    }
}
