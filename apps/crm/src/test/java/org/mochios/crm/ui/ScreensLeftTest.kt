// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.crm.CrmServer
import org.mochios.crm.lib.ActiveViewStore
import org.mochios.crm.lib.RememberedValuesStore
import org.mochios.crm.model.CrmObject
import org.mochios.crm.settle
import org.mochios.crm.ui.`object`.CommentEdit
import org.mochios.crm.ui.`object`.ObjectDetailViewModel
import org.mochios.crm.ui.crm.CreateObjectViewModel
import org.mochios.crm.ui.crmlist.CreateCrmViewModel
import org.mochios.crm.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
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
    private lateinit var server: CrmServer
    private var socket: MochiWebSocket? = null
    private val jobs = mutableListOf<Job>()

    /** Counted down as the held request reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the held request's answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        server = CrmServer(context)
    }

    @After
    fun end() {
        gate.countDown()
        jobs.forEach { job -> job.cancel() }
        socket?.disconnectAll()
        server.stop()
    }

    /** An answer of [json] to the first request it is given while [holding] says so, held until the test lets it go. */
    private fun held(json: String, holding: () -> Boolean = { true }): (RecordedRequest) -> MockResponse = {
        if (holding() && reached.count > 0) {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
        }
        CrmServer.ok(json)
    }

    /** Clears [model], as leaving its screen does, once the held request has reached the server. */
    private fun leave(model: ViewModel) {
        until("the held request") { reached.count == 0L }
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
        gate.countDown()
        settle()
    }

    @Test
    fun `a CRM whose backup failed, left while it is taken back, shows no error`() {
        server.data("-/create", """{"id": "c1", "fingerprint": "f1"}""")
        server.refuse("f1/-/design/import", "The design is not valid", 500)
        server.on("c1/-/delete", held("""{"success": true}"""))
        val model = CreateCrmViewModel(server.repository())
        model.createCrm("Sales", "private", false, """{"design": {}}""")
        leave(model)
        assertNull("THE POINT: no error once left", model.uiState.value.error)
        assertTrue("nothing written over the create in flight", model.uiState.value.isCreating)
    }

    // The restore's failure reached its rollback, whose delete the cancelled
    // coroutine refused at once: the CRM stayed, half restored.
    @Test
    fun `a CRM left while its backup is restored, which then fails, is taken back`() {
        server.data("-/create", """{"id": "c1", "fingerprint": "f1"}""")
        server.on("f1/-/design/import") {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
            MockResponse().setResponseCode(500).setBody("""{"error": "The design is not valid"}""")
        }
        val model = CreateCrmViewModel(server.repository())
        model.createCrm("Sales", "private", false, """{"design": {}}""")
        leave(model)
        until("THE POINT: the CRM taken back once left") { server.of("c1/-/delete").isNotEmpty() }
    }

    // The create's cancellation ended the import before its restore began:
    // the server made the CRM, and it stayed, empty.
    @Test
    fun `a CRM left while it is created is restored to its end`() {
        server.on("-/create", held("""{"id": "c1", "fingerprint": "f1"}"""))
        server.data("f1/-/design/import", "{}")
        val model = CreateCrmViewModel(server.repository())
        model.createCrm("Sales", "private", false, """{"design": {}}""")
        leave(model)
        until("THE POINT: the backup restored once left") { server.of("f1/-/design/import").isNotEmpty() }
    }

    @Test
    fun `a new object's form left while the people are read shows nothing`() {
        server.data(
            "p1/-/information",
            """{"crm": {"id": "p1"}, "classes": [{"id": "card", "name": "Card", "title": "title"}],
                "fields": {"card": []}, "options": {}, "views": [], "hierarchy": {"card": [""]}}""",
        )
        server.data("p1/-/objects", """{"objects": []}""")
        server.on("p1/-/people", held("""{"people": []}"""))
        val model = CreateObjectViewModel(SavedStateHandle(mapOf("crmId" to "p1")), server.repository(), ActiveViewStore(context), RememberedValuesStore(context))
        leave(model)
        assertTrue("THE POINT: nothing shown loaded once left", model.uiState.value.isLoading)
        assertNull("nor an error", model.uiState.value.loadError)
    }

    /** An object open on o1, its failures gathered into [failures], its comments and attachments held once [holding] is set. */
    private fun opened(failures: MutableList<MochiError>, holding: () -> Boolean): ObjectDetailViewModel {
        server.data("p1/-/objects/o1", """{"object": {"id": "o1", "crm": "p1", "parent": ""}, "values": {"title": "Old"}}""")
        server.on("p1/-/objects/o1/comments", held("""{"comments": []}""", holding))
        server.on("p1/-/objects/o1/attachments", held("""{"attachments": []}""", holding))
        server.data("p1/-/objects/o1/comments/create", """{"id": "m1"}""")
        server.data("p1/-/objects/o1/attachments/create", """{"attachments": []}""")
        val live = server.socket().also { socket = it }
        val model = ObjectDetailViewModel(server.repository(), server.session, live)
        jobs += CoroutineScope(Dispatchers.Main).launch { model.actionFailed.collect { failures += it } }
        model.loadWithInitialObject("p1", "o1", CrmObject(id = "o1", crm = "p1", values = mapOf("title" to "Old")))
        settle(300)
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
        server.on("p1/-/objects/o1/comments/create", held("""{"id": "m1"}"""))
        val before = cached()
        model.createComment("Hello", uris = listOf(picked()))
        leave(model)
        assertEquals("THE POINT: the staged copy is deleted", before, cached())
    }

    @Test
    fun `a comment edit sent as the object is left says no failure`() {
        val failures = mutableListOf<MochiError>()
        val model = opened(failures) { false }
        server.on("p1/-/objects/o1/comments/c1/update", held("""{"success": true}"""))
        model.updateComment(CommentEdit("c1", "Reworded"))
        leave(model)
        assertEquals("THE POINT: no failure said once left", emptyList<MochiError>(), failures)
    }

    @Test
    fun `a comment edit's file sent as the object is left leaves no copy in the cache`() {
        val model = opened(mutableListOf()) { false }
        server.on("p1/-/objects/o1/comments/c1/update", held("""{"success": true}"""))
        val before = cached()
        model.updateComment(CommentEdit("c1", "Reworded", files = listOf(picked())))
        leave(model)
        assertEquals("THE POINT: the staged copy is deleted", before, cached())
    }

    @Test
    fun `an attachment added as the object is left leaves no copy in the cache`() {
        val model = opened(mutableListOf()) { false }
        server.on("p1/-/objects/o1/attachments/create", held("""{"attachments": []}"""))
        val before = cached()
        model.createAttachments(listOf(picked()))
        leave(model)
        assertEquals("THE POINT: the staged copy is deleted", before, cached())
    }
}
