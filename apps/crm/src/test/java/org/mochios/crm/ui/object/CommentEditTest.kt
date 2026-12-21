// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.`object`

import android.net.Uri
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartReader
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
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.crm.CrmServer
import org.mochios.crm.R
import org.mochios.crm.model.CrmObject
import org.mochios.crm.settle
import org.mochios.crm.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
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
    private lateinit var server: CrmServer
    private var socket: MochiWebSocket? = null
    private val jobs = mutableListOf<Job>()

    /** One part of a multipart body: its name, its file's name, and its text. */
    private data class Part(val name: String, val file: String?, val text: String)

    private val update = "c1/-/objects/o1/comments/k1/update"

    @Before
    fun begin() {
        server = CrmServer(context)
    }

    @After
    fun end() {
        jobs.forEach { job -> job.cancel() }
        socket?.disconnectAll()
        server.stop()
    }

    /** A view model with o1 open, its failures gathered into [failures]. */
    private fun opened(failures: MutableList<MochiError>): ObjectDetailViewModel {
        server.data("c1/-/objects/o1", """{"object": {"id": "o1", "crm": "c1", "class": "company"}, "values": {"name": "Acme"}}""")
        val live = server.socket().also { socket = it }
        val model = ObjectDetailViewModel(server.repository(), server.session, live)
        jobs += CoroutineScope(Dispatchers.Main).launch { model.actionFailed.collect { failures += it } }
        model.loadWithInitialObject("c1", "o1", CrmObject(id = "o1", crm = "c1", values = mapOf("name" to "Acme")))
        settle(300)
        return model
    }

    /** The parts of the one edit sent, which must have gone multipart. */
    private fun parts(): List<Part> {
        val sent = server.of(update).single()
        assertTrue("the edit went as ${sent.type}", sent.type.startsWith("multipart/form-data"))
        val boundary = checkNotNull(sent.type.toMediaType().parameter("boundary"))
        val parts = mutableListOf<Part>()
        MultipartReader(Buffer().writeUtf8(sent.body), boundary).use { reader ->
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
        model.updateComment(CommentEdit(comment = "k1", text = "Reworded")) { saved++ }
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
        model.updateComment(CommentEdit("k1", "Reworded", remove = listOf("01ab", "01cd"), files = listOf(picked()))) { saved++ }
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
        server.data(update, """{"success": true}""")
        val listed = AtomicReference("""{"comments": [{"id": "k1", "author": "me", "body": "As posted", "name": "Ann"}]}""")
        server.on("c1/-/objects/o1/comments") { CrmServer.ok(listed.get()) }
        val failures = mutableListOf<MochiError>()
        val model = opened(failures)
        listed.set("""{"comments": [{"id": "k1", "author": "me", "body": "Reworded", "name": "Ann"}]}""")
        var shown: String? = null
        model.updateComment(CommentEdit("k1", "Reworded")) { shown = model.uiState.value.comments.single().text }
        until("the edit is saved") { shown != null }
        assertEquals("THE POINT: the comment as saved is there when the edit closes", "Reworded", shown)
        assertEquals(emptyList<MochiError>(), failures)
    }

    @Test
    fun `a refused edit is said and stays open`() {
        server.refuse(update, "Attachment not found", 404)
        val failures = mutableListOf<MochiError>()
        val model = opened(failures)
        var saved = 0
        model.updateComment(CommentEdit("k1", "Reworded", remove = listOf("gone"))) { saved++ }
        until("the refusal is said") { failures.isNotEmpty() }
        settle()
        assertEquals("THE POINT: the edit is not ended", 0, saved)
        assertEquals(1, failures.size)
    }

    @Test
    fun `a second Save while the first is sent goes once`() {
        val reached = CountDownLatch(1)
        val gate = CountDownLatch(1)
        server.on(update) {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
            CrmServer.ok("""{"success": true}""")
        }
        val model = opened(mutableListOf())
        var saved = 0
        model.updateComment(CommentEdit("k1", "Reworded", files = listOf(picked()))) { saved++ }
        until("the first save reaches the server") { reached.count == 0L }
        assertEquals("the comment shows as saving while its save is sent", setOf("k1"), model.commentSaves.value)
        model.updateComment(CommentEdit("k1", "Reworded", files = listOf(picked()))) { saved++ }
        settle()
        gate.countDown()
        until("the first save answers") { saved >= 1 }
        settle()
        assertEquals("and no longer once it is answered", emptySet<String>(), model.commentSaves.value)
        assertEquals("THE POINT: the files are sent once", 1, server.of(update).size)
        assertEquals(1, saved)
        model.updateComment(CommentEdit("k1", "Reworded again")) { saved++ }
        until("a later save") { saved == 2 }
        assertEquals("a save after it answered goes", 2, server.of(update).size)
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
            body = "as posted",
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
                    crmId = "crm",
                    drafts = drafts,
                    target = "record",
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
        val attach = rule.onAllNodesWithContentDescription(string(R.string.crm_comment_attach))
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
        val attach = { rule.onAllNodesWithContentDescription(string(R.string.crm_comment_attach))[0] }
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
