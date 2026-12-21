// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import android.net.Uri
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartReader
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R as MochiR
import org.mochios.android.api.MochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.projects.R
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.model.ProjectObject
import org.mochios.projects.repository.ProjectsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Editing a comment changes its files as well as its text: the edit shows
 * the comment's attachments, each removable, and takes files picked as the
 * composer does; Save sends the text, the ids taken off and the new files in
 * one request, and the edit ends only once the server has them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class CommentEditTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private lateinit var socket: MochiWebSocket
    private val jobs = mutableListOf<Job>()

    /** One part of a multipart body: its name, its file's name, and its text. */
    private data class Part(val name: String, val file: String?, val text: String)

    /** Each request: its path under `/projects/`, content type and body. */
    private val asked = ConcurrentLinkedQueue<Triple<String, String, String>>()

    /** Answers by path under `/projects/`; `{"data": {}}` otherwise. */
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()

    private val update = "p1/-/objects/o1/comments/c1/update"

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
                val path = full.substringAfter("/projects/")
                asked.add(Triple(path, request.getHeader("Content-Type").orEmpty(), request.body.readUtf8()))
                return routes[path]?.invoke(request) ?: ok("{}")
            }
        }
        server.start()
    }

    @After
    fun end() {
        jobs.forEach { job -> job.cancel() }
        if (::socket.isInitialized) socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    /** A view model with o1 open, its failures gathered into [failures]. */
    private fun opened(failures: MutableList<MochiError>): ObjectDetailViewModel {
        routes["p1/-/objects/o1"] = { ok("""{"object": {"id": "o1", "project": "p1", "class": "task"}, "values": {"title": "Old"}}""") }
        val base = server.url("/").toString().trimEnd('/')
        val session = SessionManager(context)
        runBlocking { session.setServerUrl(base) }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/projects/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProjectsApi::class.java)
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base

            override suspend fun token(app: String): String? = "token"

            override suspend fun invalidate(app: String) {
            }
        })
        val model = ObjectDetailViewModel(ProjectsRepository(api, FileStore(context), context, session), session, socket)
        jobs += CoroutineScope(Dispatchers.Main).launch { model.actionFailed.collect { failures += it } }
        model.loadWithInitialObject("p1", "o1", ProjectObject(id = "o1", project = "p1", values = mapOf("title" to "Old")))
        settle()
        return model
    }

    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private fun settle() {
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    /** The edits sent to the server. */
    private fun updates() = asked.filter { (path, _, _) -> path == update }

    /** The parts of the one edit sent, which must have gone multipart. */
    private fun parts(): List<Part> {
        val (_, type, body) = updates().single()
        assertTrue("the edit went as $type", type.startsWith("multipart/form-data"))
        val boundary = checkNotNull(type.toMediaType().parameter("boundary"))
        val parts = mutableListOf<Part>()
        MultipartReader(Buffer().writeUtf8(body), boundary).use { reader ->
            while (true) {
                val part = reader.nextPart() ?: break
                val disposition = part.headers["Content-Disposition"].orEmpty()
                val name = Regex("""(?:^|;\s*)name="([^"]*)"""").find(disposition)?.groupValues?.get(1).orEmpty()
                val file = Regex("""filename="([^"]*)"""").find(disposition)?.groupValues?.get(1)
                parts += Part(name, file, part.body.readUtf8())
            }
        }
        return parts
    }

    /** A picked file, as the document picker hands one over. */
    private fun picked(): Uri {
        val folder = File(context.filesDir, "picked").apply { mkdirs() }
        return Uri.fromFile(File(folder, "notes.txt").apply { writeText("notes") })
    }

    // Every file under the cache: a picked file is staged in a directory of its own.
    private fun cached(): Set<String> =
        context.cacheDir.walk().filter { file -> file.isFile }.map { file -> file.relativeTo(context.cacheDir).path }.toSet()

    @Test
    fun `a text edit goes multipart, naming nothing to remove or add`() {
        val model = opened(mutableListOf())
        var saved = 0
        model.updateComment(CommentEdit(comment = "c1", text = "Reworded")) { saved++ }
        until("the edit is saved") { saved == 1 }
        assertEquals(
            "THE POINT: the text alone, with no remove part and no files",
            listOf(Part("content", null, "Reworded")),
            parts(),
        )
    }

    @Test
    fun `an edit sends the attachments it takes off as one JSON array, and its files as the create does`() {
        val model = opened(mutableListOf())
        val before = cached()
        var saved = 0
        model.updateComment(CommentEdit("c1", "Reworded", remove = listOf("01ab", "01cd"), files = listOf(picked()))) { saved++ }
        until("the edit is saved") { saved == 1 }
        val sent = parts()
        assertEquals("Reworded", sent.single { part -> part.name == "content" }.text)
        assertEquals("THE POINT: the ids as one JSON array", """["01ab","01cd"]""", sent.single { part -> part.name == "remove" }.text)
        val file = sent.single { part -> part.name == "files" }
        assertEquals("notes.txt", file.file)
        assertEquals("notes", file.text)
        assertEquals("the staged copy is deleted", before, cached())
    }

    @Test
    fun `a saved edit ends once the server has it, showing the comment as saved, though an older server answers success alone`() {
        routes[update] = { ok("""{"success": true}""") }
        val listed = AtomicReference("""{"comments": [{"id": "c1", "author": "me", "content": "As posted", "name": "Ann"}]}""")
        routes["p1/-/objects/o1/comments"] = { ok(listed.get()) }
        val failures = mutableListOf<MochiError>()
        val model = opened(failures)
        listed.set("""{"comments": [{"id": "c1", "author": "me", "content": "Reworded", "name": "Ann"}]}""")
        var shown: String? = null
        model.updateComment(CommentEdit("c1", "Reworded")) { shown = model.uiState.value.comments.single().text }
        until("the edit is saved") { shown != null }
        assertEquals("THE POINT: the comment as saved is there when the edit closes", "Reworded", shown)
        assertEquals(emptyList<MochiError>(), failures)
    }

    @Test
    fun `a refused edit is said and stays open`() {
        routes[update] = { MockResponse().setResponseCode(404).setBody("""{"error": "Attachment not found"}""") }
        val failures = mutableListOf<MochiError>()
        val model = opened(failures)
        var saved = 0
        model.updateComment(CommentEdit("c1", "Reworded", remove = listOf("gone"))) { saved++ }
        until("the refusal is said") { failures.isNotEmpty() }
        settle()
        assertEquals("THE POINT: the edit is not ended", 0, saved)
        assertEquals(1, failures.size)
    }

    @Test
    fun `a second Save while the first is sent goes once`() {
        val reached = CountDownLatch(1)
        val gate = CountDownLatch(1)
        routes[update] = {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
            ok("""{"success": true}""")
        }
        val model = opened(mutableListOf())
        var saved = 0
        model.updateComment(CommentEdit("c1", "Reworded", files = listOf(picked()))) { saved++ }
        until("the first save reaches the server") { reached.count == 0L }
        assertEquals("the comment shows as saving while its save is sent", setOf("c1"), model.commentSaves.value)
        model.updateComment(CommentEdit("c1", "Reworded", files = listOf(picked()))) { saved++ }
        settle()
        gate.countDown()
        until("the first save answers") { saved >= 1 }
        settle()
        assertEquals("and no longer once it is answered", emptySet<String>(), model.commentSaves.value)
        assertEquals("THE POINT: the files are sent once", 1, updates().size)
        assertEquals(1, saved)
        model.updateComment(CommentEdit("c1", "Reworded again")) { saved++ }
        until("a later save") { saved == 2 }
        assertEquals("a save after it answered goes", 2, updates().size)
    }

    // ---- The edit on screen ----

    private val drafts = CommentDrafts()
    private val edits = CommentEdits()
    private val sent = mutableListOf<CommentEdit>()
    private var close: (() -> Unit)? = null
    private val chosen: Uri = Uri.parse("content://picker/chosen")

    /** The comments the view model says are being saved. */
    private val saving = mutableStateOf<Set<String>>(emptySet())

    /** Hands [chosen] back to whichever picker is launched. */
    private val owner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                dispatchResult(requestCode, listOf(chosen))
            }
        }
    }

    private fun string(id: Int) = context.getString(id)

    /** The tab with one comment of the signed-in person's, carrying two attachments. */
    private fun show() {
        val comment = Comment(
            id = "first",
            author = "me",
            content = "as posted",
            authorName = "Ann",
            attachments = listOf(
                Attachment(id = "a1", name = "report.pdf", type = "application/pdf"),
                Attachment(id = "a2", name = "notes.txt", type = "text/plain"),
            ),
        )
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                CommentsTab(
                    comments = listOf(comment),
                    currentUserId = "me",
                    projectId = "project",
                    drafts = drafts,
                    target = "ticket",
                    onCreateComment = { _, _, _ -> },
                    resolveFileName = { "chosen.txt" },
                    onUpdateComment = { edit, saved ->
                        sent += edit
                        close = saved
                    },
                    onDeleteComment = {},
                    edits = edits,
                    saving = saving.value,
                )
            }
        }
    }

    /** Opens the edit, takes report.pdf off and picks a file to add. */
    private fun change() {
        rule.onNodeWithContentDescription(string(MochiR.string.common_edit)).performClick()
        rule.onNode(hasSetTextAction() and hasText("as posted")).assertExists()
        rule.onNodeWithText("report.pdf").assertExists()
        rule.onNodeWithText("notes.txt").assertExists()
        rule.onNodeWithText("report.pdf").performClick()
        rule.onNodeWithText("report.pdf").assertDoesNotExist()
        // The edit's own picker, before the composer's below the thread.
        val attach = rule.onAllNodesWithContentDescription(string(R.string.projects_comment_attach))
        attach.assertCountEquals(2)
        attach[0].performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("chosen.txt").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `an edit shows the comment's attachments, and Save sends the one taken off and the file added`() {
        show()
        change()
        rule.onNodeWithText(string(MochiR.string.common_save)).performClick()
        rule.waitForIdle()
        assertEquals(
            "THE POINT: the removal and the added file reach the request",
            listOf(CommentEdit("first", "as posted", remove = listOf("a1"), files = listOf(chosen))),
            sent,
        )
        rule.onNode(hasSetTextAction() and hasText("as posted")).assertExists()
        rule.onNodeWithText("chosen.txt").assertExists()
        rule.onNodeWithText("report.pdf").assertDoesNotExist()
        rule.runOnIdle { checkNotNull(close).invoke() }
        rule.onNode(hasSetTextAction() and hasText("as posted")).assertDoesNotExist()
        assertNull("the saved edit's text is forgotten", drafts.edit("first"))
        assertEquals("and its files", emptySet<String>() to emptyList<Uri>(), edits.removed("first") to edits.added("first"))
    }

    @Test
    fun `an edit being saved takes no input until it is answered, and takes it again after a refusal`() {
        show()
        change()
        rule.onNodeWithText(string(MochiR.string.common_save)).performClick()
        rule.runOnIdle { saving.value = setOf("first") }
        // The edit's field, the one place the text shows while it is edited: a
        // disabled field offers no SetText to match it by.
        val field = rule.onNode(hasText("as posted"))
        val attach = { rule.onAllNodesWithContentDescription(string(R.string.projects_comment_attach))[0] }
        field.assertIsNotEnabled()
        rule.onNodeWithText(string(MochiR.string.common_save)).assertIsNotEnabled()
        rule.onNodeWithText(string(MochiR.string.common_cancel)).assertIsNotEnabled()
        attach().assertIsNotEnabled()
        // A refused save leaves the edit open, as it was sent.
        rule.runOnIdle { saving.value = emptySet() }
        field.assertIsEnabled()
        rule.onNodeWithText(string(MochiR.string.common_save)).assertIsEnabled()
        rule.onNodeWithText(string(MochiR.string.common_cancel)).assertIsEnabled()
        attach().assertIsEnabled()
    }

    @Test
    fun `Cancel sends nothing and forgets the files`() {
        show()
        change()
        rule.onNodeWithText(string(MochiR.string.common_cancel)).performClick()
        rule.waitForIdle()
        assertEquals("THE POINT: nothing is sent", emptyList<CommentEdit>(), sent)
        assertNull(drafts.edit("first"))
        assertEquals(emptySet<String>() to emptyList<Uri>(), edits.removed("first") to edits.added("first"))
        rule.onNodeWithContentDescription(string(MochiR.string.common_edit)).performClick()
        rule.onNodeWithText("report.pdf").assertExists()
        rule.onNodeWithText("chosen.txt").assertDoesNotExist()
    }
}
