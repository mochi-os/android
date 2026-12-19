// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.crm

import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.Staging
import org.mochios.crm.CrmServer
import org.mochios.crm.lib.ActiveViewStore
import org.mochios.crm.lib.RememberedValuesStore
import org.mochios.crm.settle
import org.mochios.crm.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Create sends the object and its values in one request, so a refused value
 * makes nothing; attachments that fail are said, and Create again sends
 * just those to the object already made rather than making another.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class CreateObjectTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: CrmServer

    /** Whether the server refuses an upload of bad.txt, or a copy. */
    @Volatile private var refusing = true

    private val create = "p1/-/objects/create"
    private val upload = "p1/-/objects/o9/attachments/create"
    private val copy = "p1/-/objects/o9/attachments/copy"

    @Before
    fun begin() {
        server = CrmServer(context)
        server.data("p1/-/information", """{"crm": {"id": "p1"},
            "classes": [{"id": "card", "name": "Card", "title": "title"}],
            "fields": {"card": [{"id": "title", "name": "Title", "fieldtype": "text", "rank": 1},
                {"id": "status", "name": "Status", "fieldtype": "text", "rank": 2}]},
            "options": {}, "views": [], "hierarchy": {"card": [""]}}""")
        server.data("p1/-/objects", """{"objects": []}""")
        server.data("p1/-/people", """{"people": []}""")
        server.data(create, """{"id": "o9", "class": "card", "values": {"status": "Done"}}""")
        server.on(upload) { request ->
            if (refusing && request.body.clone().readUtf8().contains("bad.txt")) {
                MockResponse().setResponseCode(400).setBody("""{"error": "File refused"}""")
            } else {
                CrmServer.ok("""{"attachments": []}""")
            }
        }
        server.on(copy) {
            if (refusing) MockResponse().setResponseCode(500).setBody("""{"error": "Copy failed"}""")
            else CrmServer.ok("""{"attachments": []}""")
        }
    }

    @After
    fun end() = server.stop()

    private fun model(copy: String? = null): CreateObjectViewModel {
        val route = buildMap<String, Any?> {
            put("crmId", "p1")
            if (copy != null) put("copy", copy)
        }
        val model = CreateObjectViewModel(SavedStateHandle(route), server.repository(), ActiveViewStore(context), RememberedValuesStore(context))
        until("the form") { !model.uiState.value.isLoading }
        return model
    }

    /** The values kept for the next new object, as a later form reads them. */
    private val remembered get() = RememberedValuesStore(context)

    /**
     * A design whose selects remember their value: the CRM's entity id is not
     * the one its route names, so the values are seen to be kept by the
     * entity's.
     */
    private fun remembering() {
        server.data("p1/-/information", """{"crm": {"id": "entity1", "fingerprint": "p1"},
            "classes": [{"id": "card", "name": "Card", "title": "title"}, {"id": "deal", "name": "Deal", "title": "title"}],
            "fields": {"card": [{"id": "title", "name": "Title", "fieldtype": "text", "rank": 1},
                {"id": "stage", "name": "Stage", "fieldtype": "enumerated", "flags": "remember", "rank": 2},
                {"id": "priority", "name": "Priority", "fieldtype": "enumerated", "flags": "required,remember", "rank": 3},
                {"id": "kind", "name": "Kind", "fieldtype": "enumerated", "rank": 4}],
                "deal": [{"id": "title", "name": "Title", "fieldtype": "text", "rank": 1},
                {"id": "stage", "name": "Stage", "fieldtype": "enumerated", "flags": "remember", "rank": 2}]},
            "options": {"card": {"stage": [{"id": "lead", "name": "Lead"}, {"id": "won", "name": "Won"}],
                "priority": [{"id": "low", "name": "Low"}, {"id": "high", "name": "High"}],
                "kind": [{"id": "small", "name": "Small"}, {"id": "large", "name": "Large"}]},
                "deal": {"stage": [{"id": "open", "name": "Open"}, {"id": "closed", "name": "Closed"}]}},
            "views": [], "hierarchy": {"card": [""], "deal": [""]}}""")
        server.data("p1/-/objects", """{"objects": [{"id": "o1", "class": "card", "parent": "",
            "values": {"title": "Original", "priority": "low"}}]}""")
        server.data("p1/-/objects/o1/attachments", """{"attachments": []}""")
        server.data(create, """{"id": "o9", "class": "card"}""")
    }

    @Test
    fun `a new object's form opens on the values the last one created here left, by the CRM's entity`() {
        remembering()
        remembered.set("entity1", "card", mapOf("stage" to "won", "priority" to "high"))
        remembered.set("entity1", "deal", mapOf("stage" to "closed"))
        remembered.set("p1", "card", mapOf("stage" to "lead"))
        val model = model()
        model.seedValues("card", emptyMap())
        assertEquals("THE POINT", "won", model.form.value.values["stage"])
        assertEquals("high", model.form.value.values["priority"])
        assertNull("a field that does not remember", model.form.value.values["kind"])
        model.selectClass("deal")
        model.seedValues("deal", emptyMap())
        assertEquals("another class picked takes its own", "closed", model.form.value.values["stage"])
    }

    @Test
    fun `a board column's value beats the remembered one`() {
        remembering()
        remembered.set("entity1", "card", mapOf("stage" to "won"))
        val model = model()
        model.seedValues("card", mapOf("stage" to "lead"))
        assertEquals("THE POINT", "lead", model.form.value.values["stage"])
    }

    @Test
    fun `a remembered option since deleted is not put on the form`() {
        remembering()
        remembered.set("entity1", "card", mapOf("stage" to "gone", "priority" to "gone"))
        val model = model()
        model.seedValues("card", emptyMap())
        assertNull("THE POINT", model.form.value.values["stage"])
        assertEquals("a required select takes its first option", "low", model.form.value.values["priority"])
    }

    @Test
    fun `a copy neither takes the remembered values nor leaves its own`() {
        remembering()
        remembered.set("entity1", "card", mapOf("stage" to "won", "priority" to "high"))
        val model = model(copy = "o1")
        model.seedValues("card", mapOf("title" to "Original", "priority" to "low"))
        assertNull("THE POINT: the copy's empty stage stays empty", model.form.value.values["stage"])
        model.createObject("card", "Original", initialValues = mapOf("priority" to "low"))
        until("the object") { model.uiState.value.createdObjectId == "o9" }
        assertEquals("THE POINT: nothing kept from the copy", "won", remembered.get("entity1", "card", "stage"))
        assertEquals("high", remembered.get("entity1", "card", "priority"))
    }

    @Test
    fun `a create keeps each remembered value for the next, an emptied one as empty`() {
        remembering()
        remembered.set("entity1", "card", mapOf("stage" to "won"))
        val model = model()
        model.seedValues("card", emptyMap())
        model.setValue("stage", "")
        model.setValue("priority", "high")
        model.createObject("card", "Hello", initialValues = mapOf("priority" to "high"))
        until("the object") { model.uiState.value.createdObjectId == "o9" }
        assertEquals("THE POINT", "high", remembered.get("entity1", "card", "priority"))
        assertEquals("THE POINT: emptied, so the next starts empty", "", remembered.get("entity1", "card", "stage"))
        assertNull("a field that does not remember", remembered.get("entity1", "card", "kind"))
        val next = model()
        next.seedValues("card", emptyMap())
        assertEquals("high", next.form.value.values["priority"])
        assertNull(next.form.value.values["stage"])
    }

    @Test
    fun `values are kept only once the create has succeeded, attachments and all`() {
        remembering()
        val model = model()
        val bad = file("bad.txt")
        model.createObject("card", "Hello", initialValues = mapOf("priority" to "high"), uris = listOf(bad))
        finished(model)
        assertEquals("o9", model.uiState.value.made)
        assertNull("THE POINT", remembered.get("entity1", "card", "priority"))
        refusing = false
        model.createObject("card", "Hello", initialValues = mapOf("priority" to "high"), uris = listOf(bad))
        until("the object") { model.uiState.value.createdObjectId == "o9" }
        assertEquals("high", remembered.get("entity1", "card", "priority"))
    }

    private fun file(name: String): Uri {
        val folder = File(context.filesDir, "picked").apply { mkdirs() }
        val file = File(folder, name).apply { writeText("contents of $name") }
        return Uri.fromFile(file)
    }

    private fun finished(model: CreateObjectViewModel) =
        until("the create") { !model.uiState.value.isCreating && server.of(create).isNotEmpty() }

    @Test
    fun `the values go with the create, in the one request`() {
        val model = model()
        model.createObject("card", "Hello", initialValues = mapOf("status" to "Done"))
        until("the object") { model.uiState.value.createdObjectId == "o9" }
        val body = server.of(create).single().json()
        assertEquals("Hello", body.get("title").asString)
        assertEquals("Done", body.getAsJsonObject("values").get("status").asString)
        assertTrue(server.sent.none { sent -> sent.path.startsWith("p1/-/objects/o9/values/") })
    }

    @Test
    fun `a refused value makes nothing and keeps the form`() {
        server.refuse(create, "Status is too long")
        val model = model()
        model.createObject("card", "Hello", initialValues = mapOf("status" to "x".repeat(10)))
        finished(model)
        assertEquals("Status is too long", model.uiState.value.createError?.message)
        assertNull(model.uiState.value.createdObjectId)
        assertNull(model.uiState.value.made)
    }

    @Test
    fun `a failed upload is said, and Create again sends only it to the object already made`() {
        val model = model()
        val good = file("good.txt")
        val bad = file("bad.txt")
        model.createObject("card", "Hello", uris = listOf(good, bad))
        finished(model)
        assertEquals(1, model.uiState.value.failedAttachments)
        assertEquals("File refused", model.uiState.value.createError?.message)
        assertEquals("o9", model.uiState.value.made)
        assertNull(model.uiState.value.createdObjectId)
        assertEquals(2, server.of(upload).size)

        refusing = false
        model.createObject("card", "Hello", uris = listOf(good, bad))
        until("the object") { model.uiState.value.createdObjectId == "o9" }
        assertEquals("THE POINT: no second object", 1, server.of(create).size)
        val again = server.of(upload).drop(2)
        assertEquals(1, again.size)
        assertTrue(again.single().body.contains("bad.txt"))
        assertFalse(again.single().body.contains("good.txt"))
        assertEquals(0, model.uiState.value.failedAttachments)
        assertNull(model.uiState.value.made)
    }

    @Test
    fun `a failed copy counts each attachment, and is copied once on the retry`() {
        val model = model()
        model.createObject("card", "Hello", copies = listOf("a1", "a2"))
        finished(model)
        assertEquals(2, model.uiState.value.failedAttachments)
        assertEquals("Copy failed", model.uiState.value.createError?.message)
        refusing = false
        model.createObject("card", "Hello", copies = listOf("a1", "a2"))
        until("the object") { model.uiState.value.createdObjectId == "o9" }
        assertEquals(1, server.of(create).size)
        assertEquals(2, server.of(copy).size)
    }

    @Test
    fun `the form says how many attachments did not arrive, and why`() {
        val model = model()
        rule.setContent { CreateObjectScreen(onBack = {}, onCreated = {}, viewModel = model) }
        model.createObject("card", "Hello", uris = listOf(file("bad.txt")), copies = listOf("a1"))
        finished(model)
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("2 attachments could not be added: File refused").fetchSemanticsNodes().isNotEmpty())
    }

    // The form left while a later file was staged kept the copies of
    // the files staged before it, which no finally discarded.
    @Test
    fun `a form left while a file is staged leaves no copy of those staged before it`() {
        val model = model()
        val good = file("staged.txt")
        // A pipe the staging blocks on until something writes to it.
        val slow = File(File(context.filesDir, "picked"), "slow.txt")
        slow.delete()
        assertEquals(0, ProcessBuilder("mkfifo", slow.path).start().waitFor())
        model.createObject("card", "Hello", uris = listOf(good, Uri.fromFile(slow)))
        val copy = File(File(context.cacheDir, Staging.PICKED), "staged.txt")
        until("the first file staged") { copy.exists() }
        settle(300)
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
        Thread({ slow.outputStream().use { output -> output.write(1) } }, "writer").apply { isDaemon = true }.start()
        until("THE POINT: the staged copy discarded once the form is left") { !copy.exists() }
    }
}
