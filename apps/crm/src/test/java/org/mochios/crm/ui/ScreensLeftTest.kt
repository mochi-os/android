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
import org.mochios.crm.model.CrmObject
import org.mochios.crm.settle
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

    @Test
    fun `a new object's form left while the people are read shows nothing`() {
        server.data(
            "p1/-/information",
            """{"crm": {"id": "p1"}, "classes": [{"id": "card", "name": "Card", "title": "title"}],
                "fields": {"card": []}, "options": {}, "views": [], "hierarchy": {"card": [""]}}""",
        )
        server.data("p1/-/objects", """{"objects": []}""")
        server.on("p1/-/people", held("""{"people": []}"""))
        val model = CreateObjectViewModel(SavedStateHandle(mapOf("crmId" to "p1")), server.repository(), ActiveViewStore(context))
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
}
