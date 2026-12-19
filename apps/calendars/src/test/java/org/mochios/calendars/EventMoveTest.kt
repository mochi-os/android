// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import android.os.Looper
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.android.files.FileStore
import org.mochios.calendars.api.CalendarsApi
import org.mochios.calendars.api.MenuApi
import org.mochios.calendars.model.Instance
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.storage.VisibilityStore
import org.mochios.calendars.ui.calendar.CalendarEvent
import org.mochios.calendars.ui.calendar.CalendarViewModel
import org.mochios.calendars.ui.calendar.Moved
import org.mochios.calendars.ui.editor.Scope
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A drag on the calendar against a server, as the web's move hook makes it:
 * the drop goes to `-/events/move` as the web's grid describes it, with the
 * occurrence as the listing gave it, over the event as read, and the server
 * works out what it makes of the event. The occurrence dragged is drawn where
 * it was dropped until a listing after the answer holds it; the rest of a
 * series moves when the range is read again. Undo writes the event back as
 * it was read, and takes away what the move made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EventMoveTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: CalendarsRepository
    private val asked = ConcurrentLinkedQueue<RecordedRequest>()
    private val london = ZoneId.of("Europe/London")

    /** 2026-10-05 10:00 in London, a Monday. */
    private val start = LocalDate.of(2026, 10, 5).atTime(10, 0).atZone(london).toEpochSecond()

    /** The stored event's version: a move must name it, as the server's etags do. */
    @Volatile private var version = 1

    /** Whether the stand-up repeats weekly. */
    @Volatile private var weekly = false

    /** Holds the stored event's read until released, or with [lost], refuses it. */
    @Volatile private var reading: CountDownLatch? = null
    @Volatile private var lost = false

    /** How the next moves are answered, in turn, the last repeating; a written move by default. */
    private val answers = ConcurrentLinkedQueue<() -> MockResponse>()

    /** Whether the range can be read. */
    @Volatile private var failing = false

    @Before
    fun begin() {
        VisibilityStore.hidden(context, emptySet())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.add(request)
                val path = request.path.orEmpty().substringAfter("/calendars/").substringBefore("?")
                return when (path) {
                    "-/calendars" -> ok("""{"calendars": [{"id": "c1", "name": "Home", "default": true}]}""")
                    "-/preferences/get" -> ok("""{"preferences": {}}""")
                    "-/events/bounds" -> ok("""{"first": 0, "last": 0, "endless": false}""")
                    "-/events/get" -> {
                        reading?.await(10, TimeUnit.SECONDS)
                        if (lost) MockResponse().setResponseCode(500).setBody("""{"error": "down"}""") else ok(stored())
                    }
                    "-/events/move" -> {
                        val answer = if (answers.size > 1) answers.poll()!! else answers.peek()
                        answer?.invoke() ?: written()
                    }
                    "-/events/update" -> {
                        version++
                        ok(stored())
                    }
                    "-/events/delete" -> ok("{}")
                    "-/events" -> if (failing) {
                        MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
                    } else {
                        ok(
                            """{"instances": [{"event": "e1", "calendar": "c1", "summary": "Stand-up",
                                "start": $start, "finish": ${start + 3_600}, "recurring": $weekly}], "truncated": false}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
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
    }

    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun end() {
        scopes.forEach { it.cancel() }
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    /** The stored event, with a tree the phone never reads, only hands back. */
    private fun stored() =
        """{"event": {"id": "e1", "calendar": "c1", "etag": "v$version", "recurring": $weekly, "components": [
            {"name": "VEVENT", "properties": [{"name": "SUMMARY", "params": {}, "value": "Stand-up"}], "components": []}
        ]}}"""

    /** A move written, the event at its next version, with [also] beside it. */
    private fun written(also: String = ""): MockResponse {
        version++
        return ok("""{"event": {"id": "e1", "calendar": "c1", "etag": "v$version", "recurring": $weekly, "components": []}$also}""")
    }

    /** Runs the main thread until [done], the server answering on its own. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Runs the main thread for [millis], for a reply that leaves nothing changed to wait on. */
    private fun settle(millis: Long = 500) {
        val deadline = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun listings() = asked.filter { it.path.orEmpty().contains("/-/events?") }

    private fun model(): CalendarViewModel = CalendarViewModel(context, repository, London).also { model ->
        until { !model.uiState.value.isLoading && model.uiState.value.instances.isNotEmpty() }
    }

    private fun said(model: CalendarViewModel): MutableList<CalendarEvent> {
        val said = mutableListOf<CalendarEvent>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { said += it } }
        scopes += scope
        return said
    }

    /** The bodies sent to [path], in order. */
    private fun sent(path: String): List<JsonObject> = asked
        .filter { it.path.orEmpty().substringAfter("/calendars/").substringBefore("?") == path }
        .map { JsonParser.parseString(it.body.clone().readUtf8()).asJsonObject }

    /** The form fields of the requests to [path], in order. */
    private fun fields(path: String): List<Map<String, String>> = asked
        .filter { it.path.orEmpty().substringAfter("/calendars/").substringBefore("?") == path }
        .map { request ->
            request.body.clone().readUtf8().split('&').associate { pair ->
                val parts = pair.split('=', limit = 2)
                parts[0] to java.net.URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
        }

    /** The drop the last move sent, as JSON. */
    private fun drop() = sent("-/events/move").last().getAsJsonObject("drop")

    /** Moves [instance] as [move] does, and waits for the move to be said. */
    private fun moved(model: CalendarViewModel, move: () -> Unit): List<CalendarEvent> {
        val said = said(model)
        move()
        until { said.isNotEmpty() }
        return said
    }

    // ---- the drop ----

    @Test
    fun `a block dragged to a new time sends the drop as the web's grid gives it, with the reading it was dropped at`() {
        val model = model()
        val instance = model.uiState.value.instances.single()
        val said = moved(model) {
            model.move(instance, Moved.Time(start + 3_600, start + 7_200, LocalDateTime.of(2026, 10, 5, 11, 0)), Scope.ALL)
        }
        assertEquals(CalendarEvent.Moved, said.single())
        val body = sent("-/events/move").single()
        assertEquals(
            listOf("e1", "v1", "all", "Europe/London", "false"),
            listOf("event", "etag", "scope", "timezone", "zones").map { body.get(it).asString },
        )
        assertEquals(
            JsonParser.parseString(
                """{"kind": "time", "start": ${start + 3_600}, "finish": ${start + 7_200},
                    "reading": {"day": "2026-10-05", "minutes": 660, "zone": "Europe/London"}}""",
            ),
            body.get("drop"),
        )
        // The occurrence as the listing gave it.
        val sent = body.getAsJsonObject("instance")
        assertEquals(listOf("e1", "c1", "Stand-up"), listOf("event", "calendar", "summary").map { sent.get(it).asString })
        assertEquals(start, sent.get("start").asLong)
        assertFalse(sent.has("mark"))
    }

    @Test
    fun `a block at seconds past the minute is dropped on the minute, lasting as long, and drawn with its seconds`() {
        val model = model()
        reading = CountDownLatch(1)
        // 10:00:30 to 11:00:30, dropped on 11:00: the grid carries its seconds along.
        val instance = model.uiState.value.instances.single().copy(start = start + 30, finish = start + 3_630)
        model.move(instance, Moved.Time(start + 3_630, start + 7_230, LocalDateTime.of(2026, 10, 5, 11, 0)), Scope.ALL)
        val shown = model.uiState.value.instances.single()
        assertEquals("drawn at 11:00:30, as the write keeps its seconds", start + 3_630, shown.start)
        reading?.countDown()
        until { sent("-/events/move").isNotEmpty() }
        assertEquals("THE POINT: 11:00 on the minute, as the web's grid drops it", start + 3_600, drop().get("start").asLong)
        assertEquals(start + 7_200, drop().get("finish").asLong)
    }

    @Test
    fun `a resize sends the occurrence's own start and where it now ends, with no reading`() {
        val model = model()
        val instance = model.uiState.value.instances.single()
        moved(model) { model.move(instance, Moved.Time(start, start + 5_400, null), Scope.ALL) }
        assertEquals(JsonParser.parseString("""{"kind": "time", "start": $start, "finish": ${start + 5_400}}"""), drop())
    }

    @Test
    fun `an event with no length dragged lasts a quarter of an hour, as the web's grid makes it`() {
        val model = model()
        val instance = model.uiState.value.instances.single().copy(finish = start)
        moved(model) { model.move(instance, Moved.Time(start + 3_600, start + 3_600, LocalDateTime.of(2026, 10, 5, 11, 0)), Scope.ALL) }
        assertEquals(start + 3_600 + 900, drop().get("finish").asLong)
    }

    @Test
    fun `a chip dragged to another day sends the day it landed on`() {
        val model = model()
        moved(model) { model.move(model.uiState.value.instances.single(), LocalDate.of(2026, 10, 7), Scope.ALL) }
        assertEquals(JsonParser.parseString("""{"kind": "day", "day": "2026-10-07"}"""), drop())
    }

    @Test
    fun `a bar moved along the band, or a block dropped in it, is all day from the day it landed on`() {
        val model = model()
        val said = said(model)
        model.move(model.uiState.value.instances.single(), Moved.Whole(LocalDate.of(2026, 10, 7)), Scope.ALL)
        val shown = model.uiState.value.instances.single()
        assertTrue("drawn all day where it was dropped", shown.allday)
        assertEquals("2026-10-07", shown.date)
        until { said.size == 1 }
        assertEquals(JsonParser.parseString("""{"kind": "allday", "day": "2026-10-07"}"""), drop())
        until { !model.uiState.value.instances.single().allday }
        model.move(model.uiState.value.instances.single(), Moved.Days(LocalDate.of(2026, 10, 9)), Scope.ALL)
        until { said.size == 2 }
        assertEquals(JsonParser.parseString("""{"kind": "allday", "day": "2026-10-09"}"""), drop())
    }

    @Test
    fun `a bar dropped in the grid is timed from the reading it landed on, as long as a new event`() {
        val model = model()
        val midnight = LocalDate.of(2026, 10, 8).atStartOfDay(london).toEpochSecond()
        val bar = Instance(event = "e1", calendar = "c1", start = midnight, finish = midnight + 86_400, allday = true, date = "2026-10-08")
        moved(model) { model.move(bar, Moved.Timed(LocalDate.of(2026, 10, 11), 11.25f), Scope.ALL) }
        val at = LocalDate.of(2026, 10, 11).atTime(11, 15).atZone(london).toEpochSecond()
        assertEquals(
            JsonParser.parseString(
                """{"kind": "time", "start": $at, "finish": ${at + 3_600},
                    "reading": {"day": "2026-10-11", "minutes": 675, "zone": "Europe/London"}}""",
            ),
            drop(),
        )
    }

    @Test
    fun `a series moves for the scope chosen, and an event that does not repeat moves whole`() {
        weekly = true
        val model = model()
        moved(model) { model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.FOLLOWING) }
        assertEquals("following", sent("-/events/move").last().get("scope").asString)
        weekly = false
        val single = model.uiState.value.instances.single().copy(recurring = false)
        val said = said(model)
        model.move(single, start + 3_600, start + 7_200, Scope.ONE)
        until { said.isNotEmpty() }
        assertEquals("all", sent("-/events/move").last().get("scope").asString)
    }

    // ---- while it is written ----

    @Test
    fun `two quick moves both land, the second after the first, over the copy the first left`() {
        val model = model()
        val said = said(model)
        val instance = model.uiState.value.instances.single()
        model.move(instance, start + 3_600, start + 7_200, Scope.ALL)
        model.move(instance, start + 7_200, start + 10_800, Scope.ALL)
        until { said.count { it is CalendarEvent.Moved } == 2 }
        assertEquals(listOf("v1", "v2"), sent("-/events/move").map { it.get("etag").asString })
    }

    @Test
    fun `a dropped block shows where it landed before the move is written`() {
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ALL)
        val shown = model.uiState.value.instances.single()
        assertEquals("THE POINT: at the new time while the stored event is still being read", start + 3_600, shown.start)
        assertEquals(start + 7_200, shown.finish)
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
    }

    @Test
    fun `an occurrence moved with this event is drawn as the override of the occurrence it was`() {
        weekly = true
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ONE)
        val shown = model.uiState.value.instances.single()
        assertEquals(start + 3_600, shown.start)
        assertTrue("THE POINT: an override, as the write makes it", shown.exception)
        assertEquals("of the occurrence it was", start, shown.occurrence)
        assertFalse("a second drag may take it", shown.readonly)
        reading?.countDown()
        until { said.isNotEmpty() }
    }

    @Test
    fun `an occurrence moved with this and following or all events alone is drawn moved, read-only until listed again`() {
        weekly = true
        val model = model()
        val said = said(model)
        for ((index, scope) in listOf(Scope.FOLLOWING, Scope.ALL).withIndex()) {
            until { !model.uiState.value.instances.single().readonly }
            reading = CountDownLatch(1)
            model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, scope)
            val shown = model.uiState.value.instances.single()
            assertEquals(start + 3_600, shown.start)
            assertTrue("THE POINT: $scope gives it a place in the series only a new listing names", shown.readonly)
            reading?.countDown()
            until { said.size == index + 1 }
        }
    }

    @Test
    fun `an occurrence moved with this event and dragged again before it is listed again names the occurrence it was`() {
        weekly = true
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        // Monday 5 October's 10:00 to 11:00, then, before that is written, on to 12:00.
        model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ONE)
        model.move(model.uiState.value.instances.single(), start + 7_200, start + 10_800, Scope.ONE)
        reading?.countDown()
        until { said.size == 2 }
        assertEquals(listOf(CalendarEvent.Moved, CalendarEvent.Moved), said)
        val second = sent("-/events/move").last().getAsJsonObject("instance")
        assertEquals(
            "THE POINT: the override of the 5th's 10:00, at 11:00, as the first move left it",
            listOf<Any>(start + 3_600, true, start),
            listOf<Any>(second.get("start").asLong, second.get("exception").asBoolean, second.get("occurrence").asLong),
        )
    }

    @Test
    fun `a listing that lands while the move is written keeps it where it was dropped, and one after lets it go`() {
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ALL)
        val before = listings().size
        model.load(reset = false)
        until { listings().size >= before + 3 }
        settle()
        assertEquals("THE POINT: the listing from before the write does not take it back", start + 3_600, model.uiState.value.instances.single().start)
        reading?.countDown()
        until { said.isNotEmpty() }
        // This server does not move it, so the listing read since says where it is.
        until { model.uiState.value.instances.single().start == start }
    }

    // ---- what goes wrong ----

    @Test
    fun `a move that cannot be read goes back to where the server has it, though the range cannot be read again`() {
        val model = model()
        val said = said(model)
        lost = true
        failing = true
        model.move(model.uiState.value.instances.single(), Moved.Whole(LocalDate.of(2026, 10, 7)), Scope.ALL)
        assertTrue("drawn all day where it was dropped", model.uiState.value.instances.single().allday)
        until { said.isNotEmpty() }
        assertTrue(said.single() is CalendarEvent.Failed)
        assertFalse("THE POINT: where the server last listed it", model.uiState.value.instances.single().allday)
        assertTrue("nothing written", sent("-/events/move").isEmpty())
    }

    @Test
    fun `a move the series' repeat cannot carry says the server's own message, and goes back`() {
        weekly = true
        answers += {
            MockResponse().setResponseCode(400)
                .setBody("""{"error": "This series can't be moved that way.", "label": "errors.event_unmovable"}""")
        }
        val model = model()
        val said = moved(model) { model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ALL) }
        val failed = said.single() as CalendarEvent.Failed
        assertEquals("THE POINT: as the server says it", "This series can't be moved that way.", (failed.error as MochiError.Unknown).message)
        until { model.uiState.value.instances.single().start == start }
        assertFalse(model.uiState.value.instances.single().readonly)
    }

    @Test
    fun `a move over an event changed elsewhere says so, and goes back`() {
        answers += { MockResponse().setResponseCode(412).setBody("""{"error": "changed"}""") }
        val model = model()
        val said = moved(model) { model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ALL) }
        assertEquals(CalendarEvent.Changed, said.single())
        until { model.uiState.value.instances.single().start == start }
    }

    // ---- undo ----

    @Test
    fun `undo writes the event back as it was read, over the copy the move answered`() {
        val model = model()
        val said = moved(model) { model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ALL) }
        assertEquals(CalendarEvent.Moved, said.single())
        model.undo()
        until { sent("-/events/update").isNotEmpty() }
        val back = sent("-/events/update").single()
        assertEquals(listOf("e1", "v2", "c1"), listOf("event", "etag", "calendar").map { back.get(it).asString })
        assertEquals(
            "THE POINT: the tree as it was read before the move",
            JsonParser.parseString("""[{"name": "VEVENT", "properties": [{"name": "SUMMARY", "params": {}, "value": "Stand-up"}], "components": []}]"""),
            back.get("components"),
        )
        assertTrue(fields("-/events/delete").isEmpty())
    }

    @Test
    fun `undo of a series cut takes away the event the move made, then writes the series back`() {
        weekly = true
        answers += { written(""", "following": {"id": "e3", "calendar": "c1", "etag": "w1", "recurring": true}""") }
        val model = model()
        moved(model) { model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.FOLLOWING) }
        model.undo()
        until { sent("-/events/update").isNotEmpty() }
        assertEquals(listOf(mapOf("event" to "e3", "etag" to "w1")), fields("-/events/delete"))
        assertEquals("v2", sent("-/events/update").single().get("etag").asString)
        val order = asked.map { it.path.orEmpty().substringAfter("/calendars/") }.filter { it == "-/events/delete" || it == "-/events/update" }
        assertEquals("the new event goes first", listOf("-/events/delete", "-/events/update"), order)
    }

    @Test
    fun `nothing is undone once undo has been taken`() {
        val model = model()
        moved(model) { model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, Scope.ALL) }
        model.undo()
        until { sent("-/events/update").isNotEmpty() }
        model.undo()
        settle()
        assertEquals(1, sent("-/events/update").size)
    }
}
