// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import android.content.Intent
import androidx.core.content.IntentCompat
import androidx.lifecycle.SavedStateHandle
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.android.i18n.Format
import org.mochios.android.i18n.UserPreferences
import org.mochios.android.share.EXTRA_ADDRESS
import org.mochios.android.share.EXTRA_WORDS
import org.mochios.calendars.api.CalendarsApi
import org.mochios.calendars.api.MenuApi
import org.mochios.calendars.di.Viewer
import org.mochios.calendars.model.EventDraft
import org.mochios.calendars.model.Repeat
import org.mochios.calendars.model.Zone
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.ui.editor.EditorUiState
import org.mochios.calendars.ui.editor.Ending
import org.mochios.calendars.ui.editor.EventEditScreen
import org.mochios.calendars.ui.editor.EventEditViewModel
import org.mochios.calendars.ui.editor.Follow
import org.mochios.calendars.ui.editor.Frequency
import org.mochios.calendars.ui.editor.Recurrence
import org.mochios.calendars.ui.editor.Scope
import org.mochios.calendars.ui.editor.eventShare
import org.mochios.calendars.ui.editor.eventWhen
import org.mochios.calendars.ui.editor.recurrence
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import android.os.Looper
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.mochios.android.R as MochiR

/**
 * The event editor against a server, as the web's side panel behaves: the
 * server opens the event or occurrence into the form and writes it from the
 * form, and the editor only fills it in. An event that will not load is a
 * failure with Retry, an open event saves as it goes and a write over one
 * changed elsewhere is refused with Reload, a series asks which of it a save
 * is for and goes on where the server says, a new event is made by Create,
 * and nothing more can be asked of the event while a save runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorFlowTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: CalendarsRepository
    private val gson = Gson()

    /** Answers by path, in order, the last one repeating. */
    private val answers = ConcurrentHashMap<String, ConcurrentLinkedQueue<MockResponse>>()
    private val asked = ConcurrentLinkedQueue<String>()

    /** The last body sent to each path, and the last address each was asked at. */
    private val bodies = ConcurrentHashMap<String, String>()
    private val urls = ConcurrentHashMap<String, HttpUrl>()

    /** Every address `-/events/open` was asked at, in order. */
    private val opens = ConcurrentLinkedQueue<HttpUrl>()

    /** The editor the screen went on as. */
    private var followed: Follow? = null
    private var created = false
    private var left = false
    private var deleted = false

    @Before
    fun start() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringAfter("/calendars/").substringBefore("?")
                asked.add(path)
                bodies[path] = request.body.readUtf8()
                request.requestUrl?.let { url ->
                    urls[path] = url
                    if (path == "-/events/open") opens.add(url)
                }
                val queue = answers[path] ?: return MockResponse().setResponseCode(404)
                return if (queue.size > 1) queue.poll()!! else queue.peek()!!
            }
        }
        server.start()
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/calendars/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        repository = CalendarsRepository(
            retrofit.create(CalendarsApi::class.java),
            retrofit.create(MenuApi::class.java),
            FileStore(context),
            context,
        )
        respond("-/calendars", ok("""{"calendars": [{"id": "c1", "name": "Home", "default": true, "kind": "own"}]}"""))
        respond("-/preferences/get", ok("""{"preferences": {}}"""))
    }

    @After
    fun stop() = server.shutdown()

    private fun respond(path: String, vararg responses: MockResponse) {
        answers[path] = ConcurrentLinkedQueue(responses.toList())
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private val LONDON = "Europe/London"

    /** An instant, written in UTC. */
    private fun utc(text: String) = java.time.Instant.parse(text).epochSecond

    /** The stored event's tree, which the phone never reads, only hands back to undo a delete. */
    private val TREE = """[{"name": "VEVENT", "properties": [{"name": "SUMMARY", "params": {}, "value": "Stand-up"}], "components": []}]"""

    /** A stand-up on 2 October 2026 from 11:00 to 12:00 London, as the server gives its form. */
    private fun stand(title: String = "Stand-up") = EventDraft(
        title = title,
        calendar = "c1",
        start = "2026-10-02",
        startTime = 660,
        finish = "2026-10-02",
        finishTime = 720,
        zone = Zone(LONDON, LONDON),
    )

    /** A daily series of [stand], from 2 October. */
    private fun daily(title: String = "Stand-up") = stand(title).copy(repeat = Repeat(frequency = "daily", rule = "FREQ=DAILY"))

    /** `-/events/open`'s answer: the event at [etag] and the form it opens on. */
    private fun opened(etag: String, draft: EventDraft = stand(), recurring: Boolean = false) = ok(
        """{"event": {"id": "e1", "calendar": "c1", "etag": "$etag", "recurring": $recurring, "components": $TREE},
            "draft": ${gson.toJson(draft)}}""",
    )

    /** `-/events/save`'s answer: the event as written at [etag], with [also] beside it. */
    private fun saved(etag: String, recurring: Boolean = false, also: String = "") = ok(
        """{"event": {"id": "e1", "calendar": "c1", "etag": "$etag", "recurring": $recurring, "components": []}$also}""",
    )

    private val changed = MockResponse().setResponseCode(412).setBody("""{"error": "changed"}""")

    /** The refusal of a save or copy the series' repeat cannot carry, in the server's own words. */
    private val unmovable = MockResponse().setResponseCode(400)
        .setBody("""{"error": "This series can't be moved that way.", "label": "errors.event_unmovable"}""")

    /** The last save's body, and the draft it sent. */
    private fun body(path: String = "-/events/save"): JsonObject = JsonParser.parseString(bodies[path]).asJsonObject

    private fun sent(path: String = "-/events/save"): EventDraft = gson.fromJson(body(path).get("draft"), EventDraft::class.java)

    /** The form fields of the last request to [path], decoded. */
    private fun fields(path: String): Map<String, String> = bodies[path]!!.split('&').associate { pair ->
        val parts = pair.split('=', limit = 2)
        parts[0] to java.net.URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
    }

    private fun show(vararg route: Pair<String, String>, viewer: Viewer = London): EventEditViewModel {
        val model = EventEditViewModel(context, repository, viewer, SavedStateHandle(mapOf(*route)))
        rule.setContent {
            EventEditScreen(
                onBack = { left = true },
                onOpen = { follow -> followed = follow },
                onDeleted = { deleted = true },
                onCreated = { created = true },
                viewModel = model,
            )
        }
        return model
    }

    private fun waitFor(text: String) =
        rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun string(id: Int) = context.getString(id)

    /**
     * Waits for [done], a flag rather than a node: reading the nodes is what
     * lets the main thread run the response the flag is waiting on.
     */
    private fun answered(done: () -> Boolean) = rule.waitUntil(5_000) {
        rule.onAllNodes(isRoot()).fetchSemanticsNodes()
        done()
    }

    /** Lets a second pass, the rest typing takes before it is saved. */
    private fun rest() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_100))
    }

    /** The title field, the first that takes text. */
    private fun title() = rule.onAllNodes(hasSetTextAction())[0]

    /** Saves [model] for [scope] once it asks which occurrences, and waits for the save to land. */
    private fun saved(model: EventEditViewModel, scope: Scope) {
        val before = asked.count { it == "-/events/save" }
        model.save()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(scope)
        answered { asked.count { it == "-/events/save" } > before && !model.uiState.value.isSaving }
    }

    // ---- opening ----

    @Test
    fun `an event that will not load shows why and Retry, never a form to save`() {
        respond("-/events/open", MockResponse().setResponseCode(500).setBody("""{"error": "down"}"""), opened("a"))
        show("event" to "e1")
        waitFor(string(MochiR.string.common_retry))
        assertEquals(0, rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText(string(R.string.calendars_create_submit)).fetchSemanticsNodes().size)
        rule.onNodeWithText(string(MochiR.string.common_retry)).performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Stand-up")).fetchSemanticsNodes().isNotEmpty() }
    }

    /**
     * An occurrence opens on the form the server gives for it: the editor
     * names the occurrence as the listing gave it, the reading or date it
     * gave, and the override for this and future occurrences governing it.
     */
    @Test
    fun `an occurrence opens on the form the server gives for it, named as the listing gave it`() {
        respond("-/events/open", opened("a", daily("Later"), recurring = true))
        val model = show(
            "event" to "e1",
            "occurrence" to utc("2026-10-08T10:00:00Z").toString(),
            "given" to "20261008T110000",
            "override" to utc("2026-10-05T10:00:00Z").toString(),
            "listed" to utc("2026-10-08T11:00:00Z").toString(),
        )
        waitFor("Later")
        val url = urls["-/events/open"]!!
        assertEquals(
            listOf("e1", utc("2026-10-08T10:00:00Z").toString(), "20261008T110000", LONDON, null, null),
            listOf("event", "occurrence", "given", "timezone", "copy", "form").map { url.queryParameter(it) },
        )
        assertEquals(
            JsonParser.parseString("""{"override": ${utc("2026-10-05T10:00:00Z")}, "start": ${utc("2026-10-08T11:00:00Z")}}"""),
            JsonParser.parseString(url.queryParameter("governing")),
        )
        val state = model.uiState.value
        assertEquals(utc("2026-10-02T10:00:00Z"), state.start)
        assertTrue(state.recurring)
        assertEquals(Frequency.DAILY, state.recurrence.frequency)
        assertEquals("FREQ=DAILY", state.recurrence.rule)
        assertFalse("THE POINT: the form as opened is no change", model.dirty(state))
    }

    // ---- saving ----

    @Test
    fun `an open event has no Save, and saves a change once typing rests, the whole of it`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b"))
        show("event" to "e1")
        waitFor("Stand-up")
        assertEquals(0, rule.onAllNodesWithText(string(MochiR.string.common_save)).fetchSemanticsNodes().size)
        title().performTextReplacement("Stand-up, moved")
        assertFalse(asked.contains("-/events/save"))
        rest()
        answered { asked.contains("-/events/save") }
        val body = body()
        assertEquals(
            listOf("e1", "a", "c1", "all", LONDON),
            listOf("event", "etag", "calendar", "scope", "timezone").map { body.get(it).asString },
        )
        assertFalse("no occurrence of an event that does not repeat", body.has("occurrence"))
        assertEquals(stand("Stand-up, moved"), sent())
    }

    @Test
    fun `the next save sends the etag the last came back with`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b"))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.save()
        answered { asked.count { it == "-/events/save" } == 1 && !model.uiState.value.isSaving }
        title().performTextReplacement("Stand-up, moved again")
        model.save()
        answered { asked.count { it == "-/events/save" } == 2 }
        assertEquals("b", body().get("etag").asString)
    }

    @Test
    fun `leaving saves what is pending, then goes`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b"))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.leave()
        answered { left }
        assertEquals(1, asked.count { it == "-/events/save" })
    }

    @Test
    fun `leaving with no title asks before the change is dropped`() {
        respond("-/events/open", opened("a"))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("")
        model.leave()
        waitFor(string(R.string.calendars_discard_title))
        assertFalse(left)
        rule.onNodeWithText(string(R.string.calendars_discard)).performClick()
        answered { left }
        assertFalse(asked.contains("-/events/save"))
    }

    @Test
    fun `a save over an event changed elsewhere is refused, and Reload reads it again`() {
        respond("-/events/open", opened("a"), opened("b", stand("Moved elsewhere")))
        respond("-/events/save", changed)
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.save()
        waitFor(string(R.string.calendars_event_changed))
        // One refused write and no second one over the change.
        assertEquals(1, asked.count { it == "-/events/save" })
        rule.onNodeWithText(string(R.string.calendars_reload)).performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Moved elsewhere")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, asked.count { it == "-/events/save" })
        assertEquals("b", model.uiState.value.etag)
    }

    @Test
    fun `a refused save keeps Reload on screen until it is answered`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", changed)
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.save()
        waitFor(string(R.string.calendars_reload))
        rule.mainClock.advanceTimeBy(30_000)
        rule.onNodeWithText(string(R.string.calendars_reload)).assertExists()
    }

    @Test
    fun `after a refused save, leaving asks before the change is dropped, and then goes`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", changed)
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.save()
        waitFor(string(R.string.calendars_event_changed))
        model.leave()
        waitFor(string(R.string.calendars_discard_title))
        assertFalse(left)
        rule.onNodeWithText(string(R.string.calendars_discard)).performClick()
        answered { left }
        assertEquals(1, asked.count { it == "-/events/save" })
    }

    @Test
    fun `a save leaving makes that is refused asks before the change is dropped`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", changed)
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.leave()
        waitFor(string(R.string.calendars_discard_title))
        assertFalse(left)
        rule.onNodeWithText(string(R.string.calendars_discard)).performClick()
        answered { left }
        assertEquals(1, asked.count { it == "-/events/save" })
    }

    @Test
    fun `after a refused save undone by hand, leaving goes at once`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", changed)
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        model.save()
        waitFor(string(R.string.calendars_event_changed))
        title().performTextReplacement("Stand-up")
        model.leave()
        answered { left }
        assertEquals(0, rule.onAllNodesWithText(string(R.string.calendars_discard_title)).fetchSemanticsNodes().size)
        assertEquals(1, asked.count { it == "-/events/save" })
    }

    @Test
    fun `a series saves nothing as it is typed, and asks which occurrences when the field is left`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/save", saved("b", recurring = true))
        val model = show("event" to "e1", "occurrence" to utc("2026-10-02T10:00:00Z").toString(), "listed" to utc("2026-10-02T10:00:00Z").toString())
        waitFor("Stand-up")
        title().performTextReplacement("Retro")
        rest()
        rule.waitForIdle()
        assertFalse(asked.contains("-/events/save"))
        assertEquals(null, model.uiState.value.prompt)
        assertEquals(0, rule.onAllNodesWithText(string(R.string.calendars_scope_save)).fetchSemanticsNodes().size)
        rule.onAllNodes(hasSetTextAction())[1].performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText(string(R.string.calendars_scope_save)).fetchSemanticsNodes().isNotEmpty()
        }
        model.scope(Scope.ALL)
        answered { asked.contains("-/events/save") }
        assertEquals("Retro", sent().title)
        assertEquals(listOf("all", utc("2026-10-02T10:00:00Z").toString()), listOf("scope", "occurrence").map { body().get(it).asString })
        assertEquals(null, followed)
    }

    /** The field named [label], enabled or not. */
    private fun field(label: Int) = rule.onNodeWithContentDescription(string(label))

    /** Waits for a save to be under way, and the form to be drawn as it is then. */
    private fun saving(model: EventEditViewModel) {
        answered { model.uiState.value.isSaving }
        rule.waitForIdle()
        assertTrue("the save is still under way", model.uiState.value.isSaving)
    }

    /** A disabled field loses the focus, and with it the phone's keyboard. */
    @Test
    fun `the field typed in keeps the focus through the save its rest makes, and what is typed meanwhile is saved next`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b").setBodyDelay(1, TimeUnit.SECONDS), saved("c"))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        field(R.string.calendars_event_title).performTextReplacement("Stand-up, moved")
        field(R.string.calendars_event_title).assertIsFocused()
        rest()
        saving(model)
        field(R.string.calendars_event_title).assertIsEnabled().assertIsFocused()
        field(R.string.calendars_event_title).performTextReplacement("Stand-up, moved again")
        answered { model.uiState.value.etag == "b" }
        rule.waitForIdle()
        field(R.string.calendars_event_title).assertIsFocused()
        rest()
        answered { model.uiState.value.etag == "c" }
        assertEquals("Stand-up, moved again", sent().title)
    }

    /** Opens a series, types its title and goes on to the location, which asks which occurrences the title is for. */
    private fun asking(): EventEditViewModel {
        val second = utc("2026-10-02T10:00:00Z").toString()
        respond("-/events/open", opened("a", daily(), recurring = true))
        val model = show("event" to "e1", "occurrence" to second, "listed" to second)
        waitFor("Stand-up")
        field(R.string.calendars_event_title).performTextReplacement("Retro")
        field(R.string.calendars_event_location).performClick()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        return model
    }

    @Test
    fun `the field gone on to keeps the focus through a series' save, which asks once`() {
        respond("-/events/save", saved("b", recurring = true).setBodyDelay(1, TimeUnit.SECONDS))
        val model = asking()
        model.scope(Scope.ONE)
        saving(model)
        field(R.string.calendars_event_location).assertIsEnabled().assertIsFocused()
        // Gone on again before the save lands, with nothing more typed.
        field(R.string.calendars_event_url).performClick()
        rule.waitForIdle()
        assertTrue("the save is still under way", model.uiState.value.isSaving)
        assertNull("THE POINT: what is being saved is not asked about again", model.uiState.value.prompt)
        answered { model.uiState.value.etag == "b" }
        rule.waitForIdle()
        field(R.string.calendars_event_url).assertIsFocused()
        assertNull(model.uiState.value.prompt)
    }

    /** What was typed meanwhile would be lost, as the editor reads the other event afresh. */
    @Test
    fun `nothing is typed while a save goes on as another event, and it asks once`() {
        val second = utc("2026-10-02T10:00:00Z")
        respond(
            "-/events/save",
            saved("b", recurring = true, also = """, "following": {"id": "e7", "calendar": "c1", "etag": "w1", "recurring": true}, "start": $second, "occurrence": $second""")
                .setBodyDelay(1, TimeUnit.SECONDS),
        )
        val model = asking()
        model.scope(Scope.FOLLOWING)
        saving(model)
        field(R.string.calendars_event_title).assertIsNotEnabled()
        field(R.string.calendars_event_location).assertIsNotEnabled()
        assertNull("THE POINT: the field losing the focus asks nothing", model.uiState.value.prompt)
        answered { followed != null }
        assertEquals("e7", followed?.event)
    }

    /** An occurrence before 1970, a negative instant, is an occurrence as any other: a save asks which occurrences and names it. */
    @Test
    fun `a series saves an occurrence before 1970 as any other, asking which occurrences`() {
        val before = utc("1969-12-15T09:00:00Z")
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/save", saved("b", recurring = true))
        val model = show("event" to "e1", "occurrence" to before.toString(), "listed" to before.toString())
        waitFor("Stand-up")
        title().performTextReplacement("Retro")
        saved(model, Scope.ALL)
        assertEquals(listOf("all", before.toString()), listOf("scope", "occurrence").map { body().get(it).asString })
    }

    /**
     * An event opened as one-time names no occurrence. Once a save makes it
     * repeat, it is open on the series' first occurrence, where the save
     * answered it is: the next save asks which occurrences it is for and
     * names that one, never none, which the server would read from 1970.
     */
    @Test
    fun `an event a save made repeat asks which occurrences next, naming its first`() {
        val first = utc("2026-10-02T09:00:00Z")
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b", recurring = true, also = """, "start": $first, "occurrence": $first"""))
        val model = show("event" to "e1", "listed" to first.toString())
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, daily")
        model.save()
        answered { asked.count { it == "-/events/save" } == 1 && !model.uiState.value.isSaving }
        assertFalse(body().has("occurrence"))
        title().performTextReplacement("Retro")
        saved(model, Scope.ALL)
        assertEquals(listOf("all", first.toString()), listOf("scope", "occurrence").map { body().get(it).asString })
    }

    /**
     * "This event" on an occurrence an override for this and future
     * occurrences governs names the occurrence, what the listing gave it and
     * the override, for the server to write the occurrence from that override.
     */
    @Test
    fun `this event names the occurrence, what the listing gave it and the override governing it`() {
        respond("-/events/open", opened("a", daily("Later"), recurring = true))
        respond("-/events/save", saved("b", recurring = true))
        val model = show(
            "event" to "e1",
            "occurrence" to utc("2026-10-08T10:00:00Z").toString(),
            "given" to "20261008T110000",
            "override" to utc("2026-10-05T10:00:00Z").toString(),
            "listed" to utc("2026-10-08T11:00:00Z").toString(),
        )
        waitFor("Later")
        title().performTextReplacement("Later, again")
        saved(model, Scope.ONE)
        val body = body()
        assertEquals(
            listOf("one", utc("2026-10-08T10:00:00Z").toString(), "20261008T110000"),
            listOf("scope", "occurrence", "given").map { body.get(it).asString },
        )
        assertEquals(
            JsonParser.parseString("""{"override": ${utc("2026-10-05T10:00:00Z")}, "start": ${utc("2026-10-08T11:00:00Z")}}"""),
            body.get("governing"),
        )
        assertEquals("Later, again", sent().title)
    }

    /**
     * "This and following" makes the series from the occurrence on an event
     * of its own, which the editor goes on as, at the occurrence the server
     * answered.
     */
    @Test
    fun `this and following goes on as the event the server made, at the occurrence it answered`() {
        val fifth = utc("2026-10-05T10:00:00Z")
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond(
            "-/events/save",
            saved("b", recurring = true, also = """, "following": {"id": "e7", "calendar": "c1", "etag": "w1", "recurring": true}, "start": ${fifth + 3_600}, "occurrence": ${fifth + 3_600}"""),
        )
        val model = show("event" to "e1", "occurrence" to "$fifth", "listed" to "$fifth")
        waitFor("Stand-up")
        model.start(java.time.LocalDateTime.of(2026, 10, 2, 12, 0))
        saved(model, Scope.FOLLOWING)
        assertEquals("following", body().get("scope").asString)
        answered { followed != null }
        assertEquals(Follow("e7", fifth + 3_600, fifth + 3_600, null), followed)
    }

    /** One occurrence taken to another calendar is an event of its own there, which the editor goes on as. */
    @Test
    fun `this event saved to another calendar goes on as the event it became`() {
        val fifth = utc("2026-10-05T10:00:00Z")
        respond("-/calendars", ok("""{"calendars": [{"id": "c1", "name": "Home", "default": true}, {"id": "c2", "name": "Work"}]}"""))
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond(
            "-/events/save",
            ok("""{"event": {"id": "e9", "calendar": "c2", "etag": "x1", "recurring": false, "components": []}, "start": $fifth, "occurrence": $fifth}"""),
        )
        val model = show("event" to "e1", "occurrence" to "$fifth", "listed" to "$fifth")
        waitFor("Stand-up")
        model.calendar("c2")
        saved(model, Scope.ONE)
        assertEquals(listOf("one", "c2"), listOf("scope", "calendar").map { body().get(it).asString })
        answered { followed != null }
        assertEquals("THE POINT: the event it became, at its start", Follow("e9", fifth), followed)
    }

    /**
     * The form goes on as the server says the save left it: the rule with
     * the weekdays the move took, at the time the series now has. A field
     * typed into while the save was made keeps what was typed, and is a
     * change still.
     */
    @Test
    fun `a save goes on as the form the server answered, keeping what was typed meanwhile`() {
        val next = stand("Stand-up, moved").copy(
            startTime = 720,
            finishTime = 780,
            repeat = Repeat(frequency = "weekly", weekdays = listOf(5), rule = "FREQ=WEEKLY;BYDAY=FR"),
        )
        respond("-/events/open", opened("a", stand().copy(repeat = Repeat(frequency = "weekly", weekdays = listOf(4), rule = "FREQ=WEEKLY;BYDAY=TH")), recurring = true))
        respond("-/events/save", saved("b", recurring = true, also = """, "draft": ${gson.toJson(next)}""").setBodyDelay(1, TimeUnit.SECONDS))
        // Opened on no occurrence, the series saves whole without asking.
        val model = show("event" to "e1")
        waitFor("Stand-up")
        // Typed from the model, so no field holds the focus whose leaving would save again.
        model.title("Stand-up, moved")
        model.save()
        rule.waitUntil(5_000) { model.uiState.value.isSaving }
        model.location("Room 2")
        answered { !model.uiState.value.isSaving && model.uiState.value.etag == "b" }
        val state = model.uiState.value
        assertEquals("THE POINT: at the time the save left it", utc("2026-10-02T11:00:00Z"), state.start)
        assertEquals("FREQ=WEEKLY;BYDAY=FR", state.recurrence.rule)
        assertEquals(setOf(5), state.recurrence.days)
        assertEquals("what was typed meanwhile stays", "Room 2", state.location)
        assertEquals(next.copy(location = ""), state.base)
        assertTrue("and is a change still", model.dirty(state))
    }

    /**
     * A save that moves the occurrence open leaves the editor on it as the
     * listing then gives it, which the next save names, governed by the
     * override the server answered, with nothing the listing gave before.
     */
    @Test
    fun `a save that moves the occurrence goes on at the occurrence the server answered`() {
        val eighth = utc("2026-10-08T10:00:00Z")
        respond("-/events/open", opened("a", daily("Later"), recurring = true))
        respond(
            "-/events/save",
            saved("b", recurring = true, also = """, "start": ${eighth + 7_200}, "occurrence": ${eighth + 3_600}, "override": ${eighth - 3 * 86_400 + 3_600}"""),
            saved("c", recurring = true),
        )
        val model = show(
            "event" to "e1",
            "occurrence" to "$eighth",
            "given" to "20261008T110000",
            "override" to "${eighth - 3 * 86_400}",
            "listed" to "${eighth + 3_600}",
        )
        waitFor("Later")
        model.start(java.time.LocalDateTime.of(2026, 10, 2, 12, 0))
        saved(model, Scope.ALL)
        assertEquals(eighth + 3_600, model.uiState.value.occurrence)
        title().performTextReplacement("Renamed")
        saved(model, Scope.ALL)
        val body = body()
        assertEquals("c", model.uiState.value.etag)
        assertEquals((eighth + 3_600).toString(), body.get("occurrence").asString)
        assertFalse("THE POINT: what the listing gave before goes", body.has("given"))
        assertEquals(
            JsonParser.parseString("""{"override": ${eighth - 3 * 86_400 + 3_600}, "start": ${eighth + 7_200}}"""),
            body.get("governing"),
        )
    }

    @Test
    fun `a series saved not to repeat is saved again as one event once typing rests`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/save", saved("b", recurring = false), saved("c", recurring = false))
        val model = show("event" to "e1", "occurrence" to utc("2026-10-02T10:00:00Z").toString())
        waitFor("Stand-up")
        model.repeat(Frequency.NEVER)
        saved(model, Scope.ALL)
        assertFalse(model.uiState.value.recurring)
        title().performTextReplacement("Once")
        rest()
        answered { asked.count { it == "-/events/save" } == 2 }
        assertEquals("all", body().get("scope").asString)
        assertFalse(body().has("occurrence"))
    }

    /** A save the series' repeat cannot carry writes nothing; the server says why, and the editor stays open on what was typed. */
    @Test
    fun `a save the series' repeat cannot carry says the server's own message, and the editor stays open`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/save", unmovable)
        val model = show("event" to "e1", "occurrence" to utc("2026-10-02T10:00:00Z").toString())
        waitFor("Stand-up")
        model.start(java.time.LocalDateTime.of(2026, 10, 3, 0, 30))
        saved(model, Scope.ALL)
        waitFor("This series can't be moved that way.")
        assertFalse(left)
        assertEquals("the form as typed", utc("2026-10-02T23:30:00Z"), model.uiState.value.start)
        assertEquals(0, rule.onAllNodesWithText(string(R.string.calendars_discard_title)).fetchSemanticsNodes().size)
    }

    @Test
    fun `a save refused as the editor is left offers to drop the change`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/save", unmovable)
        val model = show("event" to "e1", "occurrence" to utc("2026-10-02T10:00:00Z").toString())
        waitFor("Stand-up")
        model.start(java.time.LocalDateTime.of(2026, 10, 3, 0, 30))
        model.leave()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ALL)
        waitFor(string(R.string.calendars_discard_title))
        assertFalse(left)
        rule.onNodeWithText(string(R.string.calendars_discard)).performClick()
        answered { left }
    }

    // ---- deleting ----

    @Test
    fun `a delete of an event changed elsewhere is refused`() {
        respond("-/events/open", opened("a"))
        respond("-/events/delete", changed)
        show("event" to "e1")
        waitFor("Stand-up")
        rule.onNodeWithContentDescription(string(R.string.calendars_delete)).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText(string(R.string.calendars_scope_delete)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(hasText(string(R.string.calendars_delete)) and hasClickAction()).performClick()
        waitFor(string(R.string.calendars_event_changed))
        assertFalse(deleted)
        assertEquals(mapOf("event" to "e1", "etag" to "a"), fields("-/events/delete"))
    }

    /**
     * "This event" deleted names the occurrence and what the listing gave
     * it; Undo writes the series back as it was read over the copy the
     * server answered.
     */
    @Test
    fun `this event deleted names its occurrence, and Undo writes the series back over what the server left`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/delete", saved("d", recurring = true))
        respond("-/events/update", saved("e", recurring = true))
        val model = show("event" to "e1", "occurrence" to utc("2026-10-05T10:00:00Z").toString(), "given" to "20261005T110000")
        waitFor("Stand-up")
        model.confirm()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ONE)
        answered { deleted }
        assertEquals(
            mapOf(
                "event" to "e1", "etag" to "a", "scope" to "one", "occurrence" to utc("2026-10-05T10:00:00Z").toString(),
                "given" to "20261005T110000", "timezone" to LONDON,
            ),
            fields("-/events/delete"),
        )
        val back = repository.restoring()!!
        runBlocking { back() }
        val written = body("-/events/update")
        assertEquals("THE POINT: over the series the server left", "d", written.get("etag").asString)
        assertEquals(JsonParser.parseString(TREE), written.get("components"))
    }

    @Test
    fun `an event deleted whole is made again on Undo`() {
        respond("-/events/open", opened("a"))
        respond("-/events/delete", ok("{}"))
        respond("-/events/create", saved("f"))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        model.confirm()
        model.delete()
        answered { deleted }
        assertEquals(mapOf("event" to "e1", "etag" to "a"), fields("-/events/delete"))
        runBlocking { repository.restoring()!!() }
        val made = body("-/events/create")
        assertEquals("c1", made.get("calendar").asString)
        assertEquals(JsonParser.parseString(TREE), made.get("components"))
    }

    /** This and following from the first occurrence leaves nothing of the series, which the server answers with none: Undo makes it again. */
    @Test
    fun `this and following deleted from the first occurrence makes the series again on Undo`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/delete", ok("{}"))
        respond("-/events/create", saved("g", recurring = true))
        val model = show("event" to "e1", "occurrence" to utc("2026-10-02T10:00:00Z").toString())
        waitFor("Stand-up")
        model.confirm()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.FOLLOWING)
        answered { deleted }
        assertEquals("following", fields("-/events/delete")["scope"])
        runBlocking { repository.restoring()!!() }
        assertEquals(JsonParser.parseString(TREE), body("-/events/create").get("components"))
        assertFalse(asked.contains("-/events/update"))
    }

    /** "All events" of a series deletes the event whole, naming no occurrence, as the web's does. */
    @Test
    fun `all events deleted names no occurrence`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        respond("-/events/delete", ok("{}"))
        val model = show("event" to "e1", "occurrence" to utc("2026-10-05T10:00:00Z").toString())
        waitFor("Stand-up")
        model.confirm()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ALL)
        answered { deleted }
        assertEquals(mapOf("event" to "e1", "etag" to "a"), fields("-/events/delete"))
    }

    // ---- creating ----

    @Test
    fun `Create makes the new event, saving nothing before it, and the editor goes back to the calendar`() {
        respond("-/events/save", saved("a"))
        show()
        rule.waitUntil(5_000) { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        title().performTextReplacement("Lunch")
        rest()
        assertFalse(asked.contains("-/events/save"))
        rule.onNodeWithText(string(R.string.calendars_create_submit)).performScrollTo().performClick()
        answered { created }
        assertEquals(null, followed)
        val body = body()
        assertFalse("THE POINT: no event, so the server makes one", body.has("event"))
        assertEquals(listOf("c1", LONDON), listOf("calendar", "timezone").map { body.get(it).asString })
        assertEquals("Lunch", sent().title)
    }

    // ---- tentative ----

    /** The switch after the "Tentative" label, on the row it shares with All day. */
    private fun tentative(): SemanticsNodeInteraction {
        val label = rule.onNodeWithText(string(R.string.calendars_status_tentative)).performScrollTo()
        val bounds = label.fetchSemanticsNode().boundsInRoot
        val switches = rule.onAllNodes(isToggleable())
        val index = switches.fetchSemanticsNodes().indexOfFirst {
            bounds.center.y in it.boundsInRoot.top..it.boundsInRoot.bottom && it.boundsInRoot.left >= bounds.right
        }
        return switches[index].performScrollTo()
    }

    @Test
    fun `tentative shares the all-day row, after all day`() {
        respond("-/events/open", opened("a"))
        show("event" to "e1")
        waitFor("Stand-up")
        val allday = rule.onNodeWithText(string(R.string.calendars_event_allday)).performScrollTo()
            .fetchSemanticsNode().boundsInRoot
        val tentative = rule.onNodeWithText(string(R.string.calendars_status_tentative))
            .fetchSemanticsNode().boundsInRoot
        assertTrue("$allday $tentative", tentative.center.y in allday.top..allday.bottom)
        assertTrue("$allday $tentative", tentative.left > allday.right)
        assertEquals("$allday $tentative", allday.height, tentative.height, 0.5f)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h800dp")
    fun `a row too narrow for both switches puts tentative on a line of its own, unbroken`() {
        respond("-/events/open", opened("a"))
        show("event" to "e1")
        waitFor("Stand-up")
        val allday = rule.onNodeWithText(string(R.string.calendars_event_allday)).performScrollTo()
            .fetchSemanticsNode().boundsInRoot
        val tentative = rule.onNodeWithText(string(R.string.calendars_status_tentative)).performScrollTo()
            .fetchSemanticsNode().boundsInRoot
        assertTrue("$allday $tentative", tentative.top >= allday.bottom)
        assertEquals("$allday $tentative", allday.height, tentative.height, 0.5f)
    }

    @Test
    fun `the tentative switch marks an event tentative`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b"))
        show("event" to "e1")
        waitFor("Stand-up")
        tentative().assertIsOff().performClick()
        rest()
        answered { bodies.containsKey("-/events/save") }
        assertTrue(sent().tentative)
    }

    @Test
    fun `a tentative event opens with its switch on, and turning it off saves it not tentative`() {
        respond("-/events/open", opened("a", stand().copy(tentative = true)))
        respond("-/events/save", saved("b"))
        show("event" to "e1")
        waitFor("Stand-up")
        tentative().assertIsOn().performClick()
        rest()
        answered { bodies.containsKey("-/events/save") }
        assertFalse(sent().tentative)
    }

    // ---- copying ----

    @Test
    fun `Copy on an open event opens the copy the server gives as a new event, made only by Create`() {
        respond("-/events/open", opened("a", stand().copy(tentative = true)), opened("a", stand("Stand-up, copied").copy(tentative = true)))
        respond("-/events/save", saved("c"))
        show("event" to "e1")
        waitFor("Stand-up")
        rule.onNodeWithContentDescription(string(R.string.calendars_event_copy)).performClick()
        waitFor(string(R.string.calendars_create_submit))
        rule.onNodeWithText(string(R.string.calendars_event_new)).assertExists()
        val asking = opens.last()
        assertEquals(listOf("e1", "all", null), listOf("event", "copy", "occurrence").map { asking.queryParameter(it) })
        rest()
        assertFalse(asked.contains("-/events/save"))
        rule.onNodeWithText(string(R.string.calendars_create_submit)).performScrollTo().performClick()
        answered { created }
        assertEquals(null, followed)
        assertFalse("a new event of its own", body().has("event"))
        assertEquals(stand("Stand-up, copied").copy(tentative = true), sent())
    }

    /**
     * A copy of an occurrence an override for this and future occurrences
     * governs names that override, so the server copies it as it shows.
     */
    @Test
    fun `a copy of a governed occurrence names the override governing it`() {
        respond("-/events/open", opened("a", daily("Later"), recurring = true))
        val model = show(
            "event" to "e1",
            "occurrence" to utc("2026-10-08T10:00:00Z").toString(),
            "override" to utc("2026-10-05T10:00:00Z").toString(),
            "listed" to utc("2026-10-08T11:00:00Z").toString(),
        )
        waitFor("Later")
        model.copy()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ONE)
        answered { model.uiState.value.event == null && !model.uiState.value.isLoading }
        val one = opens.last()
        assertEquals("one", one.queryParameter("copy"))
        assertEquals(
            JsonParser.parseString("""{"override": ${utc("2026-10-05T10:00:00Z")}, "start": ${utc("2026-10-08T11:00:00Z")}}"""),
            JsonParser.parseString(one.queryParameter("governing")),
        )
    }

    @Test
    fun `a copy names the scope it is of, and the occurrence open`() {
        respond("-/events/open", opened("a", daily(), recurring = true))
        val model = show("event" to "e1", "occurrence" to utc("2026-10-05T10:00:00Z").toString(), "given" to "20261005T110000")
        waitFor("Stand-up")
        model.copy()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ONE)
        answered { model.uiState.value.event == null && !model.uiState.value.isLoading }
        val one = opens.last()
        assertEquals(
            listOf("one", utc("2026-10-05T10:00:00Z").toString(), "20261005T110000", null),
            listOf("copy", "occurrence", "given", "governing").map { one.queryParameter(it) },
        )
        val again = EventEditViewModel(
            context,
            repository,
            London,
            SavedStateHandle(mapOf("event" to "e1", "occurrence" to utc("2026-10-05T10:00:00Z").toString())),
        )
        answered { again.uiState.value.title == "Stand-up" }
        again.copy()
        rule.waitUntil(5_000) { again.uiState.value.prompt != null }
        val before = opens.size
        again.scope(Scope.ALL)
        answered { opens.size > before && again.uiState.value.event == null }
        assertEquals(
            listOf("all", utc("2026-10-05T10:00:00Z").toString(), null),
            listOf("copy", "occurrence", "given").map { opens.last().queryParameter(it) },
        )
    }

    @Test
    fun `a copy carries a change not yet saved, and leaving asks before it is lost`() {
        respond("-/events/open", opened("a"))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        title().performTextReplacement("Stand-up, moved")
        rule.onNodeWithContentDescription(string(R.string.calendars_event_copy)).performClick()
        waitFor(string(R.string.calendars_create_submit))
        assertEquals("Stand-up, moved", model.uiState.value.title)
        assertTrue(model.dirty(model.uiState.value))
        rest()
        assertFalse(asked.contains("-/events/save"))
        rule.onNodeWithContentDescription(string(MochiR.string.common_back)).performClick()
        waitFor(string(R.string.calendars_discard_title))
        assertFalse(left)
    }

    /**
     * A copy of the whole series with a change not yet saved sends the form
     * for the server to move back to the series' start, as saving it would,
     * and opens on what it answers; leaving asks against the series as
     * stored.
     */
    @Test
    fun `a copy of all events with a change not yet saved is the form the server moves back to the series' start`() {
        respond(
            "-/events/open",
            opened("a", daily(), recurring = true),
            opened("a", daily()),
            opened("a", daily("Retro").copy(start = "2026-10-01", finish = "2026-10-01")),
        )
        val model = show("event" to "e1", "occurrence" to utc("2026-10-05T10:00:00Z").toString())
        waitFor("Stand-up")
        title().performTextReplacement("Retro")
        model.copy()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ALL)
        answered { model.uiState.value.event == null && model.uiState.value.title == "Retro" }
        // Posted, the form being too long for an address, as the web posts it.
        val posted = fields("-/events/open")
        val sent = gson.fromJson(posted["form"], EventDraft::class.java)
        assertEquals("THE POINT: the form as typed goes to be moved", "Retro", sent.title)
        assertEquals(
            listOf("e1", "all", utc("2026-10-05T10:00:00Z").toString(), LONDON),
            listOf("event", "copy", "occurrence", "timezone").map { posted[it] },
        )
        assertEquals("on the day the server answered", utc("2026-10-01T10:00:00Z"), model.uiState.value.start)
        assertTrue(model.dirty(model.uiState.value))
    }

    @Test
    fun `a copy refused as one the series' repeat cannot carry says so, and none opens`() {
        respond("-/events/open", opened("a", daily(), recurring = true), opened("a", daily()), unmovable)
        val model = show("event" to "e1", "occurrence" to utc("2026-10-05T10:00:00Z").toString())
        waitFor("Stand-up")
        model.start(java.time.LocalDateTime.of(2026, 10, 3, 0, 30))
        model.copy()
        rule.waitUntil(5_000) { model.uiState.value.prompt != null }
        model.scope(Scope.ALL)
        waitFor("This series can't be moved that way.")
        assertEquals("e1", model.uiState.value.event)
    }

    @Test
    fun `an untouched copy is left without asking, making nothing`() {
        respond("-/events/open", opened("a"))
        show("event" to "e1")
        waitFor("Stand-up")
        rule.onNodeWithContentDescription(string(R.string.calendars_event_copy)).performClick()
        waitFor(string(R.string.calendars_create_submit))
        rule.onNodeWithContentDescription(string(MochiR.string.common_back)).performClick()
        rule.waitForIdle()
        assertTrue(left)
        assertEquals(0, rule.onAllNodesWithText(string(R.string.calendars_discard_title)).fetchSemanticsNodes().size)
        assertFalse(asked.contains("-/events/save"))
    }

    // ---- new events from the grid ----

    @Test
    fun `a span marked out on the grid opens as the new event's start and end`() {
        val start = java.time.ZonedDateTime.of(2026, 10, 6, 10, 0, 0, 0, java.time.ZoneId.of(LONDON)).toEpochSecond()
        val model = EventEditViewModel(
            context,
            repository,
            London,
            SavedStateHandle(mapOf("start" to "$start", "finish" to "${start + 7_200}", "allday" to "0")),
        )
        val deadline = System.currentTimeMillis() + 5_000
        while (model.uiState.value.isLoading) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
        assertEquals(start, model.uiState.value.start)
        assertEquals(start + 7_200, model.uiState.value.finish)
    }

    @Test
    fun `a run of days picked on the grid opens all day across them, with its times beneath`() {
        val london = java.time.ZoneId.of(LONDON)
        val tuesday = java.time.LocalDate.of(2026, 10, 6)
        val start = tuesday.atTime(8, 0).atZone(london).toEpochSecond()
        val finish = tuesday.plusDays(2).atTime(9, 0).atZone(london).toEpochSecond()
        val model = EventEditViewModel(
            context,
            repository,
            London,
            SavedStateHandle(mapOf("start" to "$start", "finish" to "$finish", "allday" to "1")),
        )
        val deadline = System.currentTimeMillis() + 5_000
        while (model.uiState.value.isLoading) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
        val opened = model.uiState.value
        assertEquals(true, opened.allday)
        // An all-day form holds its first day's UTC midnight, and the day after its last.
        assertEquals(tuesday.atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond(), opened.start)
        assertEquals(tuesday.plusDays(3).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond(), opened.finish)
        model.allday(false)
        assertEquals(start, model.uiState.value.start)
        assertEquals(finish, model.uiState.value.finish)
    }

    @Test
    fun `an all-day event turned off comes back at the working hours and length the preferences give, on its days`() {
        respond("-/preferences/get", ok("""{"preferences": {"hours": {"start": 9, "finish": 17}, "duration": 30}}"""))
        respond("-/events/open", opened("a", stand("Trip").copy(allday = true, start = "2026-10-06", finish = "2026-10-08", startTime = 0, finishTime = 0)))
        val model = EventEditViewModel(context, repository, London, SavedStateHandle(mapOf("event" to "e1")))
        val deadline = System.currentTimeMillis() + 5_000
        while (model.uiState.value.isLoading) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
        assertTrue(model.uiState.value.allday)
        model.allday(false)
        val london = java.time.ZoneId.of(LONDON)
        val tuesday = java.time.LocalDate.of(2026, 10, 6)
        assertEquals(tuesday.atTime(9, 0).atZone(london).toEpochSecond(), model.uiState.value.start)
        assertEquals(tuesday.plusDays(2).atTime(9, 30).atZone(london).toEpochSecond(), model.uiState.value.finish)
    }

    @Test
    fun `copy and delete wait while a save runs`() {
        respond("-/events/open", opened("a"))
        respond("-/events/save", saved("b").setBodyDelay(3, TimeUnit.SECONDS))
        val model = show("event" to "e1")
        waitFor("Stand-up")
        val copy = rule.onNodeWithContentDescription(string(R.string.calendars_event_copy))
        val delete = rule.onNodeWithContentDescription(string(R.string.calendars_delete))
        copy.assertIsEnabled()
        delete.assertIsEnabled()
        title().performTextReplacement("Stand-up, moved")
        model.save()
        rule.waitForIdle()
        copy.assertIsNotEnabled()
        delete.assertIsNotEnabled()
    }

    // ---- sharing ----

    /**
     * What the system share sheet opened for, once it opens; the launch of
     * the test's own host activity is passed over.
     */
    private fun sheet(): Intent {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            val started = shadowOf(context).nextStartedActivity
            if (started == null) {
                Thread.sleep(10)
            } else if (started.action == Intent.ACTION_CHOOSER) {
                return IntentCompat.getParcelableExtra(started, Intent.EXTRA_INTENT, Intent::class.java)!!
            }
        }
        throw AssertionError("the share sheet did not open")
    }

    @Test
    fun `an event in a calendar of the user's own is shared by its name, time, place and description, and its address`() {
        respond(
            "-/events/open",
            opened("a", stand().copy(location = "Room 4", description = "Bring notes.", original = "Bring notes.", url = "https://meet.example/s")),
        )
        val model = show("event" to "e1")
        waitFor("Stand-up")
        rule.onNodeWithContentDescription(string(MochiR.string.share_title)).performClick()
        val send = sheet()
        val time = eventWhen(model.uiState.value, London.zone(), Format(UserPreferences()))
        // Each field a paragraph of its own: a feed's post joins lines a single newline parts.
        val words = "Stand-up\n\n$time\n\nRoom 4\n\nBring notes."
        assertEquals("$words\n\nhttps://meet.example/s", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Stand-up", send.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals(words, send.getStringExtra(EXTRA_WORDS))
        assertEquals("https://meet.example/s", send.getStringExtra(EXTRA_ADDRESS))
    }

    /** A weekly stand-up on Fridays at 10:00 in London, to 18 December. */
    private val weekly = EditorUiState(
        title = "Stand-up",
        start = java.time.ZonedDateTime.of(2026, 10, 2, 10, 0, 0, 0, java.time.ZoneId.of("Europe/London")).toEpochSecond(),
        finish = java.time.ZonedDateTime.of(2026, 10, 2, 11, 0, 0, 0, java.time.ZoneId.of("Europe/London")).toEpochSecond(),
        recurrence = Recurrence(Frequency.WEEKLY, days = setOf(5), ending = Ending.UNTIL, until = java.time.LocalDate.of(2026, 12, 18)),
    )

    private fun shared(state: EditorUiState): String =
        eventShare(state, "Europe/London", RuntimeEnvironment.getApplication().resources, java.util.Locale.UK, Format(UserPreferences())).text

    @Test
    fun `a series is shared with how it repeats, after when the occurrence shared is`() {
        val format = Format(UserPreferences())
        val time = eventWhen(weekly, "Europe/London", format)
        val until = format.formatDate(java.time.LocalDate.of(2026, 12, 18).atTime(12, 0).toEpochSecond(java.time.ZoneOffset.UTC), "UTC")
        assertEquals("Stand-up\n\n$time\n\nEvery week, on Friday, until $until", shared(weekly))
        assertEquals("Stand-up\n\n$time", shared(weekly.copy(recurrence = Recurrence())))
    }

    private fun address(url: String): String =
        eventShare(weekly.copy(url = url), "Europe/London", RuntimeEnvironment.getApplication().resources, java.util.Locale.UK, Format(UserPreferences())).url

    // The URL field is free text, or written by an import or a CalDAV
    // device: the web gives an address only for one web address.
    @Test
    fun `only one web address is shared as the event's address`() {
        assertEquals("https://meet.example/s", address("  https://meet.example/s "))
        assertEquals("http://meet.example/s", address("http://meet.example/s"))
        assertEquals("THE POINT", listOf("", "", "", ""), listOf("javascript:alert(1)", "file:///sdcard/a", "https://meet.example/s\nsecond line", "Room 4").map(::address))
    }

    @Test
    fun `a series whose rule no summary can say is shared as one that repeats`() {
        val time = eventWhen(weekly, "Europe/London", Format(UserPreferences()))
        val unsaid = weekly.copy(recurrence = recurrence("FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1", "Europe/London"))
        assertEquals("Stand-up\n\n$time\n\n" + string(R.string.calendars_event_recurring), shared(unsaid))
    }

    @Test
    fun `an event is said by its day, or its days, and for a timed one its clock and zone`() {
        val format = Format(UserPreferences())
        val start = java.time.ZonedDateTime.of(2026, 10, 2, 10, 0, 0, 0, java.time.ZoneId.of("Europe/London")).toEpochSecond()
        val timed = EditorUiState(start = start, finish = start + 3_600)
        assertEquals(format.formatTimeRange(start, start + 3_600, "Europe/London", "Europe/London") + " (Europe/London)", eventWhen(timed, "Europe/London", format))
        // A flight across zones names both.
        val flight = timed.copy(zone = Zone(start = "Europe/London", finish = "America/New_York"))
        assertTrue(eventWhen(flight, "Europe/Paris", format).endsWith("(" + format.formatRange("Europe/London", "America/New York") + ")"))
        val day = java.time.LocalDate.of(2026, 10, 2)
        val midnight = day.atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()
        val one = EditorUiState(allday = true, start = midnight, finish = midnight + 86_400)
        assertEquals(format.formatLongDate(midnight, "UTC"), eventWhen(one, "Europe/London", format))
        val three = one.copy(finish = midnight + 3 * 86_400)
        assertEquals(format.formatDayRange(day, day.plusDays(2)), eventWhen(three, "Europe/London", format))
    }

    @Test
    fun `an event in a subscribed calendar is not shared`() {
        respond("-/calendars", ok("""{"calendars": [{"id": "c1", "name": "Holidays", "kind": "subscription", "readonly": true}]}"""))
        respond("-/events/open", opened("a"))
        show("event" to "e1")
        waitFor("Stand-up")
        rule.onNodeWithContentDescription(string(R.string.calendars_event_copy)).assertExists()
        assertEquals(0, rule.onAllNodesWithContentDescription(string(MochiR.string.share_title)).fetchSemanticsNodes().size)
        assertNull(followed)
    }
}

/** A viewer in London whose week starts on Monday, on a test server. */
object London : Viewer {
    override fun zone(): String = "Europe/London"

    override fun week(): Int = 1

    override suspend fun server(): String = "https://example.org"
}
