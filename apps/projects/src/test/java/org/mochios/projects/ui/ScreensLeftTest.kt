// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui

import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.lib.ActiveViewStore
import org.mochios.projects.lib.RememberedValuesStore
import org.mochios.projects.model.ProjectObject
import org.mochios.projects.repository.ProjectsRepository
import org.mochios.projects.ui.`object`.CommentEdit
import org.mochios.projects.ui.`object`.ObjectDetailViewModel
import org.mochios.projects.ui.project.CreateObjectViewModel
import org.mochios.projects.ui.projectlist.CreateProjectViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A screen left while a request waits on the server: the request's
 * cancellation was taken for a failure, so the screen went on to its next
 * request, showed itself loaded, or said an error, once gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreensLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private lateinit var session: SessionManager
    private var socket: MochiWebSocket? = null
    private val jobs = mutableListOf<Job>()

    /** Answers by path under `/projects/`; `{"data": {}}` otherwise. */
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()

    /** Counted down as the held request reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the held request's answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        AppContext.set(context)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val full = request.path.orEmpty().substringBefore("?")
                if (full == "/_/websocket") {
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) = Unit

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                }
                return routes[full.substringAfter("/projects/")]?.invoke(request) ?: ok("{}")
            }
        }
        server.start()
        session = SessionManager(context)
        runBlocking { session.setServerUrl(server.url("/").toString().trimEnd('/')) }
    }

    @After
    fun end() {
        gate.countDown()
        jobs.forEach { job -> job.cancel() }
        socket?.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun data(path: String, json: String) {
        routes[path] = { ok(json) }
    }

    /** An answer of [json] to the first request it is given while [holding] says so, held until the test lets it go. */
    private fun held(json: String, holding: () -> Boolean = { true }): (RecordedRequest) -> MockResponse = {
        if (holding() && reached.count > 0) {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
        }
        ok(json)
    }

    private fun repository(): ProjectsRepository {
        val api = Retrofit.Builder()
            .baseUrl(server.url("/projects/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProjectsApi::class.java)
        return ProjectsRepository(api, FileStore(context), context, session)
    }

    private fun idle(millis: Long) {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    /** Clears [model], as leaving its screen does, once the held request has reached the server. */
    private fun leave(model: ViewModel) {
        val deadline = System.currentTimeMillis() + 5_000
        while (reached.count > 0) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out waiting for the held request" }
            Thread.sleep(10)
        }
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
        gate.countDown()
        idle(600)
    }

    @Test
    fun `a project whose backup failed, left while it is taken back, shows no error`() {
        data("-/create", """{"id": "p1", "fingerprint": "f1"}""")
        routes["f1/-/design/import"] = { MockResponse().setResponseCode(500).setBody("""{"error": "The design is not valid"}""") }
        routes["p1/-/delete"] = held("""{"success": true}""")
        val model = CreateProjectViewModel(repository())
        model.createProject("Launch", "", "private", false, null, """{"design": {}}""")
        leave(model)
        assertNull("THE POINT: no error once left", model.uiState.value.error)
        assertTrue("nothing written over the create in flight", model.uiState.value.isCreating)
    }

    /** Runs the main looper until [done], failing with [what] after five seconds. */
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { what }
            Thread.sleep(10)
        }
    }

    // The restore's failure reached its rollback, whose delete the cancelled
    // coroutine refused at once: the project stayed, half restored.
    @Test
    fun `a project left while its backup is restored, which then fails, is taken back`() {
        val deleted = AtomicBoolean()
        data("-/create", """{"id": "p1", "fingerprint": "f1"}""")
        routes["f1/-/design/import"] = {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
            MockResponse().setResponseCode(500).setBody("""{"error": "The design is not valid"}""")
        }
        routes["p1/-/delete"] = {
            deleted.set(true)
            ok("""{"success": true}""")
        }
        val model = CreateProjectViewModel(repository())
        model.createProject("Launch", "", "private", false, null, """{"design": {}}""")
        leave(model)
        until("THE POINT: the project is taken back once left") { deleted.get() }
    }

    // The create's cancellation ended the import before its restore began:
    // the server made the project, and it stayed, empty.
    @Test
    fun `a project left while it is created is restored to its end`() {
        val imported = AtomicBoolean()
        routes["-/create"] = held("""{"id": "p1", "fingerprint": "f1"}""")
        routes["f1/-/design/import"] = {
            imported.set(true)
            ok("{}")
        }
        val model = CreateProjectViewModel(repository())
        model.createProject("Launch", "", "private", false, null, """{"design": {}}""")
        leave(model)
        until("THE POINT: the backup restored once left") { imported.get() }
    }

    @Test
    fun `a new object's form left while the people are read shows nothing`() {
        data(
            "p1/-/information",
            """{"project": {"id": "p1", "prefix": "P"}, "classes": [{"id": "card", "name": "Card", "title": "title"}],
                "fields": {"card": []}, "options": {}, "views": [], "hierarchy": {"card": [""]}}""",
        )
        data("p1/-/objects", """{"objects": []}""")
        routes["p1/-/people"] = held("""{"people": []}""")
        val model = CreateObjectViewModel(
            SavedStateHandle(mapOf("projectId" to "p1")),
            repository(),
            ActiveViewStore(context),
            RememberedValuesStore(context),
        )
        leave(model)
        assertTrue("THE POINT: nothing shown loaded once left", model.uiState.value.isLoading)
        assertNull("nor an error", model.uiState.value.loadError)
    }

    /** An object open on o1, its failures gathered into [failures], its comments and attachments held once [holding] is set. */
    private fun opened(failures: MutableList<MochiError>, holding: () -> Boolean): ObjectDetailViewModel {
        data("p1/-/objects/o1", """{"object": {"id": "o1", "project": "p1", "class": "task"}, "values": {"title": "Old"}}""")
        routes["p1/-/objects/o1/comments"] = held("""{"comments": []}""", holding)
        routes["p1/-/objects/o1/attachments"] = held("""{"attachments": []}""", holding)
        data("p1/-/objects/o1/comments/create", """{"id": "m1"}""")
        data("p1/-/objects/o1/attachments/create", """{"attachments": []}""")
        val base = server.url("/").toString().trimEnd('/')
        val live = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = "token"

            override suspend fun invalidate(app: String) {
            }
        }).also { socket = it }
        val model = ObjectDetailViewModel(repository(), session, live)
        jobs += CoroutineScope(Dispatchers.Main).launch { model.actionFailed.collect { failures += it } }
        model.loadWithInitialObject("p1", "o1", ProjectObject(id = "o1", project = "p1", values = mapOf("title" to "Old")))
        idle(300)
        return model
    }

    @Test
    fun `a comment posted as the object is left says no failure`() {
        val failures = mutableListOf<MochiError>()
        val holding = AtomicBoolean()
        val model = opened(failures) { holding.get() }
        holding.set(true)
        model.createComment("Hello")
        leave(model)
        assertEquals("THE POINT: no failure said once left", emptyList<MochiError>(), failures)
    }

    @Test
    fun `an attachment added as the object is left says no failure`() {
        val failures = mutableListOf<MochiError>()
        val holding = AtomicBoolean()
        val model = opened(failures) { holding.get() }
        holding.set(true)
        val folder = File(context.filesDir, "picked").apply { mkdirs() }
        val picked = File(folder, "notes.txt").apply { writeText("notes") }
        model.createAttachments(listOf(Uri.fromFile(picked)))
        leave(model)
        assertEquals("THE POINT: no failure said once left", emptyList<MochiError>(), failures)
    }

    /** A picked file, as the document picker hands one over. */
    private fun picked(): Uri {
        val folder = File(context.filesDir, "picked").apply { mkdirs() }
        return Uri.fromFile(File(folder, "notes.txt").apply { writeText("notes") })
    }

    // Every file under the cache: a picked file is staged in a directory of its own.
    private fun cached(): Set<String> =
        context.cacheDir.walk().filter { file -> file.isFile }.map { file -> file.relativeTo(context.cacheDir).path }.toSet()

    // The upload's finally deleted its staged copies through the IO
    // dispatcher, which a cancelled coroutine refuses at once: the copies
    // stayed in the cache.
    @Test
    fun `a comment's file posted as the object is left leaves no copy in the cache`() {
        val model = opened(mutableListOf()) { false }
        routes["p1/-/objects/o1/comments/create"] = held("""{"id": "m1"}""")
        val before = cached()
        model.createComment("Hello", uris = listOf(picked()))
        leave(model)
        assertEquals("THE POINT: the staged copy is deleted", before, cached())
    }

    @Test
    fun `a comment edit sent as the object is left says no failure`() {
        val failures = mutableListOf<MochiError>()
        val model = opened(failures) { false }
        routes["p1/-/objects/o1/comments/c1/update"] = held("""{"success": true}""")
        model.updateComment(CommentEdit("c1", "Reworded"))
        leave(model)
        assertEquals("THE POINT: no failure said once left", emptyList<MochiError>(), failures)
    }

    @Test
    fun `a comment edit's file sent as the object is left leaves no copy in the cache`() {
        val model = opened(mutableListOf()) { false }
        routes["p1/-/objects/o1/comments/c1/update"] = held("""{"success": true}""")
        val before = cached()
        model.updateComment(CommentEdit("c1", "Reworded", files = listOf(picked())))
        leave(model)
        assertEquals("THE POINT: the staged copy is deleted", before, cached())
    }

    @Test
    fun `an attachment added as the object is left leaves no copy in the cache`() {
        val model = opened(mutableListOf()) { false }
        routes["p1/-/objects/o1/attachments/create"] = held("""{"attachments": []}""")
        val before = cached()
        model.createAttachments(listOf(picked()))
        leave(model)
        assertEquals("THE POINT: the staged copy is deleted", before, cached())
    }
}
