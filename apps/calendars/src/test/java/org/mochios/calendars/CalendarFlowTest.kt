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
 * A drag is [EventMoveTest]'s.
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

    /** The stored event's version, which a write moves on. */
    @Volatile private var version = 1

    /** Whether calendar changes fail. */
    @Volatile private var refusing = false

    /** The preferences the server holds, as its JSON. */
    @Volatile private var preferences = "{}"

    /**
     * Held until released: the preferences write, and a listing that starts
     * at or after [held], which answers with a concert at its start, or with
     * [failing], refuses. [first] and [last] are the first and last events
     * the bounds report; a first of 0 is none.
     */
    @Volatile private var first = 0L
    @Volatile private var saving: CountDownLatch? = null
    @Volatile private var paging: CountDownLatch? = null
    @Volatile private var held = Long.MAX_VALUE

    /** Holds the calendars list's answer until released. */
    @Volatile private var hold: CountDownLatch? = null

    /** Whether every events listing answers slowly, so a newer load overtakes it. */
    @Volatile private var slow = false
    @Volatile private var last = 0L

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
                    "-/events/get" -> ok(stored())
                    "-/calendars/rename", "-/calendars/colour", "-/calendars/delete" ->
                        if (refusing) MockResponse().setResponseCode(500).setBody("""{"error": "down"}""") else ok("{}")
                    "-/events/update" -> {
                        version++
                        ok(stored())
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
                        holding in query.split(",") -> ok(
                            """{"instances": [{"event": "e1", "calendar": "$holding", "summary": "Stand-up",
                                "start": $start, "finish": ${start + 3_600}}], "truncated": false}""",
                        )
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

    private fun stored() = """{"event": {"id": "e1", "calendar": "$holding", "etag": "v$version", "components": []}}"""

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
}
