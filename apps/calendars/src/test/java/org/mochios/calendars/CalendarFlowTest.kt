// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.calendars.api.CalendarsApi
import org.mochios.calendars.api.MenuApi
import org.mochios.calendars.navigation.CalendarsApp
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.storage.VisibilityStore
import org.mochios.calendars.ui.calendar.CalendarEvent
import org.mochios.calendars.ui.calendar.CalendarViewModel
import org.mochios.calendars.ui.calendar.Moved
import org.mochios.calendars.ui.calendar.step
import org.mochios.calendars.ui.editor.defaultStart
import org.mochios.calendars.ui.router.CalendarsSection
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The calendar screen's state against a server, as the web's: only the
 * calendars shown are fetched, a month's step lands on its 1st, search
 * reaches the list from anywhere, a failed refresh keeps what is on screen,
 * and a reminder opens the day of its occurrence and then the occurrence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CalendarFlowTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: CalendarsRepository
    private val asked = ConcurrentLinkedQueue<RecordedRequest>()
    private val london = ZoneId.of("Europe/London")

    /** 2026-10-05 10:00 in London, a Monday. */
    private val start = LocalDate.of(2026, 10, 5).atTime(10, 0).atZone(london).toEpochSecond()

    /** Which calendars hold the stand-up, and whether the events listing fails. */
    @Volatile private var holding = "c1"
    @Volatile private var failing = false

    /** The stored event's version: a write must name it, as the server's etags do. */
    @Volatile private var version = 1

    /** Whether calendar changes fail, and whether there is an address to revoke. */
    @Volatile private var refusing = false
    @Volatile private var revocable = true

    /** Whether the stored event is all day on Thursday 8 October, and the last write's body. */
    @Volatile private var whole = false
    @Volatile private var written = ""

    /** The preferences the server holds, as its JSON. */
    @Volatile private var preferences = "{}"

    /**
     * Held until released: the preferences write, and a listing that starts
     * at or after [held], which answers with a concert at its start, or with
     * [failing], refuses. [first]
     * and [last] are the first and last events the bounds report; a first of
     * 0 is none.
     */
    @Volatile private var first = 0L
    @Volatile private var saving: CountDownLatch? = null
    @Volatile private var paging: CountDownLatch? = null
    @Volatile private var held = Long.MAX_VALUE

    /** Holds the calendars list's answer until released. */
    @Volatile private var hold: CountDownLatch? = null

    /** Holds the stored event's read until released, or with [lost], refuses it; [refusals] refuses only that many reads. */
    @Volatile private var reading: CountDownLatch? = null
    @Volatile private var lost = false
    @Volatile private var refusals = 0

    /** Holds every read [refusals] lets through until released. */
    @Volatile private var stall: CountDownLatch? = null

    /** Holds each write of the stored event, a move's, until released. */
    @Volatile private var writes: CountDownLatch? = null

    /** Another occurrence of the stand-up, listed in a range that holds it, or 0 for none. */
    @Volatile private var later = 0L

    /** Whether a write is kept, so the next read of the event answers what it wrote, and what it wrote. */
    @Volatile private var keeping = false
    @Volatile private var kept: String? = null

    /** Whether every events listing answers slowly, so a newer load overtakes it. */
    @Volatile private var slow = false
    @Volatile private var last = 0L

    /** More occurrences of the stand-up, listed in a range that holds their start: each start and its JSON. */
    @Volatile private var extra: List<Pair<Long, String>> = emptyList()

    /**
     * What a listing of the stand-up's calendar answers once a split has cut
     * the series, the occurrences' JSON, and [following], what a split sets
     * it to.
     */
    @Volatile private var cut: String? = null
    @Volatile private var following = ""

    @Before
    fun begin() {
        VisibilityStore.hidden(context, emptySet())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.add(request)
                val path = request.path.orEmpty().substringAfter("/calendars/").substringBefore("?")
                val query = request.requestUrl?.queryParameter("calendars").orEmpty()
                return when (path) {
                    "-/calendars" -> {
                        hold?.await(10, TimeUnit.SECONDS)
                        ok("""{"calendars": [{"id": "c1", "name": "Home", "default": true}, {"id": "c2", "name": "Work"}]}""")
                    }
                    "-/preferences/get" -> ok("""{"preferences": $preferences}""")
                    "-/preferences/set" -> {
                        saving?.await(10, TimeUnit.SECONDS)
                        // As the server: what is sent over what it holds,
                        // answered whole. The body is read from a copy, which
                        // a test may read again.
                        val whole = com.google.gson.JsonParser.parseString(preferences).asJsonObject
                        com.google.gson.JsonParser.parseString(request.body.clone().readUtf8()).asJsonObject
                            .entrySet().forEach { (key, value) -> whole.add(key, value) }
                        preferences = whole.toString()
                        ok("""{"preferences": $preferences}""")
                    }
                    "-/events/bounds" -> ok("""{"first": $first, "last": $last, "endless": false}""")
                    "-/events/get" -> {
                        reading?.await(10, TimeUnit.SECONDS)
                        val refused = refusals > 0
                        if (refused) refusals-- else stall?.await(10, TimeUnit.SECONDS)
                        if (lost || refused) MockResponse().setResponseCode(500).setBody("""{"error": "down"}""") else ok(stored())
                    }
                    "-/calendars/rename", "-/calendars/colour", "-/calendars/delete" ->
                        if (refusing) MockResponse().setResponseCode(500).setBody("""{"error": "down"}""") else ok("{}")
                    "-/link/revoke" -> ok("""{"revoked": $revocable}""")
                    "-/events/update" -> {
                        writes?.await(10, TimeUnit.SECONDS)
                        val body = request.body.readUtf8()
                        written = body
                        if (body.contains("\"etag\":\"v$version\"")) {
                            version++
                            if (keeping) kept = com.google.gson.JsonParser.parseString(body).asJsonObject.get("components").toString()
                            ok(stored()).setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } else {
                            MockResponse().setResponseCode(412).setBody("""{"error": "changed"}""")
                        }
                    }
                    "-/events/split" -> {
                        writes?.await(10, TimeUnit.SECONDS)
                        written = request.body.readUtf8()
                        version++
                        cut = following
                        ok(
                            """{"event": {"id": "e1", "calendar": "$holding", "etag": "v$version", "recurring": true, "components": []},
                                "following": {"id": "e3", "calendar": "$holding", "etag": "w1", "recurring": true, "components": []}}""",
                        )
                    }
                    "-/events" -> when {
                        (request.requestUrl?.queryParameter("start")?.toLongOrNull() ?: 0) >= held -> {
                            paging?.await(10, TimeUnit.SECONDS)
                            val from = request.requestUrl?.queryParameter("start")?.toLongOrNull() ?: 0
                            if (failing) {
                                MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
                            } else {
                                ok(
                                    """{"instances": [{"event": "e2", "calendar": "c1", "summary": "Concert",
                                        "start": $from, "finish": ${from + 3_600}}], "truncated": false}""",
                                )
                            }
                        }
                        failing -> MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
                        holding in query.split(",") && cut != null -> ok("""{"instances": [$cut], "truncated": false}""")
                        holding in query.split(",") -> {
                            val from = request.requestUrl?.queryParameter("start")?.toLongOrNull() ?: 0
                            val until = request.requestUrl?.queryParameter("finish")?.toLongOrNull() ?: 0
                            val also = if (later != 0L && later >= from && later < until) {
                                """, {"event": "e1", "calendar": "$holding", "summary": "Stand-up",
                                    "start": $later, "finish": ${later + 3_600}, "recurring": $weekly}"""
                            } else {
                                ""
                            }
                            val more = extra.filter { (at, _) -> at >= from && at < until }.joinToString("") { (_, json) -> ", $json" }
                            ok(
                                """{"instances": [{"event": "e1", "calendar": "$holding", "summary": "Stand-up",
                                    "start": $start, "finish": ${start + 3_600}, "recurring": $weekly}$also$more], "truncated": false}""",
                            )
                        }
                        else -> ok("""{"instances": [], "truncated": false}""")
                    }.apply {
                        if (slow) {
                            setBodyDelay(300, TimeUnit.MILLISECONDS)
                        }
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

    @After
    fun end() = server.shutdown()

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun stored() = kept?.let { components ->
        """{"event": {"id": "e1", "calendar": "$holding", "etag": "v$version", "recurring": $weekly, "components": $components}}"""
    } ?: """{"event": {"id": "e1", "calendar": "$holding", "etag": "v$version", "recurring": $weekly, "components": [
        {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            ${if (whole) DAY else TIMED}${if (weekly) WEEKLY else ""}
        ], "components": []}${if (weekly) LATE else ""}
    ]}}"""

    /** Whether the stored event repeats weekly, with the 12th's occurrence moved to Tuesday the 13th at 14:00. */
    @Volatile private var weekly = false

    private val WEEKLY = """, {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}"""

    private val LATE = """, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261012T100000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261013T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261013T150000"}
        ], "components": []}"""

    private val TIMED = """{"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261005T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261005T110000"}"""

    private val DAY = """{"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261008"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261009"}"""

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
        until { !model.uiState.value.isLoading && listings().isNotEmpty() }
    }

    // ---- only the calendars shown ----

    @Test
    fun `only the calendars shown are fetched, and nothing once every one is hidden`() {
        VisibilityStore.hidden(context, setOf("c2"))
        val model = model()
        assertEquals("c1", listings().last().requestUrl?.queryParameter("calendars"))
        val before = listings().size
        VisibilityStore.hidden(context, setOf("c1", "c2"))
        until { model.uiState.value.instances.isEmpty() && !model.uiState.value.isRefreshing }
        assertEquals(before, listings().size)
        assertFalse(model.uiState.value.truncated)
    }

    @Test
    fun `a calendar shown again is fetched again`() {
        VisibilityStore.hidden(context, setOf("c2"))
        val model = model()
        VisibilityStore.reveal(context, "c2")
        until { listings().last().requestUrl?.queryParameter("calendars") == "c1,c2" }
        assertTrue(model.uiState.value.hidden.isEmpty())
    }

    // ---- stepping and new events ----

    @Test
    fun `a month's step and the list's land on the 1st`() {
        assertEquals(LocalDate.of(2026, 2, 1), step(CalendarsSection.MONTH, LocalDate.of(2026, 1, 31), 1))
        assertEquals(LocalDate.of(2026, 2, 1), step(CalendarsSection.LIST, LocalDate.of(2026, 3, 15), -1))
        assertEquals(LocalDate.of(2026, 3, 16), step(CalendarsSection.DAY, LocalDate.of(2026, 3, 15), 1))
        assertEquals(LocalDate.of(2026, 3, 22), step(CalendarsSection.WEEK, LocalDate.of(2026, 3, 15), 1))
    }

    @Test
    fun `a new event in the list lands on the day the list is on, unless that is today`() {
        val model = model()
        model.view(CalendarsSection.LIST)
        val today = LocalDate.now(london)
        // Ten days back, today is well inside the list's page, which reaches
        // months on; the list is on the earlier day all the same.
        model.anchor(today.minusDays(10))
        assertEquals(today.minusDays(10), Instant.ofEpochSecond(model.creation()).atZone(london).toLocalDate())
        model.anchor(today)
        // Today's starts at the next whole hour, which from 23:00 is the
        // start of tomorrow's working hours, as the web's does.
        val expected = defaultStart(today, today, LocalTime.now(london), model.uiState.value.preferences.hours).toLocalDate()
        assertEquals(expected, Instant.ofEpochSecond(model.creation()).atZone(london).toLocalDate())
    }

    @Test
    fun `a new event in the list lands on the day the list has scrolled to, until the anchor changes, and only in the list`() {
        val model = model()
        val day = { seconds: Long -> Instant.ofEpochSecond(seconds).atZone(london).toLocalDate() }
        val today = LocalDate.now(london)
        model.view(CalendarsSection.LIST)
        model.anchor(today.minusDays(10))
        model.listed(today.plusDays(40))
        assertEquals(today.plusDays(40), day(model.creation()))
        // A new anchor lets the scrolled day go.
        model.anchor(today.minusDays(20))
        assertEquals(today.minusDays(20), day(model.creation()))
        // Another view has no day atop it, and goes on the day last chosen.
        model.listed(today.plusDays(40))
        model.view(CalendarsSection.DAY)
        assertEquals(today.minusDays(20), day(model.creation()))
    }

    @Test
    fun `the anchor asked for again sends the list back to it, and changes nothing in a view that cannot have left it`() {
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.today()
        val month = model.uiState.value.returning
        model.today()
        assertEquals(month, model.uiState.value.returning)
        model.view(CalendarsSection.LIST)
        val list = model.uiState.value.returning
        model.today()
        assertEquals(list + 1, model.uiState.value.returning)
        // The date panel's pick of the same day goes the same way.
        model.anchor(model.uiState.value.anchor)
        assertEquals(list + 2, model.uiState.value.returning)
    }

    @Test
    fun `a new event from the toolbar lands on today while the view shows it, whatever day was chosen, as the web's does`() {
        val model = model()
        val day = { seconds: Long -> Instant.ofEpochSecond(seconds).atZone(london).toLocalDate() }
        val today = LocalDate.now(london)
        // Today's own start may be tomorrow's working hours, late at night.
        val expected = day(model.creation(today))
        model.view(CalendarsSection.MONTH)
        model.today()
        // A day tapped on the grid yesterday is the chosen one, and today still wins.
        model.focus(today.minusDays(1))
        assertEquals(expected, day(model.creation()))
        model.view(CalendarsSection.WEEK)
        assertEquals(expected, day(model.creation()))
        // A view that does not show today goes on the day chosen in it.
        model.anchor(today.plusWeeks(3))
        model.focus(today.plusWeeks(3).plusDays(1))
        assertEquals(today.plusWeeks(3).plusDays(1), day(model.creation()))
    }

    @Test
    fun `a preference changed elsewhere applies when the screen comes back, and the first read is not doubled`() {
        val model = CalendarViewModel(context, repository, London)
        // On screen at once, while the first read is still under way.
        model.revisit()
        until { !model.uiState.value.isLoading && listings().isNotEmpty() }
        settle()
        val reads = { asked.count { it.path.orEmpty().contains("/-/preferences/get") } }
        assertEquals(1, reads())
        assertEquals("first", model.uiState.value.preferences.allday)
        // Set to last on the web, then back to the phone.
        preferences = """{"allday": "last"}"""
        model.revisit()
        until { model.uiState.value.preferences.allday == "last" }
        assertEquals(2, reads())
    }

    @Test
    fun `an event saved behind the editor is read once, as the screen comes back`() {
        val model = model()
        settle()
        val start = listings().size
        model.onScreenPaused()
        model.onScreenResumed()
        until { listings().size > start }
        settle()
        val back = listings().size - start
        val before = listings().size
        model.onScreenPaused()
        runBlocking { repository.updateEvent("e1", "v$version", null, null) }
        settle()
        assertEquals(before, listings().size)
        model.onScreenResumed()
        until { listings().size > before }
        settle()
        assertEquals(before + back, listings().size)
    }

    /** The model loaded, and how many listings one read of its range makes: the period shown and its neighbours. */
    private fun loaded(): Pair<CalendarViewModel, Int> {
        val model = model()
        settle()
        return model to listings().size
    }

    private fun preferenceReads() = asked.count { it.path.orEmpty().contains("/-/preferences/get") }

    @Test
    fun `a return asks for the preferences while the calendars are still coming`() {
        val (model, _) = loaded()
        val gate = CountDownLatch(1)
        hold = gate
        model.onScreenPaused()
        model.onScreenResumed()
        try {
            until { preferenceReads() == 2 }
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun `a return reads the range beside the calendars and preferences, and once when nothing changed`() {
        val (model, round) = loaded()
        val gate = CountDownLatch(1)
        hold = gate
        model.onScreenPaused()
        model.onScreenResumed()
        try {
            // The calendars' answer is held: the range is read for those already held.
            until { listings().size == 2 * round }
        } finally {
            gate.countDown()
        }
        until { preferenceReads() == 2 }
        settle()
        assertEquals("THE POINT: nothing changed, so the range was not read again", 2 * round, listings().size)
    }

    @Test
    fun `a preference changed elsewhere reads the range again once it is in`() {
        val (model, round) = loaded()
        preferences = """{"zones": true}"""
        val gate = CountDownLatch(1)
        hold = gate
        model.onScreenPaused()
        model.onScreenResumed()
        try {
            until { listings().size == 2 * round }
        } finally {
            gate.countDown()
        }
        until { model.uiState.value.preferences.zones }
        settle()
        assertEquals("THE POINT: read for what was held, then again for the change", 3 * round, listings().size)
    }

    @Test
    fun `a view left on today moves on to the new today when the date changes, and one moved elsewhere stays`() {
        val model = model()
        val today = LocalDate.now(london)
        model.view(CalendarsSection.WEEK)
        model.revisit(today.plusDays(1))
        assertEquals(today.plusDays(1), model.uiState.value.anchor)
        assertEquals(today.plusDays(1), model.uiState.value.focus)
        // Paged away, the view stays where it was put.
        model.anchor(today.minusWeeks(2))
        model.revisit(today.plusDays(2))
        assertEquals(today.minusWeeks(2), model.uiState.value.anchor)
        // The same day again reads the range and moves nothing.
        model.revisit(today.plusDays(2))
        assertEquals(today.minusWeeks(2), model.uiState.value.anchor)
    }

    @Test
    fun `a zone or first day of the week changed elsewhere is measured again in at once`() {
        val zone = java.util.concurrent.atomic.AtomicReference("Europe/London")
        val week = java.util.concurrent.atomic.AtomicInteger(1)
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val viewer = object : org.mochios.calendars.di.Viewer {
            override fun zone(): String = zone.get()
            override fun week(): Int = week.get()
            override fun changes(): kotlinx.coroutines.flow.Flow<Unit> = changes
            override suspend fun server(): String = "https://example.org"
        }
        val model = CalendarViewModel(context, repository, viewer)
        until { !model.uiState.value.isLoading && listings().isNotEmpty() }
        model.view(CalendarsSection.WEEK)
        settle()
        // Sunday first, in Tokyo, set on the web while the week is on screen.
        val tokyo = ZoneId.of("Asia/Tokyo")
        zone.set(tokyo.id)
        week.set(0)
        changes.tryEmit(Unit)
        until {
            val anchor = model.uiState.value.anchor
            val sunday = anchor.minusDays((anchor.dayOfWeek.value % 7).toLong())
            listings().any { listing ->
                listing.requestUrl?.queryParameter("timezone") == tokyo.id &&
                    listing.requestUrl?.queryParameter("start") == sunday.atStartOfDay(tokyo).toEpochSecond().toString()
            }
        }
        assertEquals(LocalDate.now(tokyo), model.uiState.value.anchor)
    }

    // ---- search, views and refreshing ----

    @Test
    fun `search from the toolbar opens the list, and leaving the list lets the search go`() {
        val model = model()
        model.seek()
        assertEquals(CalendarsSection.LIST, model.uiState.value.view)
        assertEquals(1, model.uiState.value.seeking)
        model.search("lunch")
        model.view(CalendarsSection.MONTH)
        assertEquals("", model.uiState.value.search)
    }

    @Test
    fun `opening a day from a heading saves Day as the view`() {
        val model = model()
        model.open(LocalDate.of(2026, 10, 7))
        until { asked.any { it.path.orEmpty().endsWith("-/preferences/set") } }
        val set = asked.first { it.path.orEmpty().endsWith("-/preferences/set") }
        assertTrue(set.body.readUtf8().contains("day"))
        assertEquals(CalendarsSection.DAY, model.uiState.value.view)
    }

    @Test
    fun `opening the day the day view already shows reads nothing again`() {
        val model = model()
        val day = LocalDate.of(2026, 10, 7)
        model.open(day)
        until { !model.uiState.value.isRefreshing && listings().size >= 2 }
        settle()
        val before = asked.size
        model.open(day)
        settle()
        assertEquals(before, asked.size)
        assertEquals(CalendarsSection.DAY, model.uiState.value.view)
        assertEquals(day, model.uiState.value.anchor)
    }

    @Test
    fun `days moved through faster than they load leave no error behind`() {
        val model = model()
        model.view(CalendarsSection.DAY)
        until { !model.uiState.value.isRefreshing }
        settle()
        slow = true
        val today = LocalDate.now(london)
        val before = listings().size
        for (ahead in 1L..3L) {
            model.anchor(today.plusDays(ahead))
            until { listings().size > before + ahead - 1 }
        }
        settle(1_500)
        assertEquals(today.plusDays(3), model.uiState.value.anchor)
        assertNull(model.uiState.value.stale)
        assertNull(model.uiState.value.error)
    }

    @Test
    fun `a failed refresh keeps the events on screen and says so once`() {
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        failing = true
        model.load(refreshing = true, reset = false)
        until { model.uiState.value.stale != null }
        assertEquals(1, model.uiState.value.instances.size)
        assertNull(model.uiState.value.error)
        model.told()
        assertNull(model.uiState.value.stale)
    }

    // ---- moving ----

    @Test
    fun `two quick moves both land, the second after the first`() {
        val model = model()
        val said = mutableListOf<CalendarEvent>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { said += it } }
        scopes += scope
        val instance = org.mochios.calendars.model.Instance(event = "e1", calendar = "c1", start = start, finish = start + 3_600)
        model.move(instance, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        model.move(instance, start + 7_200, start + 10_800, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.count { it is CalendarEvent.Moved || it is CalendarEvent.Changed } == 2 }
        assertEquals(listOf(CalendarEvent.Moved, CalendarEvent.Moved), said.filter { it is CalendarEvent.Moved || it is CalendarEvent.Changed })
        assertEquals(3, version)
    }

    @Test
    fun `a dropped block shows where it landed before the move is written`() {
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        val said = said(model)
        reading = CountDownLatch(1)
        val instance = model.uiState.value.instances.single()
        model.move(instance, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        val shown = model.uiState.value.instances.single()
        assertEquals("THE POINT: at the new time while the stored event is still being read", start + 3_600, shown.start)
        assertEquals(start + 7_200, shown.finish)
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
    }

    @Test
    fun `a move that cannot be written goes back to where the server has it`() {
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        val said = said(model)
        lost = true
        val instance = model.uiState.value.instances.single()
        model.move(instance, Moved.Whole(LocalDate.of(2026, 10, 7)), org.mochios.calendars.ui.editor.Scope.ALL)
        assertTrue("drawn all day where it was dropped", model.uiState.value.instances.single().allday)
        until { said.isNotEmpty() }
        assertTrue(said.single() is CalendarEvent.Failed)
        until { !model.uiState.value.instances.single().allday }
        assertEquals("THE POINT: the range is read again, which puts it back", start, model.uiState.value.instances.single().start)
    }

    /**
     * A drag of an occurrence "This event" moved before moves its override
     * again, found by the occurrence it replaces, rather than adding another.
     */
    @Test
    fun `a moved occurrence dragged again with this event moves its own override`() {
        weekly = true
        val model = model()
        val said = mutableListOf<CalendarEvent>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { said += it } }
        scopes += scope
        // Listed at its own start, Tuesday 13 October 14:00 London.
        val late = LocalDate.of(2026, 10, 13).atTime(14, 0).atZone(london).toEpochSecond()
        val instance = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", start = late, finish = late + 3_600,
            recurring = true, exception = true, replaced = 1_791_795_600,
        )
        model.move(instance, late + 3_600, late + 7_200, org.mochios.calendars.ui.editor.Scope.ONE)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertEquals(written, 1, Regex("RECURRENCE-ID").findAll(written).count())
        assertTrue(written, written.contains("\"value\":\"Late\""))
        assertTrue(written, written.contains("\"value\":\"20261012T100000\""))
        assertTrue(written, written.contains("\"value\":\"20261013T150000\""))
    }

    /**
     * Daily at 11:00 London from 2 October 2026, whose occurrences from the
     * 5th on an override for this and future occurrences moved to 12:00 and
     * renamed Later.
     */
    private val RANGED = """[
        {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261002T110000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261002T120000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []},
        {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Later"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"], "RANGE": ["THISANDFUTURE"]}, "value": "20261005T110000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261005T120000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261005T130000"}
        ], "components": []}
    ]"""

    /**
     * [RANGED]'s 8th, which the listing draws from the override that governs
     * it, at 12:00 as Later, dragged an hour later with [scope]: each
     * component the write sends, the new series' for "This and following",
     * its `RECURRENCE-ID`, start, end and title.
     */
    private fun governed(scope: org.mochios.calendars.ui.editor.Scope): List<List<String?>> {
        weekly = true
        kept = RANGED
        val model = model()
        val said = said(model)
        val listed = utc("2026-10-08T11:00:00Z")
        val instance = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", summary = "Later", start = listed, finish = listed + 3_600,
            recurring = true, replaced = utc("2026-10-08T10:00:00Z"), override = utc("2026-10-05T10:00:00Z"),
            zone = org.mochios.calendars.model.Zone("Europe/London", "Europe/London"),
        )
        model.move(instance, listed + 3_600, listed + 7_200, scope)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        val following = scope == org.mochios.calendars.ui.editor.Scope.FOLLOWING
        return com.google.gson.JsonParser.parseString(written).asJsonObject
            .getAsJsonArray(if (following) "following" else "components")
            .map { component ->
                component.asJsonObject.getAsJsonArray("properties").associate { property ->
                    property.asJsonObject.get("name").asString to property.asJsonObject.get("value").asString
                }
            }
            .sortedBy { it["RECURRENCE-ID"].orEmpty() }
            .map { component -> listOf("RECURRENCE-ID", "DTSTART", "DTEND", "SUMMARY").map { component[it] } }
    }

    /**
     * "This event" on an occurrence an override for this and future
     * occurrences governs writes an override of its own from that override,
     * where it was dropped, an hour after where it was drawn.
     */
    @Test
    fun `a governed occurrence dragged with this event is written from its override where it was dropped`() {
        assertEquals(
            listOf(
                listOf(null, "20261002T110000", "20261002T120000", "Stand-up"),
                listOf("20261005T110000", "20261005T120000", "20261005T130000", "Later"),
                listOf("20261008T110000", "20261008T130000", "20261008T140000", "Later"),
            ),
            governed(org.mochios.calendars.ui.editor.Scope.ONE),
        )
    }

    /** "All events" from it moves the series, and the override, the hour it was dragged. */
    @Test
    fun `a governed occurrence dragged with all events moves the series by the drag alone`() {
        assertEquals(
            "THE POINT: an hour, not two, and Stand-up still",
            listOf(
                listOf(null, "20261002T120000", "20261002T130000", "Stand-up"),
                listOf("20261005T120000", "20261005T130000", "20261005T140000", "Later"),
            ),
            governed(org.mochios.calendars.ui.editor.Scope.ALL),
        )
    }

    /** "This and following" from it goes on from the override's details where it was dropped. */
    @Test
    fun `a governed occurrence dragged with this and following goes on from its override where it was dropped`() {
        val written = governed(org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        assertEquals("THE POINT: Later at 13:00", listOf(null, "20261008T130000", "20261008T140000", "Later"), written.first())
    }

    @Test
    fun `a block dropped in the band is written all day from the day it landed on`() {
        val model = model()
        val said = mutableListOf<CalendarEvent>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { said += it } }
        scopes += scope
        val instance = org.mochios.calendars.model.Instance(event = "e1", calendar = "c1", start = start, finish = start + 3_600)
        model.move(instance, Moved.Whole(LocalDate.of(2026, 10, 7)), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertTrue(written, written.contains("\"value\":\"20261007\""))
        assertTrue(written, written.contains("\"value\":\"20261008\""))
        assertTrue(written, written.contains("DATE"))
    }

    @Test
    fun `a bar dropped in the grid is written timed on the day it landed on, as long as a new event`() {
        whole = true
        val model = model()
        val said = mutableListOf<CalendarEvent>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { said += it } }
        scopes += scope
        val midnight = LocalDate.of(2026, 10, 8).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()
        val instance = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", start = midnight, finish = midnight + 86_400, allday = true, date = "2026-10-08",
        )
        model.move(instance, Moved.Timed(LocalDate.of(2026, 10, 9), 11.25f), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        // 11:15 to 12:15 on Friday, the default hour long, by the London clock.
        assertTrue(written, written.contains("20261009T111500"))
        assertTrue(written, written.contains("20261009T121500"))
    }

    @Test
    fun `a bar dropped in the grid on the day the clocks go back is drawn where it will be written`() {
        whole = true
        // Nothing listed, so the bar is the only occurrence drawn.
        holding = "c9"
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        // London's clocks go back at 02:00 on Sunday 25 October.
        val midnight = LocalDate.of(2026, 10, 24).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()
        val instance = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", start = midnight, finish = midnight + 86_400, allday = true, date = "2026-10-24",
        )
        model.move(instance, Moved.Timed(LocalDate.of(2026, 10, 25), 11.25f), org.mochios.calendars.ui.editor.Scope.ALL)
        assertEquals(
            "THE POINT: 11:15 by the London clock, where the write puts it",
            LocalDate.of(2026, 10, 25).atTime(11, 15).atZone(london).toEpochSecond(),
            model.uiState.value.instances.single().start,
        )
        reading?.countDown()
        until { said.isNotEmpty() }
        // The stored bar is on another day; the write reads the same clock time.
        assertTrue(written, written.contains("T111500"))
    }

    @Test
    fun `a series dropped in the band draws its timed override timed, where the write puts it`() {
        // Weekly at 10:00 London from Monday 5 October 2026, the 12th's moved
        // to 14:00 on Tuesday the 13th; the 5th's dropped in the band on the
        // 6th for all events: each occurrence fourteen hours on, to its
        // day's midnight, and the override with it, to 04:00 on the 14th.
        weekly = true
        val late = LocalDate.of(2026, 10, 13).atTime(14, 0).atZone(london).toEpochSecond()
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600},
                "recurring": true, "exception": true, "occurrence": 1791795600, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.any { it.start == late } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == start }, Moved.Whole(LocalDate.of(2026, 10, 6)), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.exception }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: timed at 04:00 on the 14th, drawn and written",
            listOf(false, LocalDate.of(2026, 10, 14).atTime(4, 0).atZone(london).toEpochSecond(), "20261014T040000"),
            listOf(drawn.allday, drawn.start, begins(written, "20261013")),
        )
    }

    @Test
    fun `a series dropped in the grid draws its all-day override all day, where the write puts it`() {
        // All day each Thursday from 8 October 2026, the 15th's moved to
        // Friday the 16th; the 8th's dropped on 11:15 on the 9th for all
        // events: the override goes a day on, all day still.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261008"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261009"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away, moved"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20261015"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261016"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261017"}
        ], "components": []}]"""
        val midnight = { day: Int -> LocalDate.of(2026, 10, day).atStartOfDay(london).toEpochSecond() }
        extra = listOf(
            midnight(8) to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": ${midnight(8)}, "finish": ${midnight(9)},
                "allday": true, "date": "2026-10-08", "recurring": true}""",
            midnight(16) to """{"event": "e1", "calendar": "c1", "summary": "Away, moved", "start": ${midnight(16)}, "finish": ${midnight(17)},
                "allday": true, "date": "2026-10-16", "recurring": true, "exception": true, "occurrence": ${midnight(15)}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.any { it.exception } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.date == "2026-10-08" }, Moved.Timed(LocalDate.of(2026, 10, 9), 11.25f), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.exception }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: all day on the 17th, drawn and written",
            listOf(true, "2026-10-17", "20261017"),
            listOf(drawn.allday, drawn.date, begins(written, "20261016")),
        )
    }

    @Test
    fun `an override of a monthly series dragged into another month for all events moves the series as its occurrence did`() {
        // Monthly at 10:00 London from 15 January 2026; February's made the
        // 17th, dragged in the month view to 18 March for all events.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260115T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260115T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20260215T100000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260217T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260217T110000"}
        ], "components": []}]"""
        val seventeenth = utc("2026-02-17T10:00:00Z")
        extra = listOf(
            seventeenth to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $seventeenth, "finish": ${seventeenth + 3_600},
                "recurring": true, "exception": true, "occurrence": ${utc("2026-02-15T10:00:00Z")}, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 2, 17))
        until { model.uiState.value.instances.any { it.start == seventeenth } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == seventeenth }, LocalDate.of(2026, 3, 18), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertEquals(
            "THE POINT: the series from 16 February, the override of 16 March on the 18th",
            listOf("20260216T100000", "20260318T100000"),
            listOf(begins(written, null), begins(written, "20260316")),
        )
    }

    @Test
    fun `all events dragged across the clock change keeps the series at its time of day`() {
        weekly = true
        val model = model()
        val said = said(model)
        // Saturday 24 October 10:00 in summer time to Sunday 25 October 10:00
        // in winter time: a day on by the clock, 25 hours by the watch.
        val saturday = LocalDate.of(2026, 10, 24).atTime(10, 0).atZone(london).toEpochSecond()
        val sunday = LocalDate.of(2026, 10, 25).atTime(10, 0).atZone(london).toEpochSecond()
        val instance = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", start = saturday, finish = saturday + 3_600, recurring = true,
        )
        model.move(instance, sunday, sunday + 3_600, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        // The series began Monday 5 October 10:00, so it now begins Tuesday 6 October 10:00.
        assertTrue("THE POINT: a day on, still at 10:00: $written", written.contains("\"value\":\"20261006T100000\""))
        assertFalse("not 11:00 to 12:00, 25 hours on: $written", written.contains("20261006T120000"))
    }

    @Test
    fun `all events dragged across the clock change keeps a series stored in UTC in UTC, its occurrence where it was dropped`() {
        weekly = true
        // Weekly at 09:00 UTC from Monday 5 October, 10:00 in London's summer time.
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {}, "value": "20261005T090000Z"},
            {"name": "DTEND", "params": {}, "value": "20261005T100000Z"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}]"""
        val model = model()
        val said = said(model)
        // Saturday 24 October 10:00 in summer time to Sunday 25 October 10:00
        // in winter time: 25 hours on by the clock of UTC, which the series
        // repeats on.
        val saturday = LocalDate.of(2026, 10, 24).atTime(10, 0).atZone(london).toEpochSecond()
        val sunday = LocalDate.of(2026, 10, 25).atTime(10, 0).atZone(london).toEpochSecond()
        val instance = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", start = saturday, finish = saturday + 3_600, recurring = true,
        )
        model.move(instance, sunday, sunday + 3_600, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        // From 09:00 UTC on the 5th to 10:00 UTC on the 6th, so Sunday's
        // occurrence falls at 10:00 UTC, 10:00 in London, where it was dropped.
        assertEquals(
            "THE POINT: still in UTC and 25 hours on, not a day on to 09:00 UTC or into London's zone",
            "20261006T100000Z",
            begins(written),
        )
    }

    /** An instant, written in UTC. */
    private fun utc(text: String) = Instant.parse(text).epochSecond

    /** A model whose user is in [zone], their week starting on Monday. */
    private fun model(zone: String): CalendarViewModel {
        val viewer = object : org.mochios.calendars.di.Viewer {
            override fun zone(): String = zone
            override fun week(): Int = 1
            override suspend fun server(): String = "https://example.org"
        }
        return CalendarViewModel(context, repository, viewer).also { model ->
            until { !model.uiState.value.isLoading }
        }
    }

    @Test
    fun `a series stored in UTC that the listing names UTC is drawn on UTC's clock when dragged across the clock change`() {
        weekly = true
        // The series at 09:00 UTC, listed in UTC: Saturday 24 October 2026,
        // 10:00 in London's summer time, and Monday the 26th, 09:00 in its
        // winter time, beside the 5 October occurrence every listing holds.
        val saturday = utc("2026-10-24T09:00:00Z")
        val monday = utc("2026-10-26T09:00:00Z")
        val listed = { at: Long ->
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 3_600},
                "recurring": true, "zone": {"start": "UTC", "finish": "UTC"}}"""
        }
        extra = listOf(listed(saturday), listed(monday))
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 24))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(saturday, monday)) }
        val said = said(model)
        reading = CountDownLatch(1)
        // Saturday's dropped at 10:00 on Sunday the 25th, in winter time: 25
        // hours on by UTC's clock, a day by London's.
        val instance = model.uiState.value.instances.first { it.start == saturday }
        model.move(instance, utc("2026-10-25T10:00:00Z"), utc("2026-10-25T11:00:00Z"), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" }.map { it.start }.sorted()
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: each 25 hours on, at 10:00 UTC, as the write puts the series, not a day on by London's clock",
            listOf(utc("2026-10-06T10:00:00Z"), utc("2026-10-25T10:00:00Z"), utc("2026-10-27T10:00:00Z")),
            drawn,
        )
    }

    // ---- an occurrence on a day the clocks skip, dragged to the next day ----
    //
    // New York's clocks go from 02:00 to 03:00 on 10 March 2024, so the
    // server lists a daily 02:30 series that day after the gap, at 03:30 in
    // summer time, with the reading it is written at.

    /** The 10th's occurrence of a daily New York series at 02:30 from [day], as the listing gives it. */
    private fun skipping(day: String): Long {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "${day}T023000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "${day}T033000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val tenth = utc("2024-03-10T07:30:00Z")
        extra = listOf(
            tenth to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $tenth, "finish": ${tenth + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}, "reading": "20240310T023000"}""",
        )
        return tenth
    }

    /**
     * What dragging the 10th's occurrence of a daily New York series from
     * [day] at 02:30 onto the 11th for [scope] writes: the DTSTART of the
     * component that replaces the 10th's occurrence, or with no [replaced]
     * the master's.
     */
    private fun dragged(day: String, scope: org.mochios.calendars.ui.editor.Scope, replaced: String? = null): String? {
        val tenth = skipping(day)
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.any { it.start == tenth } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == tenth }, LocalDate.of(2024, 3, 11), scope)
        until { said.isNotEmpty() }
        return begins(written, replaced)
    }

    @Test
    fun `a series dragged whole from a later occurrence on a day the clocks skip keeps its time of day`() {
        assertEquals(
            "THE POINT: the series still at 02:30, from a day on",
            "20240302T023000",
            dragged("20240301", org.mochios.calendars.ui.editor.Scope.ALL),
        )
    }

    @Test
    fun `a series dragged whole from its first occurrence on a day the clocks skip keeps its time of day`() {
        assertEquals(
            "THE POINT: the series still at 02:30, from a day on, not 03:30",
            "20240311T023000",
            dragged("20240310", org.mochios.calendars.ui.editor.Scope.ALL),
        )
    }

    /** The DTSTART of the series a cut makes, from the [written] body. */
    private fun continued(written: String): String =
        com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("following")[0].asJsonObject
            .getAsJsonArray("properties").map { it.asJsonObject }
            .first { it.get("name").asString == "DTSTART" }.get("value").asString

    @Test
    fun `a series cut by dragging its occurrence on a day the clocks skip goes on at its time of day`() {
        dragged("20240301", org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        assertEquals("THE POINT: the series goes on at 02:30 from the 11th, not 03:30", "20240311T023000", continued(written))
    }

    @Test
    fun `one occurrence on a day the clocks skip dragged alone lands where it is drawn`() {
        assertEquals(
            "THE POINT: at 03:30 on the 11th, where the 10th's occurrence is drawn, a day on",
            "20240311T033000",
            dragged("20240301", org.mochios.calendars.ui.editor.Scope.ONE, replaced = "20240310"),
        )
    }

    /**
     * Where the 10th's and 11th's occurrences of a daily New York series at
     * 02:30 from the 1st are drawn once the 10th's is dragged onto the 11th
     * for [scope] and the stored event is read, while the write is out.
     */
    private fun drawn(scope: org.mochios.calendars.ui.editor.Scope): List<Long> =
        dragging { model, tenth -> model.move(tenth, LocalDate.of(2024, 3, 11), scope) }.first

    /**
     * Where the 10th's and 11th's occurrences of a daily New York series at
     * 02:30 from the 1st, as the listing gives them, are drawn once [move]
     * drags the 10th's and the stored event is read, while the write is out,
     * and then what the write sends.
     */
    private fun dragging(move: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit): Pair<List<Long>, String> {
        val tenth = skipping("20240301")
        val days = listOf(tenth, utc("2024-03-11T06:30:00Z"))
        extra = extra + (days[1] to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": ${days[1]}, "finish": ${days[1] + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""")
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.map { it.start }.containsAll(days) }
        writes = CountDownLatch(1)
        move(model, model.uiState.value.instances.first { it.start == days[0] })
        until { asked.any { it.path.orEmpty().contains("/-/events/update") || it.path.orEmpty().contains("/-/events/split") } }
        val starts = model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2025-01-01T00:00:00Z") }.map { it.start }.sorted()
        writes?.countDown()
        until { written.isNotEmpty() }
        return starts to written
    }

    /**
     * What [dragging] gives when the 10th's is dropped for [scope] an hour
     * below where it is drawn: from 03:30 to 04:30 in summer time.
     */
    private fun dropped(scope: org.mochios.calendars.ui.editor.Scope) =
        dragging { model, tenth ->
            val at = utc("2024-03-10T08:30:00Z")
            model.move(tenth, at, at + 3_600, scope)
        }

    /** The DTSTART of the first component in [part] of the [written] body. */
    private fun starting(written: String, part: String): String =
        com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray(part)[0].asJsonObject
            .getAsJsonArray("properties").map { it.asJsonObject }
            .first { it.get("name").asString == "DTSTART" }.get("value").asString

    @Test
    fun `a series dragged whole from its occurrence the clocks skip moves from its reading, drawn so`() {
        val (starts, written) = dropped(org.mochios.calendars.ui.editor.Scope.ALL)
        assertEquals(
            "THE POINT: the series at 04:30, two hours on from 02:30, and the 11th's drawn at 04:30, not 03:30",
            listOf(listOf(utc("2024-03-10T08:30:00Z"), utc("2024-03-11T08:30:00Z")), "20240301T043000"),
            listOf(starts, starting(written, "components")),
        )
    }

    @Test
    fun `a series cut by dragging its occurrence the clocks skip moves from its reading, drawn so`() {
        val (starts, written) = dropped(org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        assertEquals(
            "THE POINT: the series from the 10th at 04:30, and the 11th's drawn at 04:30, not 03:30",
            listOf(listOf(utc("2024-03-10T08:30:00Z"), utc("2024-03-11T08:30:00Z")), "20240310T043000"),
            listOf(starts, starting(written, "following")),
        )
    }

    @Test
    fun `one occurrence the clocks skip dragged alone an hour lower lands where it is dropped`() {
        val (starts, written) = dropped(org.mochios.calendars.ui.editor.Scope.ONE)
        assertEquals(
            "THE POINT: at 04:30 on the 10th, the 11th's left where it is",
            listOf(listOf(utc("2024-03-10T08:30:00Z"), utc("2024-03-11T06:30:00Z")), "20240310T043000"),
            listOf(starts, begins(written, "20240310")),
        )
    }

    @Test
    fun `a series cut by dragging its occurrence on a day the clocks skip is drawn where the write puts it`() {
        assertEquals(
            "THE POINT: the 10th's at 02:30 on the 11th, where the write puts it, not 03:30",
            listOf(utc("2024-03-11T06:30:00Z"), utc("2024-03-12T06:30:00Z")),
            drawn(org.mochios.calendars.ui.editor.Scope.FOLLOWING),
        )
    }

    @Test
    fun `a series dragged whole from its occurrence on a day the clocks skip is drawn where the write puts it`() {
        assertEquals(
            "THE POINT: the 10th's at 02:30 on the 11th, where the write puts it, not 03:30",
            listOf(utc("2024-03-11T06:30:00Z"), utc("2024-03-12T06:30:00Z")),
            drawn(org.mochios.calendars.ui.editor.Scope.ALL),
        )
    }

    @Test
    fun `one occurrence on a day the clocks skip dragged alone is drawn where it is dropped`() {
        assertEquals(
            "THE POINT: at 03:30 on the 11th, beside the 11th's own, as written",
            listOf(utc("2024-03-11T06:30:00Z"), utc("2024-03-11T07:30:00Z")),
            drawn(org.mochios.calendars.ui.editor.Scope.ONE),
        )
    }

    /**
     * Where the 10th's and 11th's occurrences of a daily New York series at
     * 02:30 from the 1st are drawn the moment [move] drags the 10th's, the
     * read of the stored event held.
     */
    private fun framed(move: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit): List<Long> {
        val days = listOf(skipping("20240301"), utc("2024-03-11T06:30:00Z"))
        extra = extra + (days[1] to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": ${days[1]}, "finish": ${days[1] + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""")
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.map { it.start }.containsAll(days) }
        reading = CountDownLatch(1)
        move(model, model.uiState.value.instances.first { it.start == days[0] })
        val first = model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2025-01-01T00:00:00Z") }.map { it.start }.sorted()
        reading?.countDown()
        until { written.isNotEmpty() }
        return first
    }

    /** The 10th's occurrence dragged onto the 11th for [scope]. */
    private fun onward(scope: org.mochios.calendars.ui.editor.Scope) = { model: CalendarViewModel, tenth: org.mochios.calendars.model.Instance ->
        model.move(tenth, LocalDate.of(2024, 3, 11), scope)
    }

    /** The 10th's occurrence dropped at [at] for [scope]: by default at 04:30 in summer time. */
    private fun later(scope: org.mochios.calendars.ui.editor.Scope, at: Long = utc("2024-03-10T08:30:00Z")) =
        { model: CalendarViewModel, tenth: org.mochios.calendars.model.Instance -> model.move(tenth, at, at + 3_600, scope) }

    /** The 10th's and 11th's occurrences a day on, at 02:30, as the write puts them. */
    private val onto = listOf(utc("2024-03-11T06:30:00Z"), utc("2024-03-12T06:30:00Z"))

    /** The 10th's and 11th's occurrences at 04:30, two hours on from 02:30, as the write puts them. */
    private val half = listOf(utc("2024-03-10T08:30:00Z"), utc("2024-03-11T08:30:00Z"))

    @Test
    fun `a series dragged whole a day on from its occurrence the clocks skip is drawn at half past two from the first frame when the listing gives its reading`() {
        assertEquals("THE POINT: before the event is read", onto, framed(onward(org.mochios.calendars.ui.editor.Scope.ALL)))
    }

    @Test
    fun `a series cut a day on from its occurrence the clocks skip is drawn at half past two from the first frame when the listing gives its reading`() {
        assertEquals("THE POINT: before the event is read", onto, framed(onward(org.mochios.calendars.ui.editor.Scope.FOLLOWING)))
    }

    @Test
    fun `a series dragged whole to half past four from its occurrence the clocks skip is drawn from its reading from the first frame when the listing gives its reading`() {
        assertEquals("THE POINT: before the event is read", half, framed(later(org.mochios.calendars.ui.editor.Scope.ALL)))
    }

    @Test
    fun `a series cut at half past four from its occurrence the clocks skip is drawn from its reading from the first frame when the listing gives its reading`() {
        assertEquals("THE POINT: before the event is read", half, framed(later(org.mochios.calendars.ui.editor.Scope.FOLLOWING)))
    }

    /**
     * Where the 10th's and 11th's occurrences are drawn once [first] drags
     * the 10th's alone and then, the event not yet read, the 10th's is
     * dragged a day on from there for all events.
     */
    private fun again(first: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit): List<Long> = framed { model, tenth ->
        first(model, tenth)
        val moved = model.uiState.value.instances.first { it.event == "e1" && it.exception && it.start < utc("2025-01-01T00:00:00Z") }
        model.move(moved, model.day(moved).plusDays(1), org.mochios.calendars.ui.editor.Scope.ALL)
    }

    @Test
    fun `a series dragged from an occurrence just dragged alone off a time the clocks skip moves from where it is drawn`() {
        assertEquals(
            "THE POINT: from 03:30 on the 11th to the 12th, the 11th's a day on with it, not two",
            listOf(utc("2024-03-12T06:30:00Z"), utc("2024-03-12T07:30:00Z")),
            again(onward(org.mochios.calendars.ui.editor.Scope.ONE)),
        )
    }

    @Test
    fun `a series dragged from an occurrence just dropped alone off a time the clocks skip moves from where it is drawn`() {
        assertEquals(
            "THE POINT: from 04:30 on the 10th to 04:30 on the 11th, not 02:30",
            listOf(utc("2024-03-11T08:30:00Z"), utc("2024-03-12T06:30:00Z")),
            again(later(org.mochios.calendars.ui.editor.Scope.ONE)),
        )
    }

    @Test
    fun `a series dragged from an occurrence just resized alone at a time the clocks skip moves from where it is drawn`() {
        // Resized to end at 05:00, it is written on its own from 03:30, where
        // it is drawn.
        val tenth = utc("2024-03-10T07:30:00Z")
        assertEquals(
            "THE POINT: at 03:30 on the 11th, not 02:30",
            listOf(utc("2024-03-11T07:30:00Z"), utc("2024-03-12T06:30:00Z")),
            again { model, instance -> model.move(instance, tenth, tenth + 5_400, org.mochios.calendars.ui.editor.Scope.ONE) },
        )
    }

    /** A daily New York series at 09:00 from 1 March 2024, which lists 02:30 on the 10th besides, and where the listing gives that one. */
    private fun listing(): Long {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240301T090000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240301T100000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"},
            {"name": "RDATE", "params": {"TZID": ["America/New_York"]}, "value": "20240310T023000"}
        ], "components": []}]"""
        val tenth = utc("2024-03-10T07:30:00Z")
        extra = listOf(
            tenth to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $tenth, "finish": ${tenth + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}, "reading": "20240310T023000"}""",
        )
        return tenth
    }

    /** What dropping [listing]'s listed date an hour below where it is drawn for [scope] writes. */
    private fun listed(scope: org.mochios.calendars.ui.editor.Scope): String {
        val tenth = listing()
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.any { it.start == tenth } }
        val said = said(model)
        later(scope, tenth + 3_600)(model, model.uiState.value.instances.first { it.start == tenth })
        until { said.isNotEmpty() }
        return written
    }

    @Test
    fun `a series moved from a date listed at another time the clocks skip is measured from the reading the listing gives it`() {
        // The series' own 09:00 does not find the listed date's reading: from
        // the listing's 02:30 the series goes two hours on, to 04:30.
        assertEquals(
            "THE POINT: two hours on from 02:30, not one from 03:30",
            "20240301T110000",
            begins(listed(org.mochios.calendars.ui.editor.Scope.ALL)),
        )
    }

    @Test
    fun `a date listed at another time the clocks skip dragged alone is replaced by the reading the listing gives it`() {
        assertEquals(
            "THE POINT: the 10th's 02:30 replaced, by that reading",
            "20240310T043000",
            begins(listed(org.mochios.calendars.ui.editor.Scope.ONE), "20240310T023000"),
        )
    }

    // ---- a resize of an occurrence the clocks skip ----

    /** The master's DTSTART and DTEND [written] gives. */
    private fun ends(written: String): List<String?> {
        val master = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")
            .map { it.asJsonObject }.first { component ->
                component.getAsJsonArray("properties").none { it.asJsonObject.get("name").asString == "RECURRENCE-ID" }
            }
        return listOf("DTSTART", "DTEND").map { name ->
            master.getAsJsonArray("properties").map { it.asJsonObject }.firstOrNull { it.get("name").asString == name }?.get("value")?.asString
        }
    }

    /**
     * What resizing the 10th's occurrence of a daily New York series at
     * 02:30 to 03:30 from the 1st to end an hour and a half after it starts
     * writes for all events: the master's ends.
     */
    private fun resized(): List<String?> {
        val tenth = skipping("20240301")
        val model = model("America/New_York")
        model.view(CalendarsSection.WEEK)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.any { it.start == tenth } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == tenth }, tenth, tenth + 5_400, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        return ends(written)
    }

    @Test
    fun `a series resized from its occurrence the clocks skip keeps its start`() {
        assertEquals(
            "THE POINT: still from 02:30, not 03:30, and now to 04:00",
            listOf("20240301T023000", "20240301T040000"),
            resized(),
        )
    }

    // ---- an end the second time a reading comes round ----

    @Test
    fun `one occurrence dropped an hour before the second time its end's reading comes round ends there`() {
        // Daily at 09:00 in London for an hour; the 27 October 2024
        // occurrence dropped on 01:15, the first, whose hour ends at 01:15
        // the second time round, 01:15 UTC, which 01:15 on London's clock
        // does not name, so it is written by its length.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20241020T090000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20241020T100000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val sunday = utc("2024-10-27T09:00:00Z")
        extra = listOf(
            sunday to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $sunday, "finish": ${sunday + 3_600},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.WEEK)
        model.anchor(LocalDate.of(2024, 10, 27))
        until { model.uiState.value.instances.any { it.start == sunday } }
        val said = said(model)
        val drop = utc("2024-10-27T00:15:00Z")
        model.move(model.uiState.value.instances.first { it.start == sunday }, drop, drop + 3_600, org.mochios.calendars.ui.editor.Scope.ONE)
        until { said.isNotEmpty() }
        val late = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")
            .map { it.asJsonObject.getAsJsonArray("properties").map { property -> property.asJsonObject } }
            .first { properties -> properties.any { it.get("name").asString == "RECURRENCE-ID" } }
        assertEquals(
            "THE POINT: for an hour, not until the first 01:15",
            listOf("20241027T011500", "PT3600S"),
            listOf("DTSTART", "DURATION").map { name -> late.first { it.get("name").asString == name }.get("value").asString },
        )
    }

    @Test
    fun `one occurrence that ends the second time its reading comes round dragged a day keeps its length, drawn so`() {
        // Daily in London from 01:30 to 02:30; the 27 October 2024 occurrence
        // runs from the first 01:30, 00:30 UTC, to the second, 01:30 UTC.
        // Dragged alone to the 28th, it runs from 01:30 to 02:30.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20241020T013000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20241020T023000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val sunday = utc("2024-10-27T00:30:00Z")
        extra = listOf(
            sunday to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $sunday, "finish": ${sunday + 3_600},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 10, 27))
        until { model.uiState.value.instances.any { it.start == sunday } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == sunday }, LocalDate.of(2024, 10, 28), org.mochios.calendars.ui.editor.Scope.ONE)
        val drawn = model.uiState.value.instances.first { it.event == "e1" && it.start < utc("2025-01-01T00:00:00Z") }.let { it.start to it.finish }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals("THE POINT: drawn from 01:30 to 02:30 UTC, an hour", utc("2024-10-28T01:30:00Z") to utc("2024-10-28T02:30:00Z"), drawn)
        val late = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")
            .map { it.asJsonObject.getAsJsonArray("properties").map { property -> property.asJsonObject } }
            .first { properties -> properties.any { it.get("name").asString == "RECURRENCE-ID" } }
        assertEquals(
            "THE POINT: written until 02:30, not until 01:30 again",
            listOf("20241028T013000", "20241028T023000"),
            listOf("DTSTART", "DTEND").map { name -> late.first { it.get("name").asString == name }.get("value").asString },
        )
    }

    // ---- a drop on a time the clocks skip ----

    @Test
    fun `a series dropped on a time the clocks skip goes to the reading it was dropped on, drawn so`() {
        // Daily at 09:00 in New York; the 10th's dragged in the week view
        // onto 02:30 that day, which the clocks skip, whose instant reads
        // 03:30 in summer time.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240301T090000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240301T100000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val days = listOf(utc("2024-03-10T13:00:00Z"), utc("2024-03-11T13:00:00Z"))
        extra = days.map { at ->
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}}"""
        }
        val model = model("America/New_York")
        model.view(CalendarsSection.WEEK)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.map { it.start }.containsAll(days) }
        val said = said(model)
        reading = CountDownLatch(1)
        val drop = utc("2024-03-10T07:30:00Z")
        model.move(
            model.uiState.value.instances.first { it.start == days[0] },
            Moved.Time(drop, drop + 3_600, java.time.LocalDateTime.of(2024, 3, 10, 2, 30)),
            org.mochios.calendars.ui.editor.Scope.ALL,
        )
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2025-01-01T00:00:00Z") }.map { it.start }.sorted()
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: the series at 02:30, not 03:30, the 11th's drawn at 02:30",
            listOf(listOf(drop, utc("2024-03-11T06:30:00Z")), "20240301T023000"),
            listOf(drawn, begins(written)),
        )
    }

    /**
     * Where the 10th's and 11th's occurrences of the same series are drawn
     * for a user in Panama, five hours behind UTC all year, the moment the
     * 10th's is dropped on a 02:30 row, 07:30 UTC, for all events, and what
     * the write gives as the series' start; the row is New York's where the
     * views show events in their own zones ([own]), and Panama's otherwise.
     */
    private fun rowed(own: Boolean): Pair<List<Long>, String?> {
        preferences = """{"zones": $own}"""
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240301T090000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240301T100000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val days = listOf(utc("2024-03-10T13:00:00Z"), utc("2024-03-11T13:00:00Z"))
        extra = days.map { at ->
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}}"""
        }
        val model = model("America/Panama")
        until { model.uiState.value.preferences.zones == own }
        model.view(CalendarsSection.WEEK)
        // The view's write answered before the drop, as it is long before a
        // user drags anything: its answer is the whole set, own zones kept.
        until { model.uiState.value.preferences.view == CalendarsSection.WEEK }
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.map { it.start }.containsAll(days) }
        val said = said(model)
        reading = CountDownLatch(1)
        val drop = utc("2024-03-10T07:30:00Z")
        model.move(
            model.uiState.value.instances.first { it.start == days[0] },
            Moved.Time(drop, drop + 3_600, java.time.LocalDateTime.of(2024, 3, 10, 2, 30)),
            org.mochios.calendars.ui.editor.Scope.ALL,
        )
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2025-01-01T00:00:00Z") }.map { it.start }.sorted()
        reading?.countDown()
        until { said.isNotEmpty() }
        return drawn to begins(written)
    }

    @Test
    fun `a series dropped on a row of the user's own clock moves by its own, whatever the row reads there`() {
        // 02:30 in Panama is 03:30 in New York, whose 02:30 that day the
        // clocks skip to the same instant.
        val (drawn, start) = rowed(own = false)
        assertEquals("THE POINT: the 11th's drawn at 03:30 in New York, not 02:30", listOf(utc("2024-03-10T07:30:00Z"), utc("2024-03-11T07:30:00Z")), drawn)
        assertEquals("THE POINT: the series at 03:30, not 02:30", "20240301T033000", start)
    }

    @Test
    fun `a series dropped on a row of its own clock goes to the reading it was dropped on, wherever the user is`() {
        val (drawn, start) = rowed(own = true)
        assertEquals("THE POINT: the 11th's drawn at 02:30 in New York, not 03:30", listOf(utc("2024-03-10T07:30:00Z"), utc("2024-03-11T06:30:00Z")), drawn)
        assertEquals("THE POINT: the series at 02:30, not 03:30", "20240301T023000", start)
    }

    // ---- an event dragged a day across a clock change ----

    /**
     * How long the [recurring] event in [zone] from [start] to [end] is drawn,
     * the moment its occurrence listed from [begins] to [finishes] is dragged
     * onto [day] by a user there, and how long its write then says it is.
     */
    private fun lasting(zone: String, start: String, end: String, recurring: Boolean, begins: Long, finishes: Long, day: LocalDate): List<Long> {
        weekly = recurring
        val rule = if (recurring) """, {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}""" else ""
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["$zone"]}, "value": "$start"},
            {"name": "DTEND", "params": {"TZID": ["$zone"]}, "value": "$end"}$rule
        ], "components": []}]"""
        extra = listOf(
            begins to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $begins, "finish": $finishes,
                "recurring": $recurring, "zone": {"start": "$zone", "finish": "$zone"}}""",
        )
        val model = model(zone)
        model.view(CalendarsSection.MONTH)
        model.anchor(day)
        until { model.uiState.value.instances.any { it.start == begins } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == begins }, day, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.event == "e1" && it.start < utc("2025-01-01T00:00:00Z") }
        reading?.countDown()
        until { said.isNotEmpty() }
        val master = com.google.gson.Gson().fromJson(
            com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")[0],
            org.mochios.android.sync.EventComponent::class.java,
        )
        return listOf(drawn.finish - drawn.start, org.mochios.calendars.ui.editor.draft(master, zone).let { it.finish - it.start })
    }

    @Test
    fun `an event dragged a day across a clock change is drawn as long as it is written`() {
        assertEquals(
            "THE POINT: eight hours overnight from 22:00 on 9 March 2024, when New York's clocks go forward, drawn and written",
            listOf(8 * 3_600L, 8 * 3_600L),
            lasting(
                "America/New_York",
                "20240302T220000",
                "20240303T060000",
                recurring = false,
                utc("2024-03-03T03:00:00Z"),
                utc("2024-03-03T11:00:00Z"),
                LocalDate.of(2024, 3, 9),
            ),
        )
    }

    @Test
    fun `a series dragged a day onto an hour the clocks read twice is drawn as long as it is written`() {
        assertEquals(
            "THE POINT: an hour from London's first 01:30 on 27 October 2024, drawn and written",
            listOf(3_600L, 3_600L),
            lasting(
                "Europe/London",
                "20241026T013000",
                "20241026T023000",
                recurring = true,
                utc("2024-10-26T00:30:00Z"),
                utc("2024-10-26T01:30:00Z"),
                LocalDate.of(2024, 10, 27),
            ),
        )
    }

    // ---- a series dragged a day from an occurrence its reading puts on another day ----

    /**
     * What dragging the occurrence of a daily series at [time] in [zone]
     * from [first] listed at [at], with [reading] where given, onto [day]
     * for all events writes as the series' start, for a [user] in that zone
     * or another, and where that occurrence is drawn the moment it is dropped.
     */
    private fun shifting(zone: String, first: String, time: String, at: Long, reading: String?, day: LocalDate, user: String = zone): Pair<String?, Long?> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["$zone"]}, "value": "${first}T$time"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val stated = reading?.let { """, "reading": "$it"""" }.orEmpty()
        extra = listOf(
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": $at,
                "recurring": true, "zone": {"start": "$zone", "finish": "$zone"}$stated}""",
        )
        val model = model(user)
        model.view(CalendarsSection.MONTH)
        model.anchor(day)
        until { model.uiState.value.instances.any { it.start == at } }
        val said = said(model)
        this.reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == at }, day, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.firstOrNull { it.event == "e1" && it.start < utc("2025-12-01T00:00:00Z") }?.start
        this.reading?.countDown()
        until { said.isNotEmpty() }
        return begins(written) to drawn
    }

    @Test
    fun `a series dragged a day on from an occurrence the clocks skip into the next day lands on the day it was dropped on`() {
        // Daily at 23:30 in Dhaka from 15 June 2009. Its clocks went from
        // 23:00 to midnight on the 19th, so the 19th's occurrence is drawn at
        // 00:30 on the 20th. Dropped on the 21st, it goes on at 23:30 on the
        // 21st, and is drawn there from the first frame: the series two days
        // on, not one.
        val (start, drawn) = shifting("Asia/Dhaka", "20090615", "233000", utc("2009-06-19T17:30:00Z"), "20090619T233000", LocalDate.of(2009, 6, 21))
        assertEquals("THE POINT: drawn at 23:30 on the 21st, not the 20th", utc("2009-06-21T16:30:00Z"), drawn)
        assertEquals("THE POINT: from the 17th, not the 16th", "20090617T233000", start)
    }

    @Test
    fun `a series dragged from an occurrence the clocks skip into the next day onto its own day stays where it is`() {
        // The same occurrence, drawn at 00:30 on the 20th, dropped on the
        // 19th, which has no 23:30 to be drawn at.
        val (start, drawn) = shifting("Asia/Dhaka", "20090615", "233000", utc("2009-06-19T17:30:00Z"), "20090619T233000", LocalDate.of(2009, 6, 19))
        assertEquals("THE POINT: drawn where it was, not on the 18th", utc("2009-06-19T17:30:00Z"), drawn)
        assertEquals("THE POINT: from the 15th still, not the 14th", "20090615T233000", start)
    }

    @Test
    fun `a series dragged a day on from an occurrence the clocks skip, drawn on the user's own clock, lands on the day it was dropped on`() {
        // The same occurrence, drawn at 18:30 on the 19th in London. Dropped
        // on the 20th, it goes on at 23:30 on the 20th in Dhaka, 17:30 on the
        // 20th in London: the series one day on, not two.
        val (start, drawn) = shifting(
            "Asia/Dhaka",
            "20090615",
            "233000",
            utc("2009-06-19T17:30:00Z"),
            "20090619T233000",
            LocalDate.of(2009, 6, 20),
            user = "Europe/London",
        )
        assertEquals("THE POINT: drawn at 17:30 on the 20th in London, not the 21st", utc("2009-06-20T16:30:00Z"), drawn)
        assertEquals("THE POINT: from the 16th, not the 17th", "20090616T233000", start)
    }

    /**
     * Where an event written at 23:30 on 19 June 2009 in Dhaka, drawn at 00:30
     * on the 20th, is drawn the moment it is dragged onto [day] alone by a
     * user there, once it is [resized] to an hour where asked, and what its
     * write then gives as its start. It is one of its own, or with [override]
     * the changed 19th occurrence of a daily series at 09:00.
     */
    private fun own(day: LocalDate, override: Boolean, resized: Boolean = false): Pair<Long, String?> {
        weekly = override
        val master = """{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Dhaka"]}, "value": "20090615T090000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}, """
        val replaced = """{"name": "RECURRENCE-ID", "params": {"TZID": ["Asia/Dhaka"]}, "value": "20090619T090000"},"""
        kept = """[${if (override) master else ""}{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"}, ${if (override) replaced else ""}
            {"name": "DTSTART", "params": {"TZID": ["Asia/Dhaka"]}, "value": "20090619T233000"}
        ], "components": []}]"""
        val start = utc("2009-06-19T17:30:00Z")
        val named = if (override) """, "exception": true, "occurrence": ${utc("2009-06-19T03:00:00Z")}""" else ""
        extra = listOf(
            start to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $start, "finish": $start,
                "recurring": $override, "zone": {"start": "Asia/Dhaka", "finish": "Asia/Dhaka"}, "reading": "20090619T233000"$named}""",
        )
        val model = model("Asia/Dhaka")
        model.view(CalendarsSection.MONTH)
        model.anchor(day)
        until { model.uiState.value.instances.any { it.start == start } }
        val said = said(model)
        reading = CountDownLatch(1)
        if (resized) {
            model.move(model.uiState.value.instances.first { it.start == start }, start, start + 3_600, org.mochios.calendars.ui.editor.Scope.ONE)
        }
        model.move(model.uiState.value.instances.first { it.start == start }, day, org.mochios.calendars.ui.editor.Scope.ONE)
        val drawn = model.uiState.value.instances.first { it.event == "e1" && it.start < utc("2025-12-01T00:00:00Z") }.start
        reading?.countDown()
        until { said.size == if (resized) 2 else 1 }
        return drawn to begins(written, if (override) "20090619" else null)
    }

    @Test
    fun `an event of its own written at a time the clocks skip dragged a day moves from its reading to the day it was dropped on`() {
        val (drawn, start) = own(LocalDate.of(2009, 6, 21), override = false)
        assertEquals("THE POINT: drawn at 23:30 on the 21st, not 00:30", utc("2009-06-21T16:30:00Z"), drawn)
        assertEquals("THE POINT: written at 23:30 on the 21st, not the 20th", "20090621T233000", start)
    }

    @Test
    fun `a changed occurrence written at a time the clocks skip dragged a day alone moves from its reading to the day it was dropped on`() {
        val (drawn, start) = own(LocalDate.of(2009, 6, 21), override = true)
        assertEquals("THE POINT: drawn at 23:30 on the 21st, not 00:30", utc("2009-06-21T16:30:00Z"), drawn)
        assertEquals("THE POINT: written at 23:30 on the 21st, not the 20th", "20090621T233000", start)
    }

    @Test
    fun `an event of its own written at a time the clocks skip, just resized, dragged a day moves from its reading still`() {
        for (override in listOf(false, true)) {
            assertEquals(
                "THE POINT: drawn at 23:30 on the 21st, not 00:30",
                utc("2009-06-21T16:30:00Z"),
                own(LocalDate.of(2009, 6, 21), override, resized = true).first,
            )
        }
    }

    /**
     * Daily at 00:30 in Havana from 1 March 2025, whose clocks went from
     * midnight to 01:00 on the 9th, drawn in Panama, five hours behind UTC
     * all year: at 00:30 until the 9th, and at 23:30 on the day before from
     * the 10th on.
     */
    @Test
    fun `a series dragged a day whose clock change carries it across the user's midnight lands on the day it was dropped on`() {
        // The 8th's dropped on the 10th: the 11th's 00:30 is drawn there.
        val (start, drawn) = shifting(
            "America/Havana",
            "20250301",
            "003000",
            utc("2025-03-08T05:30:00Z"),
            null,
            LocalDate.of(2025, 3, 10),
            user = "America/Panama",
        )
        assertEquals("THE POINT: drawn at 23:30 on the 10th in Panama, not the 9th", utc("2025-03-11T04:30:00Z"), drawn)
        assertEquals("THE POINT: three days on, not two", "20250304T003000", start)
    }

    @Test
    fun `one occurrence dragged a day whose clock change carries it across the user's midnight lands on the day it was dropped on`() {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/Havana"]}, "value": "20250301T003000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val eighth = utc("2025-03-08T05:30:00Z")
        extra = listOf(
            eighth to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $eighth, "finish": $eighth,
                "recurring": true, "zone": {"start": "America/Havana", "finish": "America/Havana"}}""",
        )
        val model = model("America/Panama")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2025, 3, 10))
        until { model.uiState.value.instances.any { it.start == eighth } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == eighth }, LocalDate.of(2025, 3, 10), org.mochios.calendars.ui.editor.Scope.ONE)
        val drawn = model.uiState.value.instances.first { it.event == "e1" && it.start < utc("2025-12-01T00:00:00Z") }.start
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals("THE POINT: drawn at 23:30 on the 10th in Panama, not the 9th", utc("2025-03-11T04:30:00Z"), drawn)
        assertEquals("THE POINT: written on the 11th in Havana, not the 10th", "20250311T003000", begins(written, "20250308"))
    }

    // ---- an all-day occurrence dragged from a midnight the clocks skip ----

    /**
     * What dragging alone the all-day occurrence of a daily series from 1
     * December 1994 that the listing gives at [at], dated [date], onto [day]
     * writes, for a user in [zone]: the RECURRENCE-ID of the override it
     * makes and that override's DTSTART.
     */
    private fun allday(zone: String, at: Long, date: String, day: LocalDate): List<String?> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "19941201"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "19941202"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        extra = listOf(
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 86_400},
                "allday": true, "date": "$date", "recurring": true}""",
        )
        val model = model(zone)
        model.view(CalendarsSection.MONTH)
        model.anchor(day)
        until { model.uiState.value.instances.any { it.start == at } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == at }, day, org.mochios.calendars.ui.editor.Scope.ONE)
        until { said.isNotEmpty() }
        val override = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")
            .map { it.asJsonObject.getAsJsonArray("properties").map { property -> property.asJsonObject } }
            .first { properties -> properties.any { it.get("name").asString == "RECURRENCE-ID" } }
        return listOf("RECURRENCE-ID", "DTSTART").map { name -> override.first { it.get("name").asString == name }.get("value").asString }
    }

    @Test
    fun `an all-day occurrence on a day whose midnight is the next day's dragged alone replaces the day the listing dates it`() {
        // Kiritimati's clocks skipped 31 December 1994 whole: its midnight and
        // the 1st's are one instant, 10:00 UTC on the 31st.
        assertEquals(
            "THE POINT: the 31st's replaced, as dated, not the 1st's",
            listOf("19941231", "19950103"),
            allday("Pacific/Kiritimati", utc("1994-12-31T10:00:00Z"), "1994-12-31", LocalDate.of(1995, 1, 3)),
        )
    }

    // ---- an event written in UTC, dragged across a change of clocks ----
    //
    // 14:00 UTC on Saturday 1 November 2025 is 10:00 in New York's summer
    // time. Its clocks go back on the 2nd, so 10:00 on Monday the 3rd is
    // 15:00 UTC.

    /**
     * Where the event written in UTC from 1 November, repeating daily where
     * [series] says so, is drawn the moment its occurrence that day is
     * dragged onto the 3rd for [scope], the read of the stored event held,
     * and what the write then gives as the DTSTART of the component that
     * replaces that occurrence, with no [replaced] the master's.
     */
    private fun universal(series: Boolean, scope: org.mochios.calendars.ui.editor.Scope, replaced: String? = null): Pair<List<Long>, String?> {
        weekly = series
        val rule = if (series) """, {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}""" else ""
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {}, "value": "20251101T140000Z"},
            {"name": "DTEND", "params": {}, "value": "20251101T150000Z"}$rule
        ], "components": []}]"""
        val days = if (series) listOf(utc("2025-11-01T14:00:00Z"), utc("2025-11-02T14:00:00Z")) else listOf(utc("2025-11-01T14:00:00Z"))
        extra = days.map { at ->
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 3_600},
                "recurring": $series, "zone": {"start": "UTC", "finish": "UTC"}}"""
        }
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2025, 11, 1))
        until { model.uiState.value.instances.map { it.start }.containsAll(days) }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == days[0] }, LocalDate.of(2025, 11, 3), scope)
        val first = model.uiState.value.instances
            .filter { it.event == "e1" && it.start < utc("2026-01-01T00:00:00Z") }.map { it.start }.sorted()
        reading?.countDown()
        until { said.isNotEmpty() }
        return first to begins(written, replaced)
    }

    @Test
    fun `one event written in UTC dragged across the clock change keeps its time on the user's clock, still written in UTC`() {
        assertEquals(
            "THE POINT: 10:00 on the 3rd in winter time, drawn and written, not 09:00",
            listOf(utc("2025-11-03T15:00:00Z")) to "20251103T150000Z",
            universal(series = false, org.mochios.calendars.ui.editor.Scope.ALL),
        )
    }

    @Test
    fun `one occurrence of a series written in UTC dragged alone across the clock change keeps its time on the user's clock`() {
        assertEquals(
            "THE POINT: 10:00 on the 3rd in winter time, not 09:00",
            "20251103T150000Z",
            universal(series = true, org.mochios.calendars.ui.editor.Scope.ONE, replaced = "20251101").second,
        )
    }

    @Test
    fun `a series written in UTC dragged whole across the clock change keeps its time on UTC's clock`() {
        assertEquals(
            "THE POINT: at 14:00 UTC, the clock it repeats on, drawn and written",
            listOf(utc("2025-11-03T14:00:00Z"), utc("2025-11-04T14:00:00Z")) to "20251103T140000Z",
            universal(series = true, org.mochios.calendars.ui.editor.Scope.ALL),
        )
    }

    @Test
    fun `an all-day occurrence on a day the clocks skip whole is placed by its date, not the day its start reads`() {
        // Kiritimati's clocks skipped 31 December 1994 whole: the server
        // lists that day's all-day occurrence from the 1st's midnight, 10:00
        // UTC on the 31st, and dates it the 31st.
        val kiritimati = ZoneId.of("Pacific/Kiritimati")
        val midnight = utc("1994-12-31T10:00:00Z")
        val model = model(kiritimati.id)
        val day = org.mochios.calendars.model.Instance(
            event = "e9", allday = true, date = "1994-12-31", start = midnight, finish = midnight + 86_400,
        )
        assertEquals(LocalDate.of(1995, 1, 1), Instant.ofEpochSecond(midnight).atZone(kiritimati).toLocalDate())
        assertEquals(
            "THE POINT: on the 31st alone, not the 1st",
            listOf(LocalDate.of(1994, 12, 31), LocalDate.of(1994, 12, 31), false, true),
            listOf(model.day(day), model.finish(day), model.covers(day, LocalDate.of(1995, 1, 1)), model.covers(day, LocalDate.of(1994, 12, 31))),
        )
    }

    // ---- a midnight or an hour the clocks skip or read twice ----
    //
    // Each is placed where the server places it, as RFC 5545 says: Havana's
    // skipped midnight on 10 March 2024 after the gap, at 01:00 that day, and
    // New York's skipped 02:00 on 8 March 2026 at 03:00 in summer time;
    // Amman's midnight on 30 October 2020 and London's 01:00 on 25 October
    // 2026, each of which comes round twice, the first time, in summer time.

    @Test
    fun `a day's range begins and ends at a midnight the clocks skip or read twice where the server places it`() {
        val havana = model("America/Havana")
        val amman = model("Asia/Amman")
        val day = { model: CalendarViewModel, date: LocalDate ->
            model.range(model.uiState.value.copy(view = CalendarsSection.DAY, anchor = date))
        }
        assertEquals(
            "THE POINT: an hour on in Havana, the first midnight in Amman, at both ends",
            listOf(utc("2024-03-10T05:00:00Z"), utc("2024-03-10T05:00:00Z"), utc("2020-10-29T21:00:00Z"), utc("2020-10-29T21:00:00Z")),
            listOf(
                day(havana, LocalDate.of(2024, 3, 10)).first,
                day(havana, LocalDate.of(2024, 3, 9)).second,
                day(amman, LocalDate.of(2020, 10, 30)).first,
                day(amman, LocalDate.of(2020, 10, 29)).second,
            ),
        )
    }

    @Test
    fun `a new event on a day whose working hours the clocks skip or read twice starts where the server places it`() {
        val york = model("America/New_York")
        val london = model()
        val hours = { model: CalendarViewModel, start: Int ->
            model.uiState.value.let { it.copy(preferences = it.preferences.copy(hours = org.mochios.calendars.model.Hours(start = start))) }
        }
        assertEquals(
            "THE POINT: 03:00 in New York's summer time, and London's 01:00 in summer time",
            listOf(utc("2026-03-08T07:00:00Z"), utc("2026-10-25T00:00:00Z")),
            listOf(
                york.creation(LocalDate.of(2026, 3, 8), hours(york, 2)),
                london.creation(LocalDate.of(2026, 10, 25), hours(london, 1)),
            ),
        )
    }

    /**
     * Where the preview draws the start of a block of 10:00 the day before
     * [day], dropped in the all-day band on [day], for a user in [zone].
     */
    private fun banded(zone: String, day: LocalDate): Long {
        val opens = day.minusDays(1).atTime(10, 0).atZone(ZoneId.of(zone)).toEpochSecond()
        extra = listOf(
            opens to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $opens, "finish": ${opens + 3_600}}""",
        )
        val model = model(zone)
        model.view(CalendarsSection.MONTH)
        model.anchor(day)
        until { model.uiState.value.instances.any { it.start == opens } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == opens }, Moved.Whole(day), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.allday && it.date == day.toString() }.start
        reading?.countDown()
        until { said.isNotEmpty() }
        return drawn
    }

    @Test
    fun `a block dropped in the band on a day whose midnight the clocks skip or read twice is drawn from where the server places it`() {
        assertEquals(
            "THE POINT: an hour on in Havana, the first midnight in Amman",
            listOf(utc("2024-03-10T05:00:00Z"), utc("2020-10-29T21:00:00Z")),
            listOf(banded("America/Havana", LocalDate.of(2024, 3, 10)), banded("Asia/Amman", LocalDate.of(2020, 10, 30))),
        )
    }

    @Test
    fun `an occurrence moved with this event is drawn as the override of the occurrence it was`() {
        weekly = true
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        val listed = model.uiState.value.instances.single()
        assertTrue(listed.recurring)
        model.move(listed, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ONE)
        val shown = model.uiState.value.instances.single()
        assertEquals(start + 3_600, shown.start)
        assertTrue("THE POINT: an override, as the write makes it", shown.exception)
        assertEquals("of the occurrence it was", start, shown.occurrence)
        assertFalse("a second drag may take it", shown.readonly)
        reading?.countDown()
        until { said.isNotEmpty() }
    }

    @Test
    fun `occurrences moved with this and following or all events are read-only until listed again`() {
        weekly = true
        val model = model()
        val said = said(model)
        val kinds = listOf(org.mochios.calendars.ui.editor.Scope.FOLLOWING, org.mochios.calendars.ui.editor.Scope.ALL)
        for ((index, scope) in kinds.withIndex()) {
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
    fun `an occurrence moved with this event and dragged again before it is listed again moves its override`() {
        weekly = true
        keeping = true
        val model = model()
        val said = said(model)
        reading = CountDownLatch(1)
        // Monday 5 October's 10:00 to 11:00, then, before that is written, on to 12:00.
        model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ONE)
        model.move(model.uiState.value.instances.single(), start + 7_200, start + 10_800, org.mochios.calendars.ui.editor.Scope.ONE)
        reading?.countDown()
        until { said.size == 2 }
        assertEquals(listOf(CalendarEvent.Moved, CalendarEvent.Moved), said)
        assertTrue(written, written.contains("\"value\":\"20261005T100000\""))
        assertTrue(written, written.contains("\"value\":\"20261005T120000\""))
        assertNull("THE POINT: no override of an 11:00 the series does not have: $written", begins(written, "20261005T110000"))
    }

    @Test
    fun `a move that fails shows where the server has it, though the range cannot be read again`() {
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        val said = said(model)
        lost = true
        failing = true
        val instance = model.uiState.value.instances.single()
        model.move(instance, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        assertEquals("drawn where it was dropped", start + 3_600, model.uiState.value.instances.single().start)
        until { said.isNotEmpty() }
        assertTrue(said.single() is CalendarEvent.Failed)
        assertEquals("THE POINT: where the server last listed it", start, model.uiState.value.instances.single().start)
    }

    /**
     * A drag made from where a first move drew the event, queued behind that
     * move, whose write is then refused: [first] moves [listed], or the
     * occurrence the range lists, and [then] drags what it drew. Answers
     * what the second move wrote.
     */
    private fun queued(
        listed: org.mochios.calendars.model.Instance? = null,
        first: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit,
        then: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit,
    ): String {
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        val said = said(model)
        reading = CountDownLatch(1)
        refusals = 1
        first(model, listed ?: model.uiState.value.instances.single())
        then(model, model.uiState.value.instances.single())
        reading?.countDown()
        until { said.size == 2 }
        assertTrue(said.first() is CalendarEvent.Failed)
        assertEquals(CalendarEvent.Moved, said.last())
        return written
    }

    /**
     * The DTSTART [written] gives the component that replaces an occurrence
     * on [replaced], the day a RECURRENCE-ID value begins with, or with none
     * the master's.
     */
    private fun begins(written: String, replaced: String? = null): String? {
        val components = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")
        val value = { component: com.google.gson.JsonObject, name: String ->
            component.getAsJsonArray("properties").map { it.asJsonObject }
                .firstOrNull { it.get("name").asString == name }?.get("value")?.asString
        }
        return components.map { it.asJsonObject }
            .firstOrNull { component ->
                val recurrence = value(component, "RECURRENCE-ID")
                if (replaced == null) recurrence == null else recurrence?.startsWith(replaced) == true
            }
            ?.let { component -> value(component, "DTSTART") }
    }

    @Test
    fun `a block dragged again behind a move that fails is written where it was dropped`() {
        val written = queued(
            first = { model, instance -> model.move(instance, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL) },
            then = { model, instance -> model.move(instance, start + 7_200, start + 10_800, org.mochios.calendars.ui.editor.Scope.ALL) },
        )
        assertEquals("THE POINT: 12:00, where it was dropped, not an hour on from where the server has it", "20261005T120000", begins(written))
    }

    @Test
    fun `an occurrence dragged again with this event behind a move that fails is written where it was dropped`() {
        weekly = true
        val written = queued(
            first = { model, instance -> model.move(instance, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ONE) },
            then = { model, instance -> model.move(instance, start + 7_200, start + 10_800, org.mochios.calendars.ui.editor.Scope.ONE) },
        )
        assertEquals("THE POINT: the override of the 5th at 12:00, where it was dropped", "20261005T120000", begins(written, "20261005"))
    }

    @Test
    fun `a chip dragged again behind a move that fails is written on the day it was dropped on`() {
        val written = queued(
            first = { model, instance -> model.move(instance, LocalDate.of(2026, 10, 6), org.mochios.calendars.ui.editor.Scope.ALL) },
            then = { model, instance -> model.move(instance, LocalDate.of(2026, 10, 8), org.mochios.calendars.ui.editor.Scope.ALL) },
        )
        assertEquals("THE POINT: Thursday the 8th, where it was dropped", "20261008T100000", begins(written))
    }

    @Test
    fun `a block dropped in the band again behind a move that fails is written from the day it was dropped on`() {
        val written = queued(
            first = { model, instance -> model.move(instance, Moved.Whole(LocalDate.of(2026, 10, 6)), org.mochios.calendars.ui.editor.Scope.ALL) },
            then = { model, instance -> model.move(instance, Moved.Whole(LocalDate.of(2026, 10, 8)), org.mochios.calendars.ui.editor.Scope.ALL) },
        )
        assertEquals("THE POINT: from Thursday the 8th", "20261008", begins(written))
    }

    @Test
    fun `a bar dropped in the grid behind a move that fails is written on the day it was dropped on`() {
        whole = true
        val midnight = LocalDate.of(2026, 10, 8).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()
        val bar = org.mochios.calendars.model.Instance(
            event = "e1", calendar = "c1", start = midnight, finish = midnight + 86_400, allday = true, date = "2026-10-08",
        )
        val written = queued(
            listed = bar,
            first = { model, instance -> model.move(instance, LocalDate.of(2026, 10, 9), org.mochios.calendars.ui.editor.Scope.ALL) },
            then = { model, instance -> model.move(instance, Moved.Timed(LocalDate.of(2026, 10, 11), 11.25f), org.mochios.calendars.ui.editor.Scope.ALL) },
        )
        assertEquals("THE POINT: 11:15 on Sunday the 11th, where it was dropped", "20261011T111500", begins(written))
    }

    @Test
    fun `a listing that lands while the move is written keeps it where it was dropped, and one after lets it go`() {
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        val said = said(model)
        reading = CountDownLatch(1)
        val instance = model.uiState.value.instances.single()
        model.move(instance, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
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

    @Test
    fun `a series moved with all events is drawn moved in a month read while it is written`() {
        weekly = true
        // Monday 14 December 2020 10:00: only that December's listing holds
        // it, neither October 2026's nor that of the month the view opens on,
        // today's.
        later = LocalDate.of(2020, 12, 14).atTime(10, 0).atZone(london).toEpochSecond()
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.any { it.start == start } }
        val said = said(model)
        reading = CountDownLatch(1)
        val listed = model.uiState.value.instances.first { it.start == start }
        assertTrue("not held at the drop", model.uiState.value.instances.none { it.start == later })
        model.move(listed, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        model.anchor(LocalDate.of(2020, 12, 14))
        until { listings().any { it.requestUrl?.queryParameter("start")?.toLongOrNull()?.let { from -> from <= later } == true } }
        settle()
        val december = model.uiState.value.instances.filter { it.event == "e1" && it.start in later - 86_400..later + 86_400 }
        assertEquals("THE POINT: drawn an hour on, where the write will put it", listOf(later + 3_600), december.map { it.start })
        assertTrue("and read-only until it is listed again", december.single().readonly)
        reading?.countDown()
        until { said.isNotEmpty() }
    }

    @Test
    fun `a second drag from where a failed move drew an occurrence still hides where that move took it from`() {
        weekly = true
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.isNotEmpty() }
        val said = said(model)
        reading = CountDownLatch(1)
        refusals = 1
        stall = CountDownLatch(1)
        // Monday 5 October's 10:00 to 11:00 alone, then, before that is
        // written, that one and those after it on to 12:00; the first write fails.
        model.move(model.uiState.value.instances.single(), start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ONE)
        model.move(model.uiState.value.instances.single(), start + 7_200, start + 10_800, org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        reading?.countDown()
        until { said.any { it is CalendarEvent.Failed } }
        settle()
        assertEquals(
            "THE POINT: not at 10:00 as well, which the first move took it from",
            listOf(start + 7_200),
            model.uiState.value.instances.filter { it.event == "e1" }.map { it.start },
        )
        stall?.countDown()
        until { said.size == 2 }
    }

    @Test
    fun `a drag of an occurrence a failed move drew another onto leaves what that move took to show again`() {
        weekly = true
        // Monday 12 October 10:00, a week on, the series' next occurrence.
        later = start + 7 * 86_400
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.count { it.event == "e1" } == 2 }
        val said = said(model)
        reading = CountDownLatch(1)
        refusals = 1
        stall = CountDownLatch(1)
        // The 5th's occurrence alone onto the 12th's start; then, before that
        // is written, the 12th's own occurrence on two hours. The first write fails.
        model.move(model.uiState.value.instances.first { it.start == start }, later, later + 3_600, org.mochios.calendars.ui.editor.Scope.ONE)
        val own = model.uiState.value.instances.first { it.start == later && !it.exception }
        model.move(own, later + 7_200, later + 10_800, org.mochios.calendars.ui.editor.Scope.ONE)
        reading?.countDown()
        until { said.any { it is CalendarEvent.Failed } }
        settle()
        assertTrue(
            "THE POINT: the 5th's occurrence is back where the server has it: the second drag was of another occurrence at that start",
            model.uiState.value.instances.any { it.event == "e1" && it.start == start },
        )
        stall?.countDown()
        until { said.size == 2 }
    }

    // ---- calendar actions ----

    private fun said(model: CalendarViewModel): MutableList<CalendarEvent> {
        val said = mutableListOf<CalendarEvent>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { said += it } }
        scopes += scope
        return said
    }

    @Test
    fun `a rename says it is done and only then closes its dialog`() {
        val model = model()
        val said = said(model)
        var closed = false
        model.rename("c1", "Family") { closed = true }
        assertTrue(model.working.value)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Done(R.string.calendars_renamed), said.single())
        assertTrue(closed)
        assertFalse(model.working.value)
    }

    @Test
    fun `a rename that fails says why and leaves its dialog open`() {
        refusing = true
        val model = model()
        val said = said(model)
        var closed = false
        model.rename("c1", "Family") { closed = true }
        until { said.isNotEmpty() }
        assertTrue(said.single() is CalendarEvent.Failed)
        assertFalse(closed)
    }

    @Test
    fun `removing a subscription says it is removed, and deleting a calendar says deleted`() {
        val model = model()
        val said = said(model)
        model.remove(org.mochios.calendars.model.Calendar(id = "c2", name = "Holidays", kind = org.mochios.calendars.model.Calendar.KIND_SUBSCRIPTION))
        until { said.size == 1 }
        model.remove(org.mochios.calendars.model.Calendar(id = "c2", name = "Work"))
        until { said.size == 2 }
        assertEquals(
            listOf(CalendarEvent.Done(R.string.calendars_removed), CalendarEvent.Done(R.string.calendars_deleted)),
            said,
        )
    }

    @Test
    fun `a calendar made, subscribed to or linked is said on the calendar it returns to`() {
        assertEquals(R.string.calendars_created, CalendarsApp.said(CalendarsApp.CALENDAR))
        assertEquals(R.string.calendars_subscribed, CalendarsApp.said(CalendarsApp.SUBSCRIBED))
        assertEquals(R.string.calendars_linked, CalendarsApp.said(CalendarsApp.LINKED))
        // So is an event made, which the editor leaves the calendar to say.
        assertEquals(R.string.calendars_event_created, CalendarsApp.said(CalendarsApp.CREATED))
    }

    // ---- reminders ----

    private fun opened(model: CalendarViewModel): MutableList<CalendarEvent.Open> {
        val seen = mutableListOf<CalendarEvent.Open>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch { model.events.collect { if (it is CalendarEvent.Open) seen += it } }
        scopes += scope
        return seen
    }

    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun quiet() = scopes.forEach { it.cancel() }

    @Test
    fun `a reminder opens the day it falls on, then its occurrence`() {
        val model = model()
        val seen = opened(model)
        model.remind("e1", start, LocalDate.of(2026, 10, 5))
        assertEquals(CalendarsSection.DAY, model.uiState.value.view)
        assertEquals(LocalDate.of(2026, 10, 5), model.uiState.value.anchor)
        until { seen.isNotEmpty() }
        assertEquals("e1", seen.single().instance.event)
    }

    @Test
    fun `a reminder whose calendar is hidden shows that calendar, then opens the occurrence`() {
        holding = "c2"
        VisibilityStore.hidden(context, setOf("c2"))
        val model = model()
        val seen = opened(model)
        model.remind("e1", start, LocalDate.of(2026, 10, 5))
        until { seen.isNotEmpty() }
        assertNotNull(seen.single().instance)
        assertFalse("c2" in VisibilityStore.hidden(context))
    }

    // ---- the day it opens on ----

    @Test
    fun `it opens on today where the user is, not where the phone's clock is`() {
        // Twenty-six hours apart, so the two are never on the same date.
        val east = ZoneId.of("Etc/GMT-14")
        val default = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Etc/GMT+12"))
        try {
            val viewer = object : org.mochios.calendars.di.Viewer {
                override fun zone(): String = east.id
                override fun week(): Int = 1
                override suspend fun server(): String = "https://example.org"
            }
            val before = LocalDate.now(east)
            val model = CalendarViewModel(context, repository, viewer)
            val after = LocalDate.now(east)
            assertTrue(model.uiState.value.anchor == before || model.uiState.value.anchor == after)
            assertEquals(model.uiState.value.anchor, model.uiState.value.focus)
        } finally {
            java.util.TimeZone.setDefault(default)
        }
    }

    // ---- a reply that lands after the state has moved on ----

    @Test
    fun `saving the view keeps what changed while it was saved`() {
        val model = model()
        val saved = CountDownLatch(1)
        saving = saved
        model.view(CalendarsSection.LIST)
        until { asked.any { it.path.orEmpty().endsWith("-/preferences/set") } }
        val day = LocalDate.of(2026, 10, 5)
        model.anchor(day)
        until { model.uiState.value.fetched == day && model.uiState.value.instances.isNotEmpty() }
        saved.countDown()
        until { model.uiState.value.preferences.view == "list" }
        assertEquals(day, model.uiState.value.anchor)
        assertEquals(day, model.uiState.value.fetched)
        assertEquals(listOf("e1"), model.uiState.value.instances.map { it.event })
    }

    @Test
    fun `a later page keeps what changed while it was read`() {
        val day = LocalDate.of(2026, 10, 5)
        last = day.plusDays(200).atStartOfDay(london).toEpochSecond()
        val model = model()
        model.view(CalendarsSection.LIST)
        until { model.uiState.value.preferences.view == "list" }
        model.anchor(day)
        until { model.uiState.value.fetched == day && !model.uiState.value.isLoading }
        val read = CountDownLatch(1)
        paging = read
        held = day.plusDays(1).atStartOfDay(london).toEpochSecond()
        model.later()
        until { listings().any { (it.requestUrl?.queryParameter("start")?.toLongOrNull() ?: 0) >= held } }
        model.search("stand")
        read.countDown()
        until { model.uiState.value.latest == 1 && !model.uiState.value.paging }
        assertEquals("stand", model.uiState.value.search)
        assertEquals(listOf("e1", "e2"), model.uiState.value.instances.map { it.event })
    }

    @Test
    fun `a later page read for another day is dropped`() {
        val day = LocalDate.of(2026, 10, 5)
        last = day.plusDays(200).atStartOfDay(london).toEpochSecond()
        val model = model()
        model.view(CalendarsSection.LIST)
        until { model.uiState.value.preferences.view == "list" }
        model.anchor(day)
        until { model.uiState.value.fetched == day && !model.uiState.value.isLoading }
        val read = CountDownLatch(1)
        paging = read
        held = day.plusDays(1).atStartOfDay(london).toEpochSecond()
        model.later()
        until { listings().any { (it.requestUrl?.queryParameter("start")?.toLongOrNull() ?: 0) >= held } }
        // A day well before the held page: its own first page comes back at once.
        val earlier = day.minusYears(2)
        model.anchor(earlier)
        until { model.uiState.value.fetched == earlier && !model.uiState.value.isLoading }
        read.countDown()
        // Nothing changes when the page is dropped, so there is nothing to wait on.
        settle()
        assertEquals(earlier, model.uiState.value.anchor)
        assertEquals(0, model.uiState.value.latest)
        assertFalse(model.uiState.value.instances.any { it.event == "e2" })
    }

    /** Landing after Today, the page moved the list's first day and the list jumped back to it. */
    @Test
    fun `an earlier page still being read when the list is sent back to its anchor is dropped`() {
        val day = LocalDate.of(2026, 10, 5)
        first = day.minusYears(1).atStartOfDay(london).toEpochSecond()
        val model = model()
        model.view(CalendarsSection.LIST)
        until { model.uiState.value.preferences.view == "list" }
        model.anchor(day)
        until { model.uiState.value.fetched == day && !model.uiState.value.isLoading }
        val read = CountDownLatch(1)
        paging = read
        held = 0
        val before = listings().size
        model.earlier()
        until { listings().size > before }
        // Today, as the date panel's pick of the day the list is on does.
        model.anchor(day)
        read.countDown()
        until { !model.uiState.value.paging }
        assertEquals(0, model.uiState.value.earliest)
        assertFalse(model.uiState.value.instances.any { it.event == "e2" })
    }

    /**
     * Failing after Today, a page the list no longer wanted stopped it paging
     * either way until Retry, its error at the foot of a list back on today.
     */
    @Test
    fun `an earlier page that fails once the list is sent back to its anchor stalls nothing, one it still wants does`() {
        val day = LocalDate.of(2026, 10, 5)
        first = day.minusYears(1).atStartOfDay(london).toEpochSecond()
        val model = model()
        model.view(CalendarsSection.LIST)
        until { model.uiState.value.preferences.view == "list" }
        model.anchor(day)
        until { model.uiState.value.fetched == day && !model.uiState.value.isLoading }
        val read = CountDownLatch(1)
        paging = read
        held = 0
        failing = true
        val before = listings().size
        model.earlier()
        until { listings().size > before }
        model.anchor(day)
        read.countDown()
        until { !model.uiState.value.paging }
        assertNull(model.uiState.value.stalled)
        paging = null
        model.earlier()
        until { model.uiState.value.stalled != null }
        assertFalse(model.uiState.value.stalled!!.forward)
        assertFalse(model.uiState.value.paging)
    }

    /**
     * A reading of the list clears its stall as it starts but changes its
     * range only as it lands, so a page failing in between stalled the list
     * the reading then brought, its Retry at the foot.
     */
    @Test
    fun `an earlier page that fails while the list is being read again stalls nothing`() {
        val day = LocalDate.of(2026, 10, 5)
        first = day.minusYears(1).atStartOfDay(london).toEpochSecond()
        val model = model()
        model.view(CalendarsSection.LIST)
        until { model.uiState.value.preferences.view == "list" }
        model.anchor(day)
        until { model.uiState.value.fetched == day && !model.uiState.value.isLoading }
        val read = CountDownLatch(1)
        paging = read
        held = 0
        failing = true
        val before = listings().size
        model.earlier()
        until { listings().size > before }
        // Read again, keeping the pages held, as a refresh does: its listing
        // is held with the page's.
        model.load(reset = false)
        until { listings().size > before + 1 }
        read.countDown()
        until { !model.uiState.value.paging && model.uiState.value.stale != null }
        assertNull(model.uiState.value.stalled)
    }

    // ---- a series move's preview ----

    /** The same hour as [start] on day [day] of October. */
    private fun october(day: Int, hour: Int = 10) = LocalDate.of(2026, 10, day).atTime(hour, 0).atZone(london).toEpochSecond()

    /** A listed occurrence of the stand-up from [from] for an hour; an override when it [replaces] an occurrence. */
    private fun occurrence(from: Long, replaces: Long? = null, event: String = "e1") =
        """{"event": "$event", "calendar": "c1", "summary": "Stand-up", "start": $from, "finish": ${from + 3_600},
            "recurring": true${replaces?.let { """, "exception": true, "occurrence": $it""" } ?: ""}}"""

    @Test
    fun `a series moved with this and following lets go of its preview as soon as the month read after the save lands`() {
        weekly = true
        later = october(12)
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.count { it.event == "e1" } == 2 }
        val said = said(model)
        // Once cut, the 5th's stays e1's and the 12th's on is e3's, an hour on.
        following = listOf(occurrence(start), occurrence(october(12, 11), event = "e3")).joinToString(",")
        // The next month's read waits, so only the month shown lands.
        val next = CountDownLatch(1)
        paging = next
        held = october(15)
        val waiting = { listings().count { (it.requestUrl?.queryParameter("start")?.toLongOrNull() ?: 0) >= held } }
        val before = waiting()
        val twelfth = model.uiState.value.instances.first { it.start == later }
        model.move(twelfth, october(12, 11), october(12, 12), org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        // The months read on the save's own announcement: the next one waits,
        // and the one shown lands.
        until { waiting() > before }
        settle()
        val drawn = model.uiState.value.instances
        assertTrue("THE POINT: the preview has gone with the month that holds the move: $drawn", drawn.none { it.readonly })
        assertEquals("drawn once, as e3's", listOf("e3"), drawn.filter { it.start == october(12, 11) }.map { it.event })
        next.countDown()
    }

    @Test
    fun `a series moved whole draws each override at the place the save moves it to`() {
        weekly = true
        // The 12th's moved to Tuesday the 13th at 14:00, and the 19th's as listed.
        extra = listOf(
            october(13, 14) to occurrence(october(13, 14), replaces = october(12)),
            october(19) to occurrence(october(19)),
        )
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.count { it.event == "e1" } == 3 }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == start }, LocalDate.of(2026, 10, 12), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" }
        assertEquals(
            "THE POINT: the 5th's on the 12th and the 13th's override on the 20th, not one of them dropped for sharing the 12th's place",
            listOf(october(12), october(20, 14), october(26)),
            drawn.map { it.start },
        )
        assertEquals("the override known by the 19th's place, where the save moves it", october(19), drawn.first { it.exception }.occurrence)
        reading?.countDown()
        until { said.isNotEmpty() }
    }

    @Test
    fun `an occurrence moved with this and following onto one the move leaves draws both`() {
        weekly = true
        later = october(12)
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.count { it.event == "e1" } == 2 }
        val said = said(model)
        reading = CountDownLatch(1)
        lost = true
        // The 12th's, and those after it, back a week onto the 5th's place.
        model.move(model.uiState.value.instances.first { it.start == later }, LocalDate.of(2026, 10, 5), org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.start == start }
        assertEquals("THE POINT: the 5th's, which the cut leaves, and the 12th's on it, read-only", listOf(false, true), drawn.map { it.readonly }.sorted())
        reading?.countDown()
        until { said.isNotEmpty() }
    }

    @Test
    fun `a drag of the occurrence a failed this event move drew another beside does not hide what that move took`() {
        weekly = true
        later = october(12)
        val model = model()
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.count { it.event == "e1" } == 2 }
        val said = said(model)
        reading = CountDownLatch(1)
        refusals = 1
        stall = CountDownLatch(1)
        // The 5th's alone onto the 12th's start; then, before that is written,
        // the 12th's own two hours on. The first write is refused.
        model.move(model.uiState.value.instances.first { it.start == start }, later, later + 3_600, org.mochios.calendars.ui.editor.Scope.ONE)
        val twelfth = model.uiState.value.instances.first { it.start == later && !it.exception }
        model.move(twelfth, later + 7_200, later + 10_800, org.mochios.calendars.ui.editor.Scope.ONE)
        reading?.countDown()
        until { said.any { it is CalendarEvent.Failed } }
        settle()
        assertTrue(
            "THE POINT: the 5th's is drawn where the server has it again, as the second drag took the 12th's own",
            model.uiState.value.instances.any { it.event == "e1" && it.start == start },
        )
        stall?.countDown()
        until { said.size == 2 }
    }

    // ---- a series dragged to another weekday ----
    //
    // The server counts only the starts a rule gives, so a series dragged to
    // another weekday takes its rule's weekdays along, and is drawn where
    // its new rule puts each occurrence.

    /** The `RRULE` of the first component in [part] of the [written] body. */
    private fun ruled(written: String, part: String = "components"): String? =
        com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray(part)[0].asJsonObject
            .getAsJsonArray("properties").map { it.asJsonObject }
            .firstOrNull { it.get("name").asString == "RRULE" }?.get("value")?.asString

    /**
     * A London series at 10:00 by [rule] from [first], `yyyyMMdd`, listed at
     * [days] in the month view of [anchor], whose first [move] drags: where
     * its occurrences are drawn the moment it is dropped, the read of the
     * stored event held, then once it is read, the write held, and what the
     * write sends.
     */
    private fun weekdays(
        rule: String,
        first: String,
        days: List<Long>,
        anchor: LocalDate,
        move: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit,
    ): Triple<List<Long>, List<Long>, String> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "${first}T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "${first}T110000"},
            {"name": "RRULE", "params": {}, "value": "$rule"}
        ], "components": []}]"""
        extra = days.map { at ->
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 3_600},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}"""
        }
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(anchor)
        until { model.uiState.value.instances.map { it.start }.containsAll(days) }
        val starts = { model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2026-01-01T00:00:00Z") }.map { it.start }.sorted() }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        move(model, model.uiState.value.instances.first { it.start == days[0] })
        val dropped = starts()
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") || it.path.orEmpty().contains("/-/events/split") } }
        val read = starts()
        writes?.countDown()
        until { written.isNotEmpty() }
        return Triple(dropped, read, written)
    }

    @Test
    fun `a series dragged whole to another weekday is written with its weekdays moved, and drawn where they put it`() {
        // Mondays and Wednesdays from Monday 7 October 2024; the 14th's
        // dragged to Tuesday the 15th.
        val (dropped, read, sent) = weekdays(
            "FREQ=WEEKLY;BYDAY=MO,WE",
            "20241007",
            listOf(utc("2024-10-14T09:00:00Z"), utc("2024-10-16T09:00:00Z")),
            LocalDate.of(2024, 10, 14),
        ) { model, monday -> model.move(monday, LocalDate.of(2024, 10, 15), org.mochios.calendars.ui.editor.Scope.ALL) }
        val drawn = listOf(utc("2024-10-15T09:00:00Z"), utc("2024-10-17T09:00:00Z"))
        assertEquals(
            "THE POINT: Tuesdays and Thursdays from the 8th, drawn so",
            listOf(drawn, drawn, "20241008T100000", "FREQ=WEEKLY;BYDAY=TU,TH"),
            listOf(dropped, read, begins(sent), ruled(sent)),
        )
    }

    @Test
    fun `a series cut by dragging an occurrence to another weekday goes on with its weekdays moved`() {
        // Mondays from Monday 7 October 2024; the 21st's dragged to Tuesday
        // the 22nd for it and those after it.
        val (dropped, _, sent) = weekdays(
            "FREQ=WEEKLY;BYDAY=MO",
            "20241007",
            listOf(utc("2024-10-21T09:00:00Z"), utc("2024-10-28T10:00:00Z")),
            LocalDate.of(2024, 10, 21),
        ) { model, monday -> model.move(monday, LocalDate.of(2024, 10, 22), org.mochios.calendars.ui.editor.Scope.FOLLOWING) }
        assertEquals(
            "THE POINT: Mondays until the cut, Tuesdays from the 22nd, drawn so",
            listOf(
                listOf(utc("2024-10-22T09:00:00Z"), utc("2024-10-29T10:00:00Z")),
                "FREQ=WEEKLY;BYDAY=MO;UNTIL=20241021T085959Z",
                "20241022T100000",
                "FREQ=WEEKLY;BYDAY=TU",
            ),
            listOf(dropped, ruled(sent), starting(sent, "following"), ruled(sent, "following")),
        )
    }

    @Test
    fun `a series dragged whole off its ordinal weekday is drawn on the days its new rule gives once the event is read`() {
        // The 2nd Tuesday of each month from 14 January 2025, dragged to
        // Wednesday the 15th, the 3rd: February's lands on the 19th, its 3rd
        // Wednesday, not the 12th, the day after its 2nd Tuesday.
        val (dropped, read, sent) = weekdays(
            "FREQ=MONTHLY;BYDAY=2TU",
            "20250114",
            listOf(utc("2025-01-14T10:00:00Z"), utc("2025-02-11T10:00:00Z")),
            LocalDate.of(2025, 1, 14),
        ) { model, tuesday -> model.move(tuesday, LocalDate.of(2025, 1, 15), org.mochios.calendars.ui.editor.Scope.ALL) }
        assertEquals(
            "THE POINT: the 12th until the event is read, then the 19th, where the write puts it",
            listOf(
                listOf(utc("2025-01-15T10:00:00Z"), utc("2025-02-12T10:00:00Z")),
                listOf(utc("2025-01-15T10:00:00Z"), utc("2025-02-19T10:00:00Z")),
                "20250115T100000",
                "FREQ=MONTHLY;BYDAY=3WE",
            ),
            listOf(dropped, read, begins(sent), ruled(sent)),
        )
    }

    // ---- where the write puts what a series move covers ----

    /** The stand-up's occurrence at [day], an hour long, as a London listing gives it, [more] its further fields. */
    private fun standup(day: Long, summary: String = "Stand-up", more: String = "") =
        """{"event": "e1", "calendar": "c1", "summary": "$summary", "start": $day, "finish": ${day + 3_600},
            "recurring": true$more, "zone": {"start": "Europe/London", "finish": "Europe/London"}}"""

    @Test
    fun `a series dragged whole off its ordinal weekday draws a moved override where the write puts it`() {
        // The 2nd Tuesday from 14 January 2025, February's moved to 14:00
        // that day; the 14th dragged to Wednesday the 15th, the 3rd: the
        // write puts February's override beside the 3rd Wednesday, the 19th.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20250114T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20250114T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY;BYDAY=2TU"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20250211T100000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20250211T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20250211T150000"}
        ], "components": []}]"""
        val january = utc("2025-01-14T10:00:00Z")
        val late = utc("2025-02-11T14:00:00Z")
        extra = listOf(
            january to standup(january),
            late to standup(late, "Late", """, "exception": true, "occurrence": ${utc("2025-02-11T10:00:00Z")}"""),
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2025, 1, 14))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(january, late)) }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == january }, LocalDate.of(2025, 1, 15), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.exception }.map { listOf(it.start, it.replaced) }
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals("the write puts it on the 19th", "20250219T140000", begins(written, "20250219"))
        assertEquals(
            "THE POINT: drawn at 14:00 on the 19th, replacing its 10:00, where the write puts it, not the 12th",
            listOf(listOf(utc("2025-02-19T14:00:00Z"), utc("2025-02-19T10:00:00Z"))),
            drawn,
        )
    }

    @Test
    fun `a series dragged whole onto a fifth weekday draws nothing in a month that has none`() {
        // The 4th Tuesday from 22 October 2024 dragged a week on, to the
        // 29th, the 5th: November has four Tuesdays, so the write gives it none.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20241022T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20241022T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY;BYDAY=4TU"}
        ], "components": []}]"""
        val october = utc("2024-10-22T09:00:00Z")
        val november = utc("2024-11-26T10:00:00Z")
        extra = listOf(october to standup(october), november to standup(november))
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 10, 22))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(october, november)) }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == october }, LocalDate.of(2024, 10, 29), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2026-01-01T00:00:00Z") }.map { it.start }.sorted()
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals("the write: the 5th Tuesday", "FREQ=MONTHLY;BYDAY=5TU", ruled(written))
        assertEquals(
            "THE POINT: the 29th alone, not November's moved a week on to 3 December, which the write gives no occurrence",
            listOf(utc("2024-10-29T10:00:00Z")),
            drawn,
        )
    }

    @Test
    fun `a series dragged whole off its ordinal weekday draws an occurrence the clocks skip at its reading on the day its new rule gives`() {
        // The 2nd Sunday at 02:30 in New York from 11 February 2024; March's,
        // the 10th, is at a reading the clocks skip, listed at 03:30 in
        // summer time, 07:30 UTC. The 11th dragged to Thursday the 15th, the
        // 3rd: March's lands on the 21st, its 3rd Thursday, at 02:30, 06:30
        // UTC, not on the 14th at 03:30.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240211T023000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240211T033000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY;BYDAY=2SU"}
        ], "components": []}]"""
        val february = utc("2024-02-11T07:30:00Z")
        val march = utc("2024-03-10T07:30:00Z")
        val york = """"zone": {"start": "America/New_York", "finish": "America/New_York"}"""
        extra = listOf(
            february to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $february, "finish": ${february + 3_600}, "recurring": true, $york}""",
            march to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $march, "finish": ${march + 3_600}, "recurring": true,
                "reading": "20240310T023000", $york}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 2, 11))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(february, march)) }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == february }, LocalDate.of(2024, 2, 15), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2026-01-01T00:00:00Z") }.map { it.start }.sorted()
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals("the write: the 3rd Thursday", "FREQ=MONTHLY;BYDAY=3TH", ruled(written))
        assertEquals(
            "THE POINT: March's on the 21st at 02:30, where the write puts it",
            listOf(utc("2024-02-15T07:30:00Z"), utc("2024-03-21T06:30:00Z")),
            drawn,
        )
    }

    // ---- an override dragged or resized for all events ----

    /** The DTEND [written] gives the component that replaces an occurrence on [replaced], or with none the master's. */
    private fun closes(written: String, replaced: String?): String? =
        com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components").map { it.asJsonObject }
            .map { component -> component.getAsJsonArray("properties").map { it.asJsonObject } }
            .firstOrNull { properties ->
                val recurrence = properties.firstOrNull { it.get("name").asString == "RECURRENCE-ID" }?.get("value")?.asString
                if (replaced == null) recurrence == null else recurrence?.startsWith(replaced) == true
            }
            ?.firstOrNull { it.get("name").asString == "DTEND" }?.get("value")?.asString

    /**
     * The stand-up weekly from Monday 5 October 2026 at 10:00 for an hour,
     * the 12th's moved to 14:00 on Tuesday the 13th for two hours, listed with
     * the 19th's in the month view, made all day with [allday]: the model,
     * with the 13th's override as listed.
     */
    private fun lengthened(allday: Boolean = false): Pair<CalendarViewModel, org.mochios.calendars.model.Instance> {
        weekly = true
        val nineteenth = utc("2026-10-19T00:00:00Z")
        val whole = """, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261019T100000"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261019"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261020"}
        ], "components": []}"""
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261005T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261005T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261012T100000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261013T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261013T160000"}
        ], "components": []}${if (allday) whole else ""}]"""
        val late = october(13, 14)
        val away = """{"event": "e1", "calendar": "c1", "summary": "Away", "start": $nineteenth, "finish": ${nineteenth + 86_400}, "allday": true,
            "date": "2026-10-19", "recurring": true, "exception": true, "occurrence": ${october(19)}}"""
        val last = if (allday) nineteenth else october(19)
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 7_200}, "recurring": true,
                "exception": true, "occurrence": ${october(12)}, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
            last to if (allday) away else standup(october(19)),
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(start, late, last)) }
        return model to model.uiState.value.instances.first { it.start == late }
    }

    /** Each of the stand-up's occurrences drawn, start and end, in order. */
    private fun spans(model: CalendarViewModel) =
        model.uiState.value.instances.filter { it.event == "e1" }.sortedBy { it.start }.map { listOf(it.start, it.finish) }

    @Test
    fun `an override dragged for all events moves the series by as far, at its own length, and the override at its own`() {
        val (model, late) = lengthened()
        reading = CountDownLatch(1)
        // Dragged an hour on, to 15:00 until 17:00.
        model.move(late, late.start + 3_600, late.start + 10_800, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = spans(model)
        reading?.countDown()
        until { written.isNotEmpty() }
        assertEquals(
            "THE POINT: the series an hour on and an hour long, the override two hours long, an hour on",
            listOf("20261005T110000", "20261005T120000", "20261013T150000", "20261013T170000"),
            listOf(begins(written), closes(written, null), begins(written, "20261012"), closes(written, "20261012")),
        )
        assertEquals(
            "drawn so",
            listOf(listOf(october(5, 11), october(5, 12)), listOf(october(13, 15), october(13, 17)), listOf(october(19, 11), october(19, 12))),
            drawn,
        )
    }

    @Test
    fun `an override resized for all events lengthens the series by as much, and leaves every override as it is`() {
        val (model, late) = lengthened()
        reading = CountDownLatch(1)
        // Resized an hour longer, to 17:00.
        model.move(late, late.start, late.start + 10_800, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = spans(model)
        reading?.countDown()
        until { written.isNotEmpty() }
        assertEquals(
            "THE POINT: the series two hours long from 10:00, the override as it was",
            listOf("20261005T100000", "20261005T120000", "20261013T140000", "20261013T160000"),
            listOf(begins(written), closes(written, null), begins(written, "20261012"), closes(written, "20261012")),
        )
        assertEquals(
            "drawn so",
            listOf(listOf(october(5), october(5, 12)), listOf(october(13, 14), october(13, 16)), listOf(october(19), october(19, 12))),
            drawn,
        )
    }

    /** The DTSTART and DTEND of the component in [part] of the [written] body that replaces an occurrence on [replaced], or with none its master. */
    private fun spanned(written: String, part: String, replaced: String?): List<String?> {
        val properties = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray(part).map { it.asJsonObject }
            .map { component -> component.getAsJsonArray("properties").map { it.asJsonObject } }
            .firstOrNull { properties ->
                val recurrence = properties.firstOrNull { it.get("name").asString == "RECURRENCE-ID" }?.get("value")?.asString
                if (replaced == null) recurrence == null else recurrence?.startsWith(replaced) == true
            }
        return listOf("DTSTART", "DTEND").map { name -> properties?.firstOrNull { it.get("name").asString == name }?.get("value")?.asString }
    }

    @Test
    fun `an override dragged for it and those after it goes on at the series' own length, the override at its own`() {
        val (model, late) = lengthened()
        reading = CountDownLatch(1)
        // Dragged an hour on, to 15:00 until 17:00.
        model.move(late, late.start + 3_600, late.start + 10_800, org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        val drawn = spans(model)
        reading?.countDown()
        until { written.isNotEmpty() }
        assertEquals(
            "THE POINT: the series from the 12th's at 11:00 an hour long, the override two hours long, an hour on",
            listOf(listOf("20261012T110000", "20261012T120000"), listOf("20261013T150000", "20261013T170000")),
            listOf(spanned(written, "following", null), spanned(written, "following", "20261012")),
        )
        assertEquals(
            "drawn so, the 5th's as it was",
            listOf(listOf(october(5), october(5, 11)), listOf(october(13, 15), october(13, 17)), listOf(october(19, 11), october(19, 12))),
            drawn,
        )
    }

    @Test
    fun `an override resized for it and those after it lengthens the series by as much, and leaves the override as it is`() {
        val (model, late) = lengthened()
        reading = CountDownLatch(1)
        // Resized an hour longer, to 17:00.
        model.move(late, late.start, late.start + 10_800, org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        val drawn = spans(model)
        reading?.countDown()
        until { written.isNotEmpty() }
        assertEquals(
            "THE POINT: the series from the 12th's two hours long, the override as it was",
            listOf(listOf("20261012T100000", "20261012T120000"), listOf("20261013T140000", "20261013T160000")),
            listOf(spanned(written, "following", null), spanned(written, "following", "20261012")),
        )
        assertEquals(
            "drawn so, the 5th's as it was",
            listOf(listOf(october(5), october(5, 11)), listOf(october(13, 14), october(13, 16)), listOf(october(19), october(19, 12))),
            drawn,
        )
    }

    @Test
    fun `an all-day series dragged by its timed override for all events is written as long as a day, as drawn`() {
        // Away all day each Monday from 5 October 2026; the 12th's made 14:00
        // to 15:00 on Tuesday the 13th. That override dragged an hour on for
        // all events: the 19th's is drawn from 15:00 for a day.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261005"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261006"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20261012"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261013T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261013T150000"}
        ], "components": []}]"""
        val midnight = { day: Int -> LocalDate.of(2026, 10, day).atStartOfDay(london).toEpochSecond() }
        val late = october(13, 14)
        cut = """{"event": "e1", "calendar": "c1", "summary": "Away", "start": ${midnight(5)}, "finish": ${midnight(6)}, "allday": true,
                "date": "2026-10-05", "recurring": true},
            {"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${midnight(12)}, "zone": {"start": "Europe/London", "finish": "Europe/London"}},
            {"event": "e1", "calendar": "c1", "summary": "Away", "start": ${midnight(19)}, "finish": ${midnight(20)}, "allday": true,
                "date": "2026-10-19", "recurring": true}"""
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(midnight(5), late, midnight(19))) }
        val instance = model.uiState.value.instances.first { it.start == late }
        reading = CountDownLatch(1)
        model.move(instance, late + 3_600, late + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && !it.exception && it.start >= midnight(19) && it.start < midnight(20) }
            .map { it.finish - it.start }
        reading?.countDown()
        until { written.isNotEmpty() }
        val read = { text: String -> java.time.LocalDateTime.parse(text, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")).atZone(london).toEpochSecond() }
        assertEquals(
            "THE POINT: written a day long, as it is drawn",
            listOf(86_400L, 86_400L),
            listOf(drawn.single(), read(closes(written, null)!!) - read(begins(written)!!)),
        )
    }

    /** Monthly at 10:00 in London from 15 January 2025, February's listed, in the month view of February: the model and that occurrence. */
    private fun fifteenths(): Pair<CalendarViewModel, org.mochios.calendars.model.Instance> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20250115T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20250115T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}]"""
        val february = utc("2025-02-15T10:00:00Z")
        extra = listOf(february to standup(february))
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2025, 2, 15))
        until { model.uiState.value.instances.any { it.start == february } }
        return model to model.uiState.value.instances.first { it.start == february }
    }

    @Test
    fun `a later occurrence of a monthly series dragged into another month for all events moves the series by months`() {
        // February's dragged to 10:00 on 16 March: the series is the 16th
        // from 16 February, not the 13th from 13 February, 29 days on.
        val (model, february) = fifteenths()
        model.move(february, utc("2025-03-16T10:00:00Z"), utc("2025-03-16T11:00:00Z"), org.mochios.calendars.ui.editor.Scope.ALL)
        until { written.isNotEmpty() }
        assertEquals("THE POINT: by months", listOf("20250216T100000", "FREQ=MONTHLY"), listOf(begins(written), ruled(written)))
    }

    @Test
    fun `a later occurrence of a monthly series dropped on another month's day for all events moves the series by months`() {
        val (model, february) = fifteenths()
        model.move(february, LocalDate.of(2025, 3, 16), org.mochios.calendars.ui.editor.Scope.ALL)
        until { written.isNotEmpty() }
        assertEquals("THE POINT: by months", listOf("20250216T100000", "FREQ=MONTHLY"), listOf(begins(written), ruled(written)))
    }

    @Test
    fun `an override resized for all events leaves one made all day drawn as it is`() {
        val (model, late) = lengthened(allday = true)
        reading = CountDownLatch(1)
        model.move(late, late.start, late.start + 10_800, org.mochios.calendars.ui.editor.Scope.ALL)
        val away = model.uiState.value.instances.first { it.event == "e1" && it.replaced == october(19) }
        reading?.countDown()
        until { written.isNotEmpty() }
        val nineteenth = utc("2026-10-19T00:00:00Z")
        assertEquals(
            "THE POINT: all day on the 19th still",
            listOf(true, nineteenth, nineteenth + 86_400),
            listOf(away.allday, away.start, away.finish),
        )
    }

    @Test
    fun `this and following dragged from a date listed at another time draws those after it where the write puts them`() {
        // Daily at 09:00 in London from 20 October 2024, listing 15:00 on the
        // 24th; that 15:00 dragged to 16:00 for it and those after it. The
        // new series goes on daily at 16:00.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20241020T090000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20241020T100000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"},
            {"name": "RDATE", "params": {"TZID": ["Europe/London"]}, "value": "20241024T150000"}
        ], "components": []}]"""
        val listed = utc("2024-10-24T14:00:00Z")
        val next = utc("2024-10-25T08:00:00Z")
        extra = listOf(listed to standup(listed), next to standup(next))
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 10, 24))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(listed, next)) }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == listed }, listed + 3_600, listed + 7_200, org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/split") } }
        val drawn = model.uiState.value.instances
            .filter { it.event == "e1" && it.start > listed + 3_600 && it.start < utc("2024-10-26T00:00:00Z") }
            .map { it.start }
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals("the write: daily at 16:00 from the 24th", "20241024T160000", starting(written, "following"))
        assertEquals(
            "THE POINT: the 25th's drawn at 16:00, where the write puts it, not 10:00",
            listOf(utc("2024-10-25T15:00:00Z")),
            drawn,
        )
    }

    @Test
    fun `an all-day series dragged a day from an occurrence on a midnight the clocks skip moves what it carries a day`() {
        // Weekly all day from Sunday 2 March 2025, excluding the 23rd, for a
        // user in Havana, whose clocks skip the 9th's midnight: the listing
        // gives that day's occurrence at 01:00, 05:00 UTC. Dragged to the
        // 10th for it and those after it.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20250302"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20250303"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"},
            {"name": "EXDATE", "params": {"VALUE": ["DATE"]}, "value": "20250323"}
        ], "components": []}]"""
        val ninth = utc("2025-03-09T05:00:00Z")
        extra = listOf(
            ninth to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $ninth, "finish": ${utc("2025-03-10T04:00:00Z")},
                "allday": true, "date": "2025-03-09", "recurring": true}""",
        )
        val model = model("America/Havana")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2025, 3, 9))
        until { model.uiState.value.instances.any { it.start == ninth } }
        model.move(model.uiState.value.instances.first { it.start == ninth }, LocalDate.of(2025, 3, 10), org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        until { written.isNotEmpty() }
        val head = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("following")[0].asJsonObject
            .getAsJsonArray("properties").map { it.asJsonObject }
        assertEquals(
            "THE POINT: the new series from the 10th, excluding the 24th",
            listOf("20250310", "20250324"),
            listOf("DTSTART", "EXDATE").map { name -> head.first { it.get("name").asString == name }.get("value").asString },
        )
    }

    @Test
    fun `a series picking weekdays dragged past midnight from one of its times of day is refused and goes back`() {
        // 09:00 and 23:00 on Mondays in London from 21 October 2024; the
        // 28th's 23:00 dragged to 01:00 on Tuesday for it and those after
        // it. The rule cannot give 01:00 on a Tuesday beside 09:00 on a
        // Monday, so nothing is written and both go back where they were.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20241021T090000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20241021T100000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY;BYDAY=MO;BYHOUR=9,23"}
        ], "components": []}]"""
        val night = utc("2024-10-28T23:00:00Z")
        val next = utc("2024-11-04T09:00:00Z")
        extra = listOf(night to standup(night), next to standup(next))
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 10, 28))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(night, next)) }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == night }, night + 7_200, night + 10_800, org.mochios.calendars.ui.editor.Scope.FOLLOWING)
        until { said.any { it is CalendarEvent.Refused } }
        until { model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2024-11-05T00:00:00Z") }.map { it.start }.sorted() == listOf(night, next) }
        assertEquals(
            "THE POINT: refused, nothing written, both where they were",
            listOf(false, false, listOf(night, next)),
            listOf(
                asked.any { it.path.orEmpty().contains("/-/events/split") || it.path.orEmpty().contains("/-/events/update") },
                said.any { it is CalendarEvent.Moved },
                model.uiState.value.instances.filter { it.event == "e1" && it.start < utc("2024-11-05T00:00:00Z") }.map { it.start }.sorted(),
            ),
        )
    }

    @Test
    fun `a series naming a day of the year dragged a day is refused and goes back, and dragged alone is moved`() {
        // Yearly on its 100th day at 10:00 in London from 10 April 2025,
        // 09:00 UTC; next year's dragged to the 11th.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20250410T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20250410T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=YEARLY;BYYEARDAY=100"}
        ], "components": []}]"""
        val tenth = utc("2026-04-10T09:00:00Z")
        extra = listOf(tenth to standup(tenth))
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 4, 10))
        until { model.uiState.value.instances.any { it.start == tenth } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == tenth }, LocalDate.of(2026, 4, 11), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.any { it is CalendarEvent.Refused } }
        // Its own, on the 10th, where it was, and none drawn on the 11th.
        until { model.uiState.value.instances.filter { it.event == "e1" && it.start in tenth - 86_400..tenth + 2 * 86_400 }.map { it.start } == listOf(tenth) }
        assertFalse("THE POINT: nothing written", asked.any { it.path.orEmpty().contains("/-/events/update") })
        model.move(model.uiState.value.instances.first { it.start == tenth }, LocalDate.of(2026, 4, 11), org.mochios.calendars.ui.editor.Scope.ONE)
        until { said.any { it is CalendarEvent.Moved } }
        assertEquals("this event alone moves", "20260411T100000", begins(written, "20260410"))
    }

    // ---- an override's own form and length, and moves by months ----

    /** A weekly London series at 10:00 from Monday 5 October 2026, lasting until [finish], the 12th's made all day on Tuesday the 13th, listed. */
    private fun aside(finish: String) {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261005T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "$finish"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261012T100000"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261013"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261014"}
        ], "components": []}]"""
        val midnight = { day: Int -> LocalDate.of(2026, 10, day).atStartOfDay(london).toEpochSecond() }
        val twelfth = LocalDate.of(2026, 10, 12).atTime(10, 0).atZone(london).toEpochSecond()
        extra = listOf(
            midnight(13) to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": ${midnight(13)}, "finish": ${midnight(14)},
                "allday": true, "date": "2026-10-13", "recurring": true, "exception": true, "occurrence": $twelfth}""",
        )
    }

    @Test
    fun `a series block dragged an hour for all events draws its all-day override all day, as the write keeps it`() {
        // The 5th's block dragged an hour on for all events: the write keeps
        // the override all day on the 13th, and the preview draws it so.
        aside("20261005T110000")
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.any { it.exception } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == start }, start + 3_600, start + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.exception }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: drawn and written all day on the 13th",
            listOf(true, "2026-10-13", "20261013"),
            listOf(drawn.allday, drawn.date, begins(written, "20261012")),
        )
    }

    @Test
    fun `a timed series dragged into the grid by its all-day override keeps its own length`() {
        // 10:00 to 12:00, the 19th's listed; the override's bar dropped in
        // the grid at 15:00 on the 13th for all events: the series keeps its
        // two hours, drawn and written.
        aside("20261005T120000")
        val nineteenth = LocalDate.of(2026, 10, 19).atTime(10, 0).atZone(london).toEpochSecond()
        extra = extra + (
            nineteenth to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $nineteenth, "finish": ${nineteenth + 7_200},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}"""
            )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.any { it.exception } && model.uiState.value.instances.any { it.start == nineteenth } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.exception }, Moved.Timed(LocalDate.of(2026, 10, 13), 15f), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.start == nineteenth + 5 * 3_600 }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: two hours drawn, and 15:00 to 17:00 written",
            listOf(7_200L, "20261005T150000", "20261005T170000"),
            listOf(drawn.finish - drawn.start, begins(written), closes(written, null)),
        )
    }

    @Test
    fun `a two-day series dropped in the band by its timed override keeps its two days`() {
        // All day each Monday and Tuesday from 5 October 2026, two days long;
        // the 12th's made 14:00 to 15:00 London on Tuesday the 13th. That
        // override's block dropped in the band on Wednesday the 14th for all
        // events: the series keeps its two days, from the 6th, drawn and
        // written.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261005"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261007"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20261012"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261013T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261013T150000"}
        ], "components": []}]"""
        val midnight = { day: Int -> LocalDate.of(2026, 10, day).atStartOfDay(london).toEpochSecond() }
        val late = LocalDate.of(2026, 10, 13).atTime(14, 0).atZone(london).toEpochSecond()
        extra = listOf(
            midnight(5) to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": ${midnight(5)}, "finish": ${midnight(7)},
                "allday": true, "date": "2026-10-05", "recurring": true}""",
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${midnight(12)}, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 5))
        until { model.uiState.value.instances.any { it.exception } && model.uiState.value.instances.any { it.date == "2026-10-05" } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.exception }, Moved.Whole(LocalDate.of(2026, 10, 14)), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.date == "2026-10-06" }.map { it.finish - it.start }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: the 5th's drawn two days long, and the 6th to the 8th written",
            listOf(true, "20261006", "20261008"),
            listOf(2 * 86_400L in drawn, begins(written), closes(written, null)),
        )
    }

    @Test
    fun `an ordinal series dropped in the band draws its timed override on the user's clock once the event is read`() {
        // The 1st Tuesday at 10:00 London from 1 September 2026, October's
        // moved to 14:00 that day; the 1st dropped in the band on Wednesday
        // the 2nd for all events: the 1st Wednesday, all day. The write keeps
        // the override timed beside its occurrence, the 7th, at 04:00 London,
        // and the preview, once the event is read, draws it there.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260901T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260901T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY;BYDAY=1TU"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261006T100000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261006T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261006T150000"}
        ], "components": []}]"""
        val first = LocalDate.of(2026, 9, 1).atTime(10, 0).atZone(london).toEpochSecond()
        val late = LocalDate.of(2026, 10, 6).atTime(14, 0).atZone(london).toEpochSecond()
        val sixth = LocalDate.of(2026, 10, 6).atTime(10, 0).atZone(london).toEpochSecond()
        extra = listOf(
            first to standup(first),
            late to standup(late, "Late", """, "exception": true, "occurrence": $sixth"""),
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 9, 1))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(first, late)) }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == first }, Moved.Whole(LocalDate.of(2026, 9, 2)), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.exception }.map { it.start to it.replaced }
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals("the write puts it at 04:00 London on the 7th", "20261007T040000", begins(written, "20261007"))
        assertEquals(
            "THE POINT: drawn at 04:00 London on the 7th, where the write puts it, replacing the 7th as listed, at London's midnight",
            listOf(LocalDate.of(2026, 10, 7).atTime(4, 0).atZone(london).toEpochSecond() to LocalDate.of(2026, 10, 7).atStartOfDay(london).toEpochSecond()),
            drawn,
        )
    }

    @Test
    fun `an ordinal series dropped in the band draws its all-day override by the whole days its occurrence's day moves`() {
        // As above, with October's made all day on Wednesday the 7th: its
        // occurrence, the 6th, lands on the 7th, a day on, and so does the
        // override, to the 8th, drawn and written.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260901T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260901T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY;BYDAY=1TU"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261006T100000"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20261007"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20261008"}
        ], "components": []}]"""
        val first = LocalDate.of(2026, 9, 1).atTime(10, 0).atZone(london).toEpochSecond()
        val seventh = LocalDate.of(2026, 10, 7).atStartOfDay(london).toEpochSecond()
        val sixth = LocalDate.of(2026, 10, 6).atTime(10, 0).atZone(london).toEpochSecond()
        extra = listOf(
            first to standup(first),
            seventh to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": $seventh, "finish": ${seventh + 86_400},
                "allday": true, "date": "2026-10-07", "recurring": true, "exception": true, "occurrence": $sixth}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 9, 1))
        until { model.uiState.value.instances.map { it.start }.containsAll(listOf(first, seventh)) }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == first }, Moved.Whole(LocalDate.of(2026, 9, 2)), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.exception }.map { it.date }
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals("the write puts it on the 8th", "20261008", begins(written, "20261007"))
        assertEquals("THE POINT: drawn on the 8th, where the write puts it", listOf("2026-10-08"), drawn)
    }

    /**
     * What a monthly London series on the 30th from 30 April 2026 writes as
     * its start once July's occurrence is dragged for all events by [move]:
     * timed at 10:00, or all day with [whole], with July's listed.
     */
    private fun thirtieth(whole: Boolean, move: (CalendarViewModel, org.mochios.calendars.model.Instance) -> Unit): String? {
        weekly = true
        val start = if (whole) {
            """{"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260430"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260501"}"""
        } else {
            """{"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260430T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260430T110000"}"""
        }
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            $start,
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}]"""
        val july = if (whole) LocalDate.of(2026, 7, 30).atStartOfDay(london).toEpochSecond() else LocalDate.of(2026, 7, 30).atTime(10, 0).atZone(london).toEpochSecond()
        extra = listOf(
            july to if (whole) {
                """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $july, "finish": ${july + 86_400},
                    "allday": true, "date": "2026-07-30", "recurring": true}"""
            } else {
                standup(july)
            },
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 7, 30))
        until { model.uiState.value.instances.any { it.start == july } }
        val said = said(model)
        move(model, model.uiState.value.instances.first { it.start == july })
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        return begins(written)
    }

    @Test
    fun `a monthly series dropped in the band by an occurrence moved a day moves by months`() {
        // Timed at 10:00; July's 30th dropped in the band on the 31st: from
        // 31 May, the first month after April with a 31st, all day.
        assertEquals(
            "THE POINT: from 31 May",
            "20260531",
            thirtieth(false) { model, july -> model.move(july, Moved.Whole(LocalDate.of(2026, 7, 31)), org.mochios.calendars.ui.editor.Scope.ALL) },
        )
    }

    @Test
    fun `a monthly series dropped in the grid by an occurrence moved a day moves by months`() {
        // All day; July's 30th dropped in the grid at 09:00 on the 31st: from
        // 09:00 on 31 May, the first month after April with a 31st.
        assertEquals(
            "THE POINT: from 09:00 on 31 May",
            "20260531T090000",
            thirtieth(true) { model, july -> model.move(july, Moved.Timed(LocalDate.of(2026, 7, 31), 9f), org.mochios.calendars.ui.editor.Scope.ALL) },
        )
    }

    // ---- one clock for a move, an override's slot, and seconds ----

    /**
     * What a monthly Tokyo series at 08:00 by [rule] from 15 January 2026
     * writes once its 15 March occurrence, drawn on the 14th for a user in
     * London, is dropped in the band on [day] for all events.
     */
    private fun tokyo(rule: String, day: LocalDate): String {
        weekly = true
        val tokyo = ZoneId.of("Asia/Tokyo")
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T080000"},
            {"name": "DTEND", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T090000"},
            {"name": "RRULE", "params": {}, "value": "$rule"}
        ], "components": []}]"""
        val march = LocalDate.of(2026, 3, 15).atTime(8, 0).atZone(tokyo).toEpochSecond()
        extra = listOf(
            march to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $march, "finish": ${march + 3_600},
                "recurring": true, "zone": {"start": "Asia/Tokyo", "finish": "Asia/Tokyo"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 3, 1))
        until { model.uiState.value.instances.any { it.start == march } }
        val instance = model.uiState.value.instances.first { it.start == march }
        assertEquals("sanity: drawn on the 14th in London", LocalDate.of(2026, 3, 14), model.day(instance))
        val said = said(model)
        model.move(instance, Moved.Whole(day), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        return written
    }

    @Test
    fun `a series in another zone dropped in the band moves on its own clock to the day it was dropped on`() {
        // The 15th, and plain monthly; 15 March, the 14th in London, dropped
        // on 15 April: a month on, on its own clock, from 15 February, the
        // 15th still.
        val named = tokyo("FREQ=MONTHLY;BYMONTHDAY=15", LocalDate.of(2026, 4, 15))
        val plain = tokyo("FREQ=MONTHLY", LocalDate.of(2026, 4, 15))
        assertEquals(
            "THE POINT: all day from 15 February, the 15th",
            listOf(listOf("20260215", "FREQ=MONTHLY;BYMONTHDAY=15"), listOf("20260215", "FREQ=MONTHLY")),
            listOf(listOf(begins(named), ruled(named)), listOf(begins(plain), ruled(plain))),
        )
    }

    @Test
    fun `a series in another zone dropped in the band draws its all-day override where the write puts it`() {
        // Tuesdays at 22:00 New York from 7 January 2025, the 14th's made all
        // day that day; the 7th, the 8th in London, dropped in the band on the
        // 9th: two days on, on its own clock, the override with it to the
        // 16th, drawn and written.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20250107T220000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20250107T230000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["America/New_York"]}, "value": "20250114T220000"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20250114"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20250115"}
        ], "components": []}]"""
        val york = ZoneId.of("America/New_York")
        val seventh = LocalDate.of(2025, 1, 7).atTime(22, 0).atZone(york).toEpochSecond()
        val fourteenth = LocalDate.of(2025, 1, 14).atStartOfDay(london).toEpochSecond()
        extra = listOf(
            seventh to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $seventh, "finish": ${seventh + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
            fourteenth to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": $fourteenth, "finish": ${fourteenth + 86_400},
                "allday": true, "date": "2025-01-14", "recurring": true, "exception": true,
                "occurrence": ${LocalDate.of(2025, 1, 14).atTime(22, 0).atZone(york).toEpochSecond()}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2025, 1, 8))
        until { model.uiState.value.instances.any { it.start == seventh } && model.uiState.value.instances.any { it.exception } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == seventh }, Moved.Whole(LocalDate.of(2025, 1, 9)), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.first { it.exception }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: drawn and written on the 16th, the series from the 9th",
            listOf("2025-01-16", "20250116", "20250109"),
            listOf(drawn.date, begins(written, "20250116"), begins(written)),
        )
    }

    @Test
    fun `an all-day monthly series dragged by its timed override's block moves by months`() {
        // All day on the 30th from 30 April 2026; July's made 10:00 to 11:00
        // London that day. Its block dragged to 10:00 on the 31st for all
        // events: the series by months, from 31 May, the override on 31 July
        // where it was dropped.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260430"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260501"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20260730"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260730T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260730T110000"}
        ], "components": []}]"""
        val late = LocalDate.of(2026, 7, 30).atTime(10, 0).atZone(london).toEpochSecond()
        val midnight = LocalDate.of(2026, 7, 30).atStartOfDay(london).toEpochSecond()
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": $midnight, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 7, 1))
        until { model.uiState.value.instances.any { it.start == late } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == late }, late + 86_400, late + 86_400 + 3_600, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertEquals(
            "THE POINT: the override on 31 July, where it was dropped, the series from 31 May",
            listOf("20260731T100000", "20260531"),
            listOf(begins(written, "2026"), begins(written)?.take(8)),
        )
    }

    @Test
    fun `a timed series dropped in the grid by its all-day override keeps its start's seconds`() {
        // Mondays at 09:00:30 London from 5 January 2026, the 12th's made all
        // day; that bar dropped at 15:00 on the 13th for all events: a day on
        // at 15:00:30, the 19th's drawn on the 20th and the series written
        // from the 6th.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260105T090030"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260105T100030"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20260112T090030"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260112"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260113"}
        ], "components": []}]"""
        val nineteenth = LocalDate.of(2026, 1, 19).atTime(9, 0, 30).atZone(london).toEpochSecond()
        val twelfth = LocalDate.of(2026, 1, 12).atStartOfDay(london).toEpochSecond()
        extra = listOf(
            nineteenth to standup(nineteenth),
            twelfth to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": $twelfth, "finish": ${twelfth + 86_400},
                "allday": true, "date": "2026-01-12", "recurring": true, "exception": true, "occurrence": ${twelfth + 9 * 3_600 + 30}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 1, 12))
        until { model.uiState.value.instances.any { it.exception } && model.uiState.value.instances.any { it.start == nineteenth } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.exception }, Moved.Timed(LocalDate.of(2026, 1, 13), 15f), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && !it.exception }.map { it.start }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: 15:00:30, drawn and written",
            listOf(true, "20260106T150030"),
            listOf(LocalDate.of(2026, 1, 20).atTime(15, 0, 30).atZone(london).toEpochSecond() in drawn, begins(written)),
        )
    }

    @Test
    fun `an override of an occurrence the clocks skip dragged into another month moves the series by months`() {
        // Monthly on the 10th at 02:30 New York from 10 February 2024; 10
        // March's, which the clocks skip and the listing gives at 03:30, made
        // 15:00, dragged in the month view to 10 April for all events: a month
        // on, from 10 March, the override on 10 April.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240210T023000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240210T033000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["America/New_York"]}, "value": "20240310T023000"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240310T150000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240310T160000"}
        ], "components": []}]"""
        val late = utc("2024-03-10T19:00:00Z")
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${utc("2024-03-10T07:30:00Z")}, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
        )
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.any { it.start == late } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == late }, LocalDate.of(2024, 4, 10), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertEquals(
            "THE POINT: from 10 March, the override on 10 April",
            listOf("20240310T023000", "20240410T150000"),
            listOf(begins(written), begins(written, "20240410")),
        )
    }

    // ---- round 8: one clock for a drag, and skipped readings in the preview ----

    @Test
    fun `an all-day monthly series dragged by its timed override to an hour earlier the next day moves by where the drag puts its start`() {
        // All day on the 30th from 30 April 2026; July's made 10:00 to 11:00
        // London that day. Its block dragged to 09:00 on the 31st for all
        // events: 23 hours on, so the series from 23:00 on 30 April, no day
        // on, and the override at 09:00 on 31 July, where it was dropped.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260430"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260501"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20260730"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260730T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260730T110000"}
        ], "components": []}]"""
        val late = LocalDate.of(2026, 7, 30).atTime(10, 0).atZone(london).toEpochSecond()
        val midnight = LocalDate.of(2026, 7, 30).atStartOfDay(london).toEpochSecond()
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": $midnight, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 7, 1))
        until { model.uiState.value.instances.any { it.start == late } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == late }, late + 86_400 - 3_600, late + 86_400, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertEquals(
            "THE POINT: the series from 23:00 on 30 April, the override at 09:00 on 31 July",
            listOf("20260430T230000", "20260731T090000"),
            listOf(begins(written), begins(written, "2026")),
        )
    }

    @Test
    fun `an all-day monthly series dragged by its timed override across days carries its dates to the time the drag gives`() {
        // All day on the 30th from 30 April 2026, 30 August excluded; July's
        // made 10:00 to 11:00 London that day. Its block dragged to 09:00 on
        // 1 August for all events: 47 hours on, so the series from 23:00 on
        // 31 May, the 31st, and the exclusion on 31 August at 23:00, where
        // that occurrence now is.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260430"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260501"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"},
            {"name": "EXDATE", "params": {"VALUE": ["DATE"]}, "value": "20260830"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20260730"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260730T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260730T110000"}
        ], "components": []}]"""
        val late = LocalDate.of(2026, 7, 30).atTime(10, 0).atZone(london).toEpochSecond()
        val midnight = LocalDate.of(2026, 7, 30).atStartOfDay(london).toEpochSecond()
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": $midnight, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 7, 1))
        until { model.uiState.value.instances.any { it.start == late } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == late }, late + 47 * 3_600, late + 48 * 3_600, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        val exclusions = com.google.gson.JsonParser.parseString(written).asJsonObject.getAsJsonArray("components")[0].asJsonObject
            .getAsJsonArray("properties").map { it.asJsonObject }.filter { it.get("name").asString == "EXDATE" }.map { it.get("value").asString }
        assertEquals(
            "THE POINT: from 23:00 on 31 May, the exclusion at 23:00 on 31 August",
            listOf("20260531T230000", listOf("20260831T230000")),
            listOf(begins(written), exclusions),
        )
    }

    @Test
    fun `a monthly series in another zone dropped in the grid by its all-day override moves on its own clock and keeps the override`() {
        // Monthly at 08:00 Tokyo from 15 January 2026, 15 March's made all day
        // that day; the user in London. That bar dropped at 10:00 London on
        // the 17th for all events: the series a day and 11 hours on, on its
        // clock, from 19:00 on 16 January, and the override to 16 March.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T080000"},
            {"name": "DTEND", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T090000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260315T080000"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260315"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260316"}
        ], "components": []}]"""
        val tokyo = ZoneId.of("Asia/Tokyo")
        val fifteenth = LocalDate.of(2026, 3, 15).atStartOfDay(london).toEpochSecond()
        val occurrence = LocalDate.of(2026, 3, 15).atTime(8, 0).atZone(tokyo).toEpochSecond()
        extra = listOf(
            fifteenth to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": $fifteenth, "finish": ${fifteenth + 86_400},
                "allday": true, "date": "2026-03-15", "recurring": true, "exception": true, "occurrence": $occurrence}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 3, 1))
        until { model.uiState.value.instances.any { it.exception } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.exception }, Moved.Timed(LocalDate.of(2026, 3, 17), 10f), org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(CalendarEvent.Moved, said.single())
        assertEquals(
            "THE POINT: from 19:00 on 16 January, the override on 16 March",
            listOf("20260116T190000", "20260316"),
            listOf(begins(written), begins(written, "2026")),
        )
    }

    @Test
    fun `a series in another zone dropped in the band by an override written in the user's zone draws its occurrences on the series' clock`() {
        // Thursdays at 08:00 Tokyo from 15 January 2026; the 22nd's moved to
        // 10:00 London, the user in London, and 5 February's to 12:00 Tokyo.
        // The 22nd's block dropped in the band on the 23rd for all events: a
        // day on, on the series' clock, so 29 January's, drawn on the 28th in
        // London, is drawn and written on the 30th, the series from the 16th,
        // and 5 February's override, beside its occurrence, at 04:00 London on
        // the 6th.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T080000"},
            {"name": "DTEND", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T090000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Moved"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260122T080000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260122T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260122T110000"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Noon"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260205T080000"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260205T120000"},
            {"name": "DTEND", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260205T130000"}
        ], "components": []}]"""
        val tokyo = ZoneId.of("Asia/Tokyo")
        val moved = LocalDate.of(2026, 1, 22).atTime(10, 0).atZone(london).toEpochSecond()
        val replaced = LocalDate.of(2026, 1, 22).atTime(8, 0).atZone(tokyo).toEpochSecond()
        val later = LocalDate.of(2026, 1, 29).atTime(8, 0).atZone(tokyo).toEpochSecond()
        val noon = LocalDate.of(2026, 2, 5).atTime(12, 0).atZone(tokyo).toEpochSecond()
        extra = listOf(
            moved to """{"event": "e1", "calendar": "c1", "summary": "Moved", "start": $moved, "finish": ${moved + 3_600}, "recurring": true,
                "exception": true, "occurrence": $replaced, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
            later to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $later, "finish": ${later + 3_600},
                "recurring": true, "zone": {"start": "Asia/Tokyo", "finish": "Asia/Tokyo"}}""",
            noon to """{"event": "e1", "calendar": "c1", "summary": "Noon", "start": $noon, "finish": ${noon + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${LocalDate.of(2026, 2, 5).atTime(8, 0).atZone(tokyo).toEpochSecond()},
                "zone": {"start": "Asia/Tokyo", "finish": "Asia/Tokyo"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 1, 1))
        until { listOf(moved, later, noon).all { at -> model.uiState.value.instances.any { it.start == at } } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == moved }, Moved.Whole(LocalDate.of(2026, 1, 23)), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && !it.exception && it.allday }.mapNotNull { it.date }
        val beside = model.uiState.value.instances.filter { it.event == "e1" && it.exception && it.summary == "Noon" }.map { it.start }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: 29 January's drawn on the 30th, the series from the 16th, 5 February's override drawn at 04:00 London on the 6th",
            listOf(true, "20260116", listOf(LocalDate.of(2026, 2, 6).atTime(4, 0).atZone(london).toEpochSecond())),
            listOf("2026-01-30" in drawn, begins(written), beside),
        )
    }

    /**
     * Daily at 23:30 Dhaka from 15 June 2009, whose 19th the clocks skip
     * (listed at 00:30 on the 20th, reading 20090619T233000), that block
     * dropped in the band on [day] for all events by a [user]: the series'
     * start as written, and the day the 22nd's occurrence is drawn on at once.
     */
    private fun banded(day: LocalDate, user: String): Pair<String?, String?> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Dhaka"]}, "value": "20090615T233000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}]"""
        val at = utc("2009-06-19T17:30:00Z")
        val later = utc("2009-06-22T16:30:00Z")
        extra = listOf(
            at to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $at, "finish": ${at + 1_800},
                "recurring": true, "zone": {"start": "Asia/Dhaka", "finish": "Asia/Dhaka"}, "reading": "20090619T233000"}""",
            later to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $later, "finish": ${later + 1_800},
                "recurring": true, "zone": {"start": "Asia/Dhaka", "finish": "Asia/Dhaka"}}""",
        )
        val model = model(user)
        model.view(CalendarsSection.MONTH)
        model.anchor(day)
        until { model.uiState.value.instances.any { it.start == at } && model.uiState.value.instances.any { it.start == later } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == at }, Moved.Whole(day), org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.allday }.mapNotNull { it.date }.filter { it.startsWith("2009") }.maxOrNull()
        reading?.countDown()
        until { said.isNotEmpty() }
        return begins(written) to drawn
    }

    @Test
    fun `a series dropped in the band by an occurrence the clocks skip into the next day goes from that occurrence's own day`() {
        // The 19th's, drawn at 00:30 on the 20th in Dhaka, dropped in the band
        // on the 21st: two days on, from the 17th, the 22nd's drawn on the
        // 24th; drawn at 18:30 on the 19th in London, dropped on the 20th: a
        // day on, from the 16th, the 22nd's drawn on the 23rd.
        assertEquals(
            "THE POINT: from the 17th, and from the 16th",
            listOf("20090617" to "2009-06-24", "20090616" to "2009-06-23"),
            listOf(banded(LocalDate.of(2009, 6, 21), "Asia/Dhaka"), banded(LocalDate.of(2009, 6, 20), "Europe/London")),
        )
    }

    @Test
    fun `an override of an occurrence the clocks skip is drawn where the write puts it once the event is read`() {
        // Monthly on the 10th at 02:30 New York from 10 February 2024; 10
        // March's, which the clocks skip, made 15:00; dragged in the month view
        // to 10 April for all events: drawn at 15:00 on 10 April once the
        // event is read, where the write puts it, not on the 8th.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240210T023000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240210T033000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["America/New_York"]}, "value": "20240310T023000"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240310T150000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240310T160000"}
        ], "components": []}]"""
        val late = utc("2024-03-10T19:00:00Z")
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${utc("2024-03-10T07:30:00Z")}, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
        )
        val model = model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 10))
        until { model.uiState.value.instances.any { it.start == late } }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == late }, LocalDate.of(2024, 4, 10), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.exception }.map { it.start }
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals(
            "THE POINT: drawn at 15:00 on 10 April",
            listOf(utc("2024-04-10T19:00:00Z")),
            drawn,
        )
    }

    // ---- round 9: the series' clock for a drag by an override, and a series made all day ----

    @Test
    fun `an all-day series dragged by its timed override written in another zone moves on the user's clock`() {
        // All day on the 30th from 30 April 2026, the user in London; July's
        // made 10:00 to 11:00 Tokyo, 02:00 London. Its block dragged 20 hours,
        // to 06:00 Tokyo on the 31st, 22:00 London on the 30th, for all
        // events: 20 hours on the series' clock, the user's, no day on, so
        // from 20:00 on 30 April, and the override where it was dropped.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260430"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260501"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"VALUE": ["DATE"]}, "value": "20260730"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260730T100000"},
            {"name": "DTEND", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260730T110000"}
        ], "components": []}]"""
        val late = LocalDate.of(2026, 7, 30).atTime(10, 0).atZone(ZoneId.of("Asia/Tokyo")).toEpochSecond()
        val midnight = LocalDate.of(2026, 7, 30).atStartOfDay(london).toEpochSecond()
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": $midnight, "zone": {"start": "Asia/Tokyo", "finish": "Asia/Tokyo"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 7, 1))
        until { model.uiState.value.instances.any { it.start == late } }
        val said = said(model)
        model.move(model.uiState.value.instances.first { it.start == late }, late + 20 * 3_600, late + 21 * 3_600, org.mochios.calendars.ui.editor.Scope.ALL)
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: from 20:00 on 30 April, the override at 06:00 Tokyo on 31 July",
            listOf("Moved", "20260430T200000", "20260731T060000"),
            listOf(said.joinToString(), begins(written), begins(written, "2026")),
        )
    }

    @Test
    fun `a series dragged by its override written in another zone draws its occurrences on the series' clock`() {
        // Daily at 10:00 London from Tuesday 20 October 2026, the user in
        // London; the 23rd's moved to 10:00 New York, 15:00 London. That block
        // dragged a day on for all events: the series a day on on its own
        // clock, so Saturday the 24th's, 09:00 UTC, is drawn and written at
        // 10:00 London on Sunday the 25th, 10:00 UTC, past London's change of
        // clocks, not a day on New York's clock at 09:00 UTC.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20261020T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20261020T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Moved"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20261023T100000"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20261023T100000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20261023T110000"}
        ], "components": []}]"""
        val york = ZoneId.of("America/New_York")
        val moved = LocalDate.of(2026, 10, 23).atTime(10, 0).atZone(york).toEpochSecond()
        val replaced = LocalDate.of(2026, 10, 23).atTime(10, 0).atZone(london).toEpochSecond()
        val saturday = LocalDate.of(2026, 10, 24).atTime(10, 0).atZone(london).toEpochSecond()
        extra = listOf(
            moved to """{"event": "e1", "calendar": "c1", "summary": "Moved", "start": $moved, "finish": ${moved + 3_600}, "recurring": true,
                "exception": true, "occurrence": $replaced, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
            saturday to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $saturday, "finish": ${saturday + 3_600},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 10, 1))
        until { listOf(moved, saturday).all { at -> model.uiState.value.instances.any { it.start == at } } }
        val said = said(model)
        reading = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == moved }, moved + 86_400, moved + 90_000, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && !it.exception && it.readonly && it.start > replaced }.map { it.start }
        reading?.countDown()
        until { said.isNotEmpty() }
        assertEquals(
            "THE POINT: the 24th's drawn at 10:00 UTC on the 25th, where written",
            listOf(listOf(utc("2026-10-25T10:00:00Z")), "20261021T100000"),
            listOf(drawn, begins(written)),
        )
    }

    @Test
    fun `a series dragged by its override written in another zone moves its all-day override by the days the series' clock gives`() {
        // Tuesdays at 22:00 New York from 6 January 2026, the user in London;
        // 13 January's moved to 12:00 Tokyo on the 15th, 20 January's made all
        // day on the 21st. The Tokyo block dragged three hours on for all
        // events: the series three hours on, on its own clock, so the 20th's
        // 22:00 goes to 01:00 on the 21st, and its all-day override a day on,
        // drawn on the 22nd, where it is written, not kept on the 21st as
        // Tokyo's clock reads it: at once where a plain occurrence is listed,
        // once the event is read where none is.
        assertEquals(
            "THE POINT: drawn on the 22nd, where written, both",
            listOf(listOf("Moved", listOf("2026-01-22"), "20260122"), listOf("Moved", listOf("2026-01-22"), "20260122")),
            listOf(away(true), away(false)),
        )
    }

    /**
     * Tuesdays at 22:00 New York from 6 January 2026, 13 January's moved to
     * 12:00 Tokyo, 20 January's made all day on the 21st, and 27 January's
     * plain occurrence listed where [plain]; the Tokyo block dragged three
     * hours on for all events by a user in London: what was said, the days
     * the all-day override is drawn on, at once where [plain], else once the
     * event is read, and the day it is written on.
     */
    private fun away(plain: Boolean): List<Any?> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20260106T220000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20260106T230000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Moved"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["America/New_York"]}, "value": "20260113T220000"},
            {"name": "DTSTART", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T120000"},
            {"name": "DTEND", "params": {"TZID": ["Asia/Tokyo"]}, "value": "20260115T130000"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Away"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["America/New_York"]}, "value": "20260120T220000"},
            {"name": "DTSTART", "params": {"VALUE": ["DATE"]}, "value": "20260121"},
            {"name": "DTEND", "params": {"VALUE": ["DATE"]}, "value": "20260122"}
        ], "components": []}]"""
        val york = ZoneId.of("America/New_York")
        val moved = LocalDate.of(2026, 1, 15).atTime(12, 0).atZone(ZoneId.of("Asia/Tokyo")).toEpochSecond()
        val away = LocalDate.of(2026, 1, 21).atStartOfDay(london).toEpochSecond()
        val later = LocalDate.of(2026, 1, 27).atTime(22, 0).atZone(york).toEpochSecond()
        extra = listOf(
            moved to """{"event": "e1", "calendar": "c1", "summary": "Moved", "start": $moved, "finish": ${moved + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${LocalDate.of(2026, 1, 13).atTime(22, 0).atZone(york).toEpochSecond()},
                "zone": {"start": "Asia/Tokyo", "finish": "Asia/Tokyo"}}""",
            away to """{"event": "e1", "calendar": "c1", "summary": "Away", "start": $away, "finish": ${away + 86_400}, "allday": true,
                "date": "2026-01-21", "recurring": true, "exception": true, "occurrence": ${LocalDate.of(2026, 1, 20).atTime(22, 0).atZone(york).toEpochSecond()}}""",
            later to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $later, "finish": ${later + 3_600},
                "recurring": true, "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
        ).filter { plain || it.first != later }
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 1, 1))
        until { extra.all { (at, _) -> model.uiState.value.instances.any { it.start == at } } }
        val said = said(model)
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == moved }, moved + 3 * 3_600, moved + 4 * 3_600, org.mochios.calendars.ui.editor.Scope.ALL)
        val drawn = { model.uiState.value.instances.filter { it.event == "e1" && it.exception && it.allday }.mapNotNull { it.date } }
        val first = drawn()
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val read = drawn()
        writes?.countDown()
        until { said.isNotEmpty() }
        val result = listOf(said.joinToString(), if (plain) first else read, begins(written, "20260121"))
        // The next run starts from a clean slate.
        asked.clear()
        written = ""
        reading = null
        writes = null
        return result
    }

    @Test
    fun `a series dragged in the month view draws its override written in another zone on the series' clock`() {
        // Mondays at 10:00 London from 2 March 2026; 23 March's moved to 10:00
        // New York on the 25th. 16 March's dragged to the 23rd for all events
        // by a user in London, or the override to 1 April by a user in New
        // York, with none of the series' plain occurrences listed on London's
        // clock: a week on the series' clock, so the override's occurrence
        // goes from 10:00 GMT on 23 March to 10:00 BST on the 30th, an hour
        // sooner, and the override with it, to 09:00 New York on 1 April,
        // 13:00 UTC, drawn where written, not a week on New York's clock: at
        // once, and once the event is read.
        assertEquals(
            "THE POINT: drawn at 13:00 UTC on 1 April, where written, both",
            listOf(listOf(listOf(utc("2026-04-01T13:00:00Z")), "20260401T090000"), listOf(listOf(utc("2026-04-01T13:00:00Z")), "20260401T090000")),
            listOf(york(true), york(false)),
        )
    }

    /**
     * Mondays at 10:00 London from 2 March 2026, 23 March's moved to 10:00
     * New York on the 25th, dragged in the month view for all events: with
     * [plain], by a user in London, 16 March's listed and dragged to the 23rd,
     * the override drawn at once; else by a user in New York, the override
     * listed beside none of the series' plain occurrences on London's clock
     * and dragged to 1 April, drawn once the event is read. Where it is
     * drawn, and written.
     */
    private fun york(plain: Boolean): List<Any?> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260302T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260302T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=WEEKLY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Moved"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20260323T100000"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20260325T100000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20260325T110000"}
        ], "components": []}]"""
        val sixteenth = LocalDate.of(2026, 3, 16).atTime(10, 0).atZone(london).toEpochSecond()
        val moved = LocalDate.of(2026, 3, 25).atTime(10, 0).atZone(ZoneId.of("America/New_York")).toEpochSecond()
        extra = listOf(
            sixteenth to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $sixteenth, "finish": ${sixteenth + 3_600},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
            moved to """{"event": "e1", "calendar": "c1", "summary": "Moved", "start": $moved, "finish": ${moved + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${LocalDate.of(2026, 3, 23).atTime(10, 0).atZone(london).toEpochSecond()},
                "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
        ).filter { plain || it.first != sixteenth }
        val model = if (plain) model() else model("America/New_York")
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 3, 1))
        until { extra.all { (at, _) -> model.uiState.value.instances.any { it.start == at } } }
        val said = said(model)
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        if (plain) {
            model.move(model.uiState.value.instances.first { it.start == sixteenth }, LocalDate.of(2026, 3, 23), org.mochios.calendars.ui.editor.Scope.ALL)
        } else {
            model.move(model.uiState.value.instances.first { it.start == moved }, LocalDate.of(2026, 4, 1), org.mochios.calendars.ui.editor.Scope.ALL)
        }
        val drawn = { model.uiState.value.instances.filter { it.event == "e1" && it.exception }.map { it.start } }
        val first = drawn()
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val read = drawn()
        writes?.countDown()
        until { said.isNotEmpty() }
        val result = listOf(if (plain) first else read, begins(written, "20260330"))
        // The next run starts from a clean slate.
        asked.clear()
        written = ""
        reading = null
        writes = null
        return result
    }

    @Test
    fun `a series dropped in the band by its timed override draws the override as far into its occurrence's day as it was once the event is read`() {
        // Monthly at 10:00 London from 15 January 2026, 15 April excluded;
        // February's made 14:00. That block dropped in the band on 15 March
        // for all events: the series all day, the override's occurrence on 15
        // March, and the override four hours into that day, at 04:00, drawn
        // there once the event is read, where the write puts it, not at 14:00.
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260115T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260115T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=MONTHLY"},
            {"name": "EXDATE", "params": {"TZID": ["Europe/London"]}, "value": "20260415T100000"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Late"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20260215T100000"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20260215T140000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20260215T150000"}
        ], "components": []}]"""
        val late = LocalDate.of(2026, 2, 15).atTime(14, 0).atZone(london).toEpochSecond()
        extra = listOf(
            late to """{"event": "e1", "calendar": "c1", "summary": "Late", "start": $late, "finish": ${late + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${LocalDate.of(2026, 2, 15).atTime(10, 0).atZone(london).toEpochSecond()},
                "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2026, 2, 1))
        until { model.uiState.value.instances.any { it.start == late } }
        reading = CountDownLatch(1)
        writes = CountDownLatch(1)
        model.move(model.uiState.value.instances.first { it.start == late }, Moved.Whole(LocalDate.of(2026, 3, 15)), org.mochios.calendars.ui.editor.Scope.ALL)
        reading?.countDown()
        until { asked.any { it.path.orEmpty().contains("/-/events/update") } }
        val drawn = model.uiState.value.instances.filter { it.event == "e1" && it.exception }.map { it.start }
        writes?.countDown()
        until { written.isNotEmpty() }
        assertEquals(
            "THE POINT: drawn and written at 04:00 on 15 March",
            listOf(listOf(LocalDate.of(2026, 3, 15).atTime(4, 0).atZone(london).toEpochSecond()), "20260315T040000"),
            listOf(drawn, begins(written, "20260315")),
        )
    }

    @Test
    fun `an override listed at a reading its own clock skips moves on the series' clock from its instant`() {
        // Daily at 10:00 London from 1 March 2024, the user in London; 10
        // March's moved to 02:30 New York, which its clocks skip, listed at
        // 07:30 UTC with that reading. Its block dragged an hour on for all
        // events: Saturday the 9th's drawn at 11:00, an hour on, not read
        // from 02:30 on London's clock. Saturday's chip dragged a day on: the
        // override drawn at 07:30 UTC on the 11th, a day on London's clock,
        // where written, not from 02:30 on New York's.
        assertEquals(
            "THE POINT: 11:00 on the 9th; 07:30 on the 11th",
            listOf(listOf(utc("2024-03-09T11:00:00Z")), listOf(utc("2024-03-11T07:30:00Z"))),
            listOf(skipped(true), skipped(false)),
        )
    }

    /**
     * Daily at 10:00 London from 1 March 2024, 10 March's moved to 02:30 New
     * York, which its clocks skip, listed at 07:30 UTC with that reading, for a
     * user in London: with [grid], that block dragged an hour on for all
     * events, and where Saturday the 9th's is drawn at once; else Saturday's
     * chip dragged a day on, and where the override is drawn at once.
     */
    private fun skipped(grid: Boolean): List<Long> {
        weekly = true
        kept = """[{"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
            {"name": "DTSTART", "params": {"TZID": ["Europe/London"]}, "value": "20240301T100000"},
            {"name": "DTEND", "params": {"TZID": ["Europe/London"]}, "value": "20240301T110000"},
            {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
        ], "components": []}, {"name": "VEVENT", "properties": [
            {"name": "UID", "params": {}, "value": "uid-1"},
            {"name": "SUMMARY", "params": {}, "value": "Early"},
            {"name": "RECURRENCE-ID", "params": {"TZID": ["Europe/London"]}, "value": "20240310T100000"},
            {"name": "DTSTART", "params": {"TZID": ["America/New_York"]}, "value": "20240310T023000"},
            {"name": "DTEND", "params": {"TZID": ["America/New_York"]}, "value": "20240310T033000"}
        ], "components": []}]"""
        val early = utc("2024-03-10T07:30:00Z")
        val saturday = utc("2024-03-09T10:00:00Z")
        extra = listOf(
            saturday to """{"event": "e1", "calendar": "c1", "summary": "Stand-up", "start": $saturday, "finish": ${saturday + 3_600},
                "recurring": true, "zone": {"start": "Europe/London", "finish": "Europe/London"}}""",
            early to """{"event": "e1", "calendar": "c1", "summary": "Early", "start": $early, "finish": ${early + 3_600}, "recurring": true,
                "exception": true, "occurrence": ${utc("2024-03-10T10:00:00Z")}, "reading": "20240310T023000",
                "zone": {"start": "America/New_York", "finish": "America/New_York"}}""",
        )
        val model = model()
        model.view(CalendarsSection.MONTH)
        model.anchor(LocalDate.of(2024, 3, 1))
        until { listOf(saturday, early).all { at -> model.uiState.value.instances.any { it.start == at } } }
        val said = said(model)
        reading = CountDownLatch(1)
        if (grid) {
            model.move(model.uiState.value.instances.first { it.start == early }, early + 3_600, early + 7_200, org.mochios.calendars.ui.editor.Scope.ALL)
        } else {
            model.move(model.uiState.value.instances.first { it.start == saturday }, LocalDate.of(2024, 3, 10), org.mochios.calendars.ui.editor.Scope.ALL)
        }
        val drawn = model.uiState.value.instances
            .filter { it.event == "e1" && it.readonly && (if (grid) !it.exception && it.start < early else it.exception) }
            .map { it.start }
        reading?.countDown()
        until { said.isNotEmpty() }
        written = ""
        reading = null
        return drawn
    }
}
