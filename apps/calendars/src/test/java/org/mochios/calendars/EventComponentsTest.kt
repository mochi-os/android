// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import org.mochios.android.util.Zones
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.mochios.android.sync.CalendarsMapping
import org.mochios.android.sync.EventComponent
import org.mochios.android.sync.EventProperty
import org.mochios.android.sync.property
import org.mochios.calendars.model.Zone
import org.mochios.calendars.ui.editor.EventForm
import org.mochios.calendars.ui.editor.Frequency
import org.mochios.calendars.ui.editor.Reading
import org.mochios.calendars.ui.editor.Recurrence
import org.mochios.calendars.ui.editor.Scope
import org.mochios.calendars.ui.editor.components
import org.mochios.calendars.ui.editor.draft
import org.mochios.calendars.ui.editor.duplicate
import org.mochios.calendars.ui.editor.excluded
import org.mochios.calendars.ui.editor.follow
import org.mochios.calendars.ui.editor.matches
import org.mochios.calendars.ui.editor.moved
import org.mochios.calendars.ui.editor.named
import org.mochios.calendars.ui.editor.shifted
import org.mochios.calendars.ui.editor.truncated
import org.mochios.calendars.ui.editor.moveOccurrence
import org.mochios.calendars.ui.editor.single
import org.mochios.calendars.ui.editor.written
import org.mochios.calendars.ui.editor.advanced
import org.mochios.calendars.ui.editor.instant
import org.mochios.calendars.ui.editor.picked
import org.mochios.calendars.model.Hours
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The tree the editor sends: what "This event" and "All events" each change,
 * and what survives either.
 */
class EventComponentsTest {

    private val LONDON = "Europe/London"

    /** 2026-09-22 10:00 and 11:00 in London, and the same hour a week later. */
    private val TEN = 1_790_067_600L
    private val ELEVEN = 1_790_071_200L
    private val NEXT = 1_790_672_400L
    private val NEXT_END = 1_790_676_000L

    private fun master(rrule: String? = "FREQ=WEEKLY") = EventComponent(
        name = "VEVENT",
        properties = listOfNotNull(
            property("UID", "uid-1@mochi"),
            property("ORGANIZER", "mailto:a@b.c"),
            property("SUMMARY", "Stand-up"),
            property("DTSTART", "20260922T100000", "TZID", LONDON),
            property("DTEND", "20260922T110000", "TZID", LONDON),
            rrule?.let { property("RRULE", it) },
        ),
    )

    private fun override(summary: String = "Stand-up, moved") = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", summary),
            property("RECURRENCE-ID", "20260929T100000", "TZID", LONDON),
            property("DTSTART", "20260929T140000", "TZID", LONDON),
            property("DTEND", "20260929T150000", "TZID", LONDON),
        ),
    )

    private fun form(
        title: String = "Stand-up",
        start: Long = NEXT,
        finish: Long = NEXT_END,
        occurrence: Long = NEXT,
        series: Long = TEN,
        recurrence: Recurrence = Recurrence(Frequency.WEEKLY),
        reminders: List<Int> = emptyList(),
    ) = EventForm(
        title = title,
        start = start,
        finish = finish,
        zone = Zone(LONDON, LONDON),
        recurrence = recurrence,
        reminders = reminders,
        occurrence = occurrence,
        series = series,
    )

    private fun start(component: EventComponent) =
        CalendarsMapping.moment(component.property("DTSTART")!!) / 1000

    private fun finish(component: EventComponent) =
        CalendarsMapping.moment(component.property("DTEND")!!) / 1000

    // ---- this event ----

    @Test
    fun `this event adds an override and leaves the master alone`() {
        val tree = components(form(title = "Just this one"), listOf(master()), Scope.ONE)
        assertEquals(2, tree.size)
        assertEquals("Stand-up", tree[0].value("SUMMARY"))
        assertEquals(TEN, start(tree[0]))
        assertEquals("FREQ=WEEKLY", tree[0].value("RRULE"))
        assertEquals("Just this one", tree[1].value("SUMMARY"))
        assertEquals(NEXT, CalendarsMapping.moment(tree[1].property("RECURRENCE-ID")!!) / 1000)
        assertNull("an override owns no rule of its own", tree[1].property("RRULE"))
    }

    @Test
    fun `this event replaces an override that was already there`() {
        val tree = components(
            form(title = "Moved again", start = NEXT + 7200, finish = NEXT_END + 7200),
            listOf(master(), override()),
            Scope.ONE,
        )
        assertEquals(2, tree.size)
        assertEquals("Moved again", tree[1].value("SUMMARY"))
        assertEquals(NEXT + 7200, start(tree[1]))
        assertEquals(NEXT, CalendarsMapping.moment(tree[1].property("RECURRENCE-ID")!!) / 1000)
    }

    @Test
    fun `this event keeps the other overrides`() {
        val other = override("Another week").let {
            it.copy(
                properties = it.properties.map { property ->
                    if (property.name == "RECURRENCE-ID") {
                        property.copy(value = "20261006T100000")
                    } else {
                        property
                    }
                },
            )
        }
        val tree = components(form(), listOf(master(), other), Scope.ONE)
        assertEquals(3, tree.size)
        assertTrue(tree.any { it.value("SUMMARY") == "Another week" })
    }

    // ---- all events ----

    @Test
    fun `all events moves the series by however far the occurrence moved`() {
        // The user opened the 29th and pushed it two hours later.
        val tree = components(
            form(start = NEXT + 7200, finish = NEXT_END + 7200),
            listOf(master()),
            Scope.ALL,
        )
        assertEquals("the master moves by two hours, not onto the 29th", TEN + 7200, start(tree[0]))
        assertEquals(ELEVEN + 7200, finish(tree[0]))
    }

    @Test
    fun `all events leaves the series where it was when only the title changed`() {
        val tree = components(form(title = "Renamed"), listOf(master()), Scope.ALL)
        assertEquals(TEN, start(tree[0]))
        assertEquals(ELEVEN, finish(tree[0]))
        assertEquals("Renamed", tree[0].value("SUMMARY"))
    }

    @Test
    fun `all events keeps the overrides of other occurrences`() {
        // Opened on the first occurrence; the 29th's override stays.
        val tree = components(
            form(start = TEN, finish = ELEVEN, occurrence = TEN),
            listOf(master(), override()),
            Scope.ALL,
        )
        assertEquals(2, tree.size)
        assertEquals("Stand-up, moved", tree[1].value("SUMMARY"))
    }

    @Test
    fun `all events from a changed occurrence makes the form the series and replaces its override`() {
        // The 29th, moved to 14:00, opened as the editor shows it: its own
        // values and the series' rule. Given a location, then saved to all.
        val opened = form(title = "Stand-up, moved", start = NEXT + 14_400, finish = NEXT_END + 14_400)
        val tree = components(
            opened.copy(location = "Room 2"),
            listOf(master(), override()),
            Scope.ALL,
        )
        assertEquals(1, tree.size)
        assertEquals("FREQ=WEEKLY", tree[0].value("RRULE"))
        assertEquals("the series moves to 14:00, not onto the 29th", TEN + 14_400, start(tree[0]))
        assertEquals("Stand-up, moved", tree[0].value("SUMMARY"))
        assertEquals("Room 2", tree[0].value("LOCATION"))
    }

    @Test
    fun `a new event is built from the form as it stands`() {
        val tree = components(
            EventForm(title = "One off", start = TEN, finish = ELEVEN, zone = Zone(LONDON, LONDON)),
            emptyList(),
            Scope.ALL,
        )
        assertEquals(1, tree.size)
        assertEquals(TEN, start(tree[0]))
        assertEquals(ELEVEN, finish(tree[0]))
        assertNull(tree[0].property("RRULE"))
    }

    // ---- what survives ----

    @Test
    fun `properties the editor has no field for survive the edit`() {
        val tree = components(form(title = "Renamed"), listOf(master()), Scope.ALL)
        assertEquals("mailto:a@b.c", tree[0].value("ORGANIZER"))
        assertEquals("uid-1@mochi", tree[0].value("UID"))
    }

    // ---- a copy of an edited form ----

    @Test
    fun `a copy of this event carries the edits and drops the repeat`() {
        val copy = duplicate(form(title = "Renamed").copy(colour = "#f87171"), Scope.ONE, listOf(master()), LONDON)
        assertEquals("Renamed", copy.title)
        assertEquals("#f87171", copy.colour)
        assertEquals(NEXT, copy.start)
        assertEquals(NEXT_END, copy.finish)
        assertNull(copy.recurrence.rule())
        assertEquals(0L, copy.occurrence)
        assertEquals(0L, copy.series)
    }

    @Test
    fun `a copy of all events carries the edits onto the series' own start`() {
        // The occurrence a week on, moved by an hour: the series copy starts an hour after the series did.
        val copy = duplicate(
            form(title = "Renamed", start = NEXT + 3_600, finish = NEXT_END + 3_600),
            Scope.ALL,
            listOf(master()),
            LONDON,
        )
        assertEquals("Renamed", copy.title)
        assertEquals(TEN + 3_600, copy.start)
        assertEquals(ELEVEN + 3_600, copy.finish)
        assertEquals("FREQ=WEEKLY", copy.recurrence.rule())
        assertEquals(0L, copy.occurrence)
    }

    /** How [seconds] reads on London's clock, as `yyyyMMdd'T'HHmmss`. */
    private fun reads(seconds: Long) = java.time.Instant.ofEpochSecond(seconds).atZone(java.time.ZoneId.of(LONDON))
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))

    /**
     * A daily London series at 09:00 from Wednesday 23 October 2024, whose
     * Saturday occurrence, in summer time, was moved to 09:00 on Sunday the
     * 27th, in winter time: London's clocks go back that morning.
     */
    private fun autumn(): List<EventComponent> = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241023T090000", "TZID", LONDON),
                property("DTEND", "20241023T100000", "TZID", LONDON),
                property("RRULE", "FREQ=DAILY"),
            ),
        ),
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up, a day late"),
                property("RECURRENCE-ID", "20241026T090000", "TZID", LONDON),
                property("DTSTART", "20241027T090000", "TZID", LONDON),
                property("DTEND", "20241027T100000", "TZID", LONDON),
            ),
        ),
    )

    @Test
    fun `a copy of all events from an override moved across a clock change lands on the series by the clock`() {
        // The override opened, renamed and copied whole: a day on from the
        // series' first occurrence, at 09:00 as the form shows.
        val tree = autumn()
        val form = draft(tree[1], LONDON).copy(
            title = "Renamed",
            recurrence = Recurrence(Frequency.DAILY),
            occurrence = london("20241026T090000"),
            series = london("20241023T090000"),
        )
        val copy = duplicate(form, Scope.ALL, tree, LONDON)
        assertEquals(
            "THE POINT: 09:00 to 10:00 on the 24th, not 10:00 to 11:00",
            listOf("20241024T090000", "20241024T100000"),
            listOf(reads(copy.start), reads(copy.finish)),
        )
        assertEquals(
            "where saving the form to the series puts the series",
            components(form, tree, Scope.ALL, LONDON)[0].value("DTSTART"),
            reads(copy.start),
        )
    }

    // ---- colour and link ----

    private fun coloured() = master().let {
        it.copy(properties = it.properties + property("COLOR", "#22c55e") + property("URL", "https://example.org/a"))
    }

    @Test
    fun `an event's colour and link open in the editor`() {
        val opened = draft(coloured(), LONDON)
        assertEquals("#22c55e", opened.colour)
        assertEquals("https://example.org/a", opened.url)
    }

    @Test
    fun `a colour and link set in the editor are saved`() {
        val tree = components(form().copy(colour = "#f87171", url = "https://example.org/b"), listOf(master()), Scope.ALL)
        assertEquals("#f87171", tree[0].value("COLOR"))
        assertEquals("https://example.org/b", tree[0].value("URL"))
    }

    @Test
    fun `a cleared colour and link are dropped`() {
        val tree = components(form(), listOf(coloured()), Scope.ALL)
        assertNull(tree[0].property("COLOR"))
        assertNull(tree[0].property("URL"))
    }

    // ---- tentative ----

    private fun status(value: String) = master().let { it.copy(properties = it.properties + property("STATUS", value)) }

    private fun statuses(component: EventComponent) =
        component.properties.filter { it.name == "STATUS" }.map { it.value }

    @Test
    fun `an event opens as tentative only when its status says so`() {
        assertTrue(draft(status("TENTATIVE"), LONDON).tentative)
        assertFalse(draft(status("CONFIRMED"), LONDON).tentative)
        assertFalse(draft(master(), LONDON).tentative)
    }

    @Test
    fun `tentative set in the editor is saved once, in place of any other status`() {
        val on = form().copy(tentative = true)
        assertEquals(listOf("TENTATIVE"), statuses(components(on, listOf(master()), Scope.ALL)[0]))
        assertEquals(listOf("TENTATIVE"), statuses(components(on, listOf(status("CONFIRMED")), Scope.ALL)[0]))
        assertEquals(listOf("TENTATIVE"), statuses(components(on, listOf(status("TENTATIVE")), Scope.ALL)[0]))
    }

    @Test
    fun `tentative turned off clears it, leaving a confirmed or cancelled status alone`() {
        assertEquals(emptyList<String>(), statuses(components(form(), listOf(status("TENTATIVE")), Scope.ALL)[0]))
        assertEquals(listOf("CANCELLED"), statuses(components(form(), listOf(status("CANCELLED")), Scope.ALL)[0]))
        assertEquals(listOf("CONFIRMED"), statuses(components(form(), listOf(status("CONFIRMED")), Scope.ALL)[0]))
    }

    @Test
    fun `exclusions survive while the rule does, and go with it`() {
        val excluded = master().let {
            it.copy(properties = it.properties + property("EXDATE", "20261006T100000", "TZID", LONDON))
        }
        val kept = components(form(), listOf(excluded), Scope.ALL)
        assertEquals(1, kept[0].all("EXDATE").size)

        val dropped = components(
            form(recurrence = Recurrence(Frequency.NEVER)),
            listOf(excluded),
            Scope.ALL,
        )
        assertNull("a series that no longer repeats has nothing to exclude", dropped[0].property("RRULE"))
        assertEquals(0, dropped[0].all("EXDATE").size)
    }

    @Test
    fun `each reminder becomes a VALARM, replacing the ones the event had`() {
        val carried = master().let { it.copy(components = listOf(CalendarsMapping.alarm(60, "Stand-up"))) }
        val tree = components(form(reminders = listOf(15, 1440)), listOf(carried), Scope.ALL)
        val triggers = tree[0].components.filter { it.name == "VALARM" }.map { it.value("TRIGGER") }
        assertEquals(listOf("-PT15M", "-PT1440M"), triggers)
    }

    @Test
    fun `an event's every reminder survives a save that changed something else`() {
        val carried = master().copy(
            components = listOf(CalendarsMapping.alarm(10, "Stand-up"), CalendarsMapping.alarm(60, "Stand-up")),
        )
        val read = draft(carried, LONDON)
        assertEquals(listOf(10, 60), read.reminders)
        val tree = components(read.copy(title = "Renamed"), listOf(carried), Scope.ALL)
        val triggers = tree[0].components.filter { it.name == "VALARM" }.map { it.value("TRIGGER") }
        assertEquals(listOf("-PT10M", "-PT60M"), triggers)
    }

    // ---- a description written as HTML ----

    @Test
    fun `a series cut by this and following opens ending before the cut`() {
        // A daily 10:00 London series cut at the 29th's occurrence ends a second before it.
        val cut = truncated(listOf(master("FREQ=DAILY")), NEXT)!!.first()
        assertEquals("FREQ=DAILY;UNTIL=20260929T085959Z", cut.value("RRULE"))
        assertEquals(java.time.LocalDate.of(2026, 9, 28), draft(cut, LONDON).recurrence.until)
    }

    private val HTML = "PNR: 2YHEIJ<br>Class: <b>Business</b> &amp; lounge"
    private val TEXT = "PNR: 2YHEIJ\nClass: Business & lounge"

    private fun described() = master().let { it.copy(properties = it.properties + property("DESCRIPTION", HTML)) }

    @Test
    fun `an HTML description opens in the editor as its text`() {
        val read = draft(described(), LONDON)
        assertEquals(TEXT, read.description)
        assertEquals(HTML, read.original)
    }

    @Test
    fun `an HTML description keeps its markup through a save that changed something else`() {
        val carried = described()
        val tree = components(draft(carried, LONDON).copy(title = "Renamed"), listOf(carried), Scope.ALL)
        assertEquals(HTML, tree[0].value("DESCRIPTION"))
    }

    @Test
    fun `an HTML description keeps its markup on one occurrence's override`() {
        val carried = described()
        val read = draft(carried, LONDON, NEXT).copy(title = "Just once", occurrence = NEXT, series = TEN)
        val tree = components(read, listOf(carried), Scope.ONE)
        val override = tree.single { it.property("RECURRENCE-ID") != null }
        assertEquals(HTML, override.value("DESCRIPTION"))
    }

    @Test
    fun `an edited HTML description is saved as the text typed`() {
        val carried = described()
        val read = draft(carried, LONDON)
        val tree = components(read.copy(description = read.description + "\nSeat 2A"), listOf(carried), Scope.ALL)
        assertEquals("$TEXT\nSeat 2A", tree[0].value("DESCRIPTION"))
    }

    @Test
    fun `a cleared HTML description is dropped`() {
        val carried = described()
        val tree = components(draft(carried, LONDON).copy(description = ""), listOf(carried), Scope.ALL)
        assertNull(tree[0].property("DESCRIPTION"))
    }

    // ---- a rich copy of the description another client keeps ----

    private fun enriched() = master().let {
        it.copy(
            properties = it.properties + property("DESCRIPTION", "Gate 12") +
                property(CalendarsMapping.ALTERNATIVE, "<p>Gate <b>12</b></p>", "FMTTYPE", "text/html"),
        )
    }

    @Test
    fun `another client's rich copy of the description stays while the description is unchanged`() {
        val carried = enriched()
        val tree = components(draft(carried, LONDON).copy(title = "Renamed"), listOf(carried), Scope.ALL)
        assertEquals("<p>Gate <b>12</b></p>", tree[0].value(CalendarsMapping.ALTERNATIVE))
    }

    @Test
    fun `another client's rich copy goes once the description is edited, so it cannot show the old text`() {
        val carried = enriched()
        val tree = components(draft(carried, LONDON).copy(description = "Gate 14"), listOf(carried), Scope.ALL)
        assertEquals("Gate 14", tree[0].value("DESCRIPTION"))
        assertNull(tree[0].property(CalendarsMapping.ALTERNATIVE))
    }

    @Test
    fun `alarms the reminder setting cannot say are kept`() {
        fun alarm(trigger: String, parameter: String? = null, argument: String? = null) =
            EventComponent("VALARM", listOf(property("TRIGGER", trigger, parameter, argument)))
        val carried = master().copy(
            components = listOf(
                alarm("-PT1H"),
                alarm("-PT30M", "RELATED", "END"),
                alarm("20260922T090000Z", "VALUE", "DATE-TIME"),
                alarm("PT10M"),
            ),
        )
        val tree = components(form(reminders = listOf(15)), listOf(carried), Scope.ALL)
        val triggers = tree[0].components.filter { it.name == "VALARM" }.map { it.value("TRIGGER") }
        assertEquals(listOf("-PT30M", "20260922T090000Z", "PT10M", "-PT15M"), triggers)
    }

    @Test
    fun `every alarm the setting can say is read, once each`() {
        fun alarm(trigger: String, parameter: String? = null, argument: String? = null) =
            EventComponent("VALARM", listOf(property("TRIGGER", trigger, parameter, argument)))
        val all = master().copy(
            components = listOf(alarm("-PT15M", "RELATED", "END"), alarm("-PT30M"), alarm("-P1D"), alarm("-PT30M")),
        )
        assertEquals(listOf(30, 1440), draft(all, LONDON).reminders)
        val end = master().copy(components = listOf(alarm("-PT15M", "RELATED", "END")))
        assertEquals(emptyList<Int>(), draft(end, LONDON).reminders)
    }

    @Test
    fun `no reminder leaves no VALARM`() {
        val carried = master().let { it.copy(components = listOf(CalendarsMapping.alarm(60, "Stand-up"))) }
        val tree = components(form(reminders = emptyList()), listOf(carried), Scope.ALL)
        assertTrue(tree[0].components.none { it.name == "VALARM" })
    }

    // ---- removing one occurrence ----

    // ---- one occurrence to another calendar ----

    @Test
    fun `an occurrence alone is the form with nothing of the series on it`() {
        val tree = single(form(title = "Elsewhere"), listOf(master(), override()))
        assertEquals(1, tree.size)
        assertEquals("Elsewhere", tree[0].value("SUMMARY"))
        assertEquals(NEXT, start(tree[0]))
        assertNull(tree[0].property("RRULE"))
        assertNull(tree[0].property("RECURRENCE-ID"))
        assertNull(tree[0].property("EXDATE"))
    }

    @Test
    fun `an occurrence with no override of its own carries the master's other properties`() {
        val tree = single(form(), listOf(master()))
        assertEquals("mailto:a@b.c", tree[0].value("ORGANIZER"))
        assertNull(tree[0].property("RRULE"))
    }

    @Test
    fun `a moved occurrence is created, then excluded from the series`() = runBlocking {
        val steps = mutableListOf<String>()
        val created = moveOccurrence(
            create = { steps.add("create"); "copy" },
            exclude = { steps.add("exclude") },
            delete = { steps.add("delete $it") },
        )
        assertEquals("copy", created)
        assertEquals(listOf("create", "exclude"), steps)
    }

    @Test
    fun `a series that cannot be written takes the copy back`() = runBlocking {
        val steps = mutableListOf<String>()
        val failure = runCatching {
            moveOccurrence(
                create = { steps.add("create"); "copy" },
                exclude = { throw IllegalStateException("changed") },
                delete = { steps.add("delete $it") },
            )
        }
        assertTrue(failure.isFailure)
        assertEquals("changed", failure.exceptionOrNull()?.message)
        assertEquals(listOf("create", "delete copy"), steps)
    }

    // The copy's taking back was cut short by the editor being left, and the
    // series' failure was thrown in its place: the editor said that failure
    // over a screen no longer there.
    @Test
    fun `a move cancelled while its copy is taken back throws the cancellation`() = runBlocking {
        val cancellation = kotlinx.coroutines.CancellationException("left")
        val thrown = runCatching {
            moveOccurrence(
                create = { "copy" },
                exclude = { throw IllegalStateException("changed") },
                delete = { throw cancellation },
            )
        }.exceptionOrNull()
        // The move runs apart from its caller's cancellation, and a
        // cancellation thrown out of it may come back as a copy carrying its
        // caller's stack, so it is known by its type and message.
        assertTrue(
            "THE POINT: the cancellation, not the series' failure: $thrown",
            thrown is kotlinx.coroutines.CancellationException && thrown.message == cancellation.message,
        )
    }

    /**
     * A move whose editor is left once the copy is made, the series' answer
     * then [answering] it; the steps that ran, and whether the editor went on.
     */
    private fun leftMidway(answering: () -> Unit): Pair<List<String>, Boolean> = runBlocking {
        val steps = java.util.Collections.synchronizedList(mutableListOf<String>())
        val excluding = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        var went = false
        val editor = launch {
            moveOccurrence(
                create = { steps.add("create"); "copy" },
                exclude = {
                    excluding.complete(Unit)
                    answer.await()
                    answering()
                    steps.add("exclude")
                },
                // Suspends, as a request does: a cancelled coroutine is refused it.
                delete = { copy -> yield(); steps.add("delete $copy") },
            )
            went = true
        }
        withTimeout(5_000) { excluding.await() }
        editor.cancel()
        answer.complete(Unit)
        withTimeout(5_000) { editor.join() }
        steps.toList() to went
    }

    // The editor left while the series was written: the copy's taking back
    // was refused by the cancelled coroutine, leaving the occurrence in both
    // calendars.
    @Test
    fun `a move left while the series is written that fails still takes the copy back`() {
        val (steps, _) = leftMidway { throw IllegalStateException("changed") }
        assertEquals("THE POINT: the copy is taken back once the editor is gone", listOf("create", "delete copy"), steps)
    }

    @Test
    fun `a move left while the series is written that takes it keeps the copy`() {
        val (steps, went) = leftMidway { }
        assertEquals("THE POINT: the series' answer is awaited, and the moved copy kept", listOf("create", "exclude"), steps)
        assertFalse("and the editor goes no further", went)
    }

    @Test
    fun `excluding an occurrence adds an EXDATE and drops its override`() {
        val tree = excluded(listOf(master(), override()), NEXT)
        assertEquals(1, tree.size)
        assertEquals(NEXT, CalendarsMapping.moment(tree[0].all("EXDATE").single()) / 1000)
        assertNotNull(tree[0].property("RRULE"))
    }

    @Test
    fun `excluding an occurrence keeps the overrides of the others`() {
        val other = override("Another week").let {
            it.copy(
                properties = it.properties.map { property ->
                    if (property.name == "RECURRENCE-ID") property.copy(value = "20261006T100000") else property
                },
            )
        }
        val tree = excluded(listOf(master(), override(), other), NEXT)
        assertEquals(2, tree.size)
        assertEquals("Another week", tree[1].value("SUMMARY"))
    }

    // ---- zones ----

    private val NEW_YORK = "America/New_York"

    @Test
    fun `each end is stamped in its own zone`() {
        val tree = components(
            EventForm(title = "Flight", start = TEN, finish = ELEVEN, zone = Zone(LONDON, NEW_YORK)),
            emptyList(),
            Scope.ALL,
        )
        val starts = tree[0].property("DTSTART")!!
        val finishes = tree[0].property("DTEND")!!
        assertEquals(LONDON, starts.parameter("TZID"))
        assertEquals(NEW_YORK, finishes.parameter("TZID"))
        // 10:00 London is 05:00 New York; the instant is the same either way.
        assertEquals("20260922T100000", starts.value)
        assertEquals("20260922T060000", finishes.value)
        assertEquals(TEN, start(tree[0]))
        assertEquals(ELEVEN, finish(tree[0]))
    }

    @Test
    fun `a finish zone left blank follows the start zone`() {
        val tree = components(
            EventForm(title = "One off", start = TEN, finish = ELEVEN, zone = Zone(LONDON, "")),
            emptyList(),
            Scope.ALL,
        )
        assertEquals(LONDON, tree[0].property("DTEND")!!.parameter("TZID"))
    }

    @Test
    fun `reading takes each end's own TZID`() {
        val component = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("DTSTART", "20260922T100000", "TZID", LONDON),
                property("DTEND", "20260922T060000", "TZID", NEW_YORK),
            ),
        )
        assertEquals(Zone(LONDON, NEW_YORK), written(component, "Pacific/Auckland"))
    }

    @Test
    fun `reading a DTEND without a TZID follows the start`() {
        val component = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("DTSTART", "20260922T100000", "TZID", LONDON),
                property("DTEND", "20260922T100000Z"),
            ),
        )
        assertEquals(Zone(LONDON, LONDON), written(component, "Pacific/Auckland"))
    }

    @Test
    fun `reading a start in UTC keeps UTC, and one with no zone at all the user's`() {
        val utc = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("DTSTART", "20260922T090000Z"),
                property("DTEND", "20260922T100000Z"),
            ),
        )
        val floating = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("DTSTART", "20260922T090000"),
                property("DTEND", "20260922T100000"),
            ),
        )
        assertEquals(
            listOf(Zone(CalendarsMapping.UTC, CalendarsMapping.UTC), Zone("Pacific/Auckland", "Pacific/Auckland")),
            listOf(written(utc, "Pacific/Auckland"), written(floating, "Pacific/Auckland")),
        )
    }

    @Test
    fun `the finish zone follows the start zone while the two are equal`() {
        assertEquals(Zone(NEW_YORK, NEW_YORK), follow(Zone(LONDON, LONDON), NEW_YORK))
    }

    @Test
    fun `the finish zone stops following once set apart`() {
        assertEquals(Zone("Asia/Tokyo", NEW_YORK), follow(Zone(LONDON, NEW_YORK), "Asia/Tokyo"))
    }

    /** A platform that resolves zones as ICU does, where Asia/Kolkata's own name is Asia/Calcutta. */
    private val icu = object : Zones.Registry {
        override fun canonical(zone: String): String? =
            mapOf("Asia/Kolkata" to "Asia/Calcutta", "Asia/Calcutta" to "Asia/Calcutta")[zone]

        override fun places(): Collection<String> = emptyList()
    }

    @Test
    fun `the finish zone follows the start zone while the two are one zone under two names`() {
        assertEquals(Zone(NEW_YORK, NEW_YORK), follow(Zone("Asia/Calcutta", "Asia/Kolkata"), NEW_YORK, icu))
    }

    @Test
    fun `a time moved to another zone keeps its clock reading`() {
        // 10:00 London on the 22nd reads 10:00 New York five hours later.
        assertEquals(TEN + 5 * 3600, moved(TEN, LONDON, NEW_YORK))
        assertEquals(TEN, moved(TEN, LONDON, LONDON))
    }

    // ---- an occurrence moved by "This event" ----

    /** The override of the 29th starts at 14:00, where the listing gives it. */
    private val MOVED = NEXT + 4 * 3600

    @Test
    fun `an all-day occurrence the listing gives at the user's midnight is named by its date`() {
        val series = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("DTSTART", "20260922", "VALUE", "DATE"),
                property("DTEND", "20260923", "VALUE", "DATE"),
                property("RRULE", "FREQ=WEEKLY"),
            ),
        )
        val moved = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("RECURRENCE-ID", "20260929", "VALUE", "DATE"),
                property("DTSTART", "20261001", "VALUE", "DATE"),
                property("DTEND", "20261002", "VALUE", "DATE"),
            ),
        )
        fun midnight(day: Int, zone: String) =
            java.time.LocalDate.of(2026, 9, 1).plusDays(day - 1L).atStartOfDay(java.time.ZoneId.of(zone)).toEpochSecond()
        assertEquals(midnight(29, "UTC"), named(listOf(series, moved), midnight(29, NEW_YORK), NEW_YORK))
    }

    @Test
    fun `this event on a moved occurrence replaces its override rather than adding one`() {
        val tree = listOf(master(), override())
        val opened = named(tree, NEXT, LONDON)
        val saved = components(
            form(title = "Moved again", start = MOVED + 3600, finish = MOVED + 7200, occurrence = opened),
            tree,
            Scope.ONE,
            LONDON,
        )
        assertEquals(2, saved.size)
        assertEquals("Moved again", saved[1].value("SUMMARY"))
        assertEquals(NEXT, CalendarsMapping.moment(saved[1].property("RECURRENCE-ID")!!) / 1000)
        val gone = excluded(tree, opened, LONDON)
        assertEquals(1, gone.size)
        assertEquals(NEXT, CalendarsMapping.moment(gone[0].all("EXDATE").single()) / 1000)
    }

    // ---- an override for this and future occurrences ----

    /**
     * Daily at 11:00 in London from 2 October 2026, [rule] its repeat, whose
     * occurrences from the 5th on an override for this and future
     * occurrences moved to 12:00 and renamed Later; with [also] beside it.
     */
    private fun ranging(rule: String = "FREQ=DAILY", vararg also: EventComponent) = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-6@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20261002T110000", "TZID", LONDON),
                property("DTEND", "20261002T120000", "TZID", LONDON),
                property("RRULE", rule),
            ),
        ),
        ruling("20261005"),
    ) + also

    /** An override for this and future occurrences from [day]'s, at 12:00 and renamed Later. */
    private fun ruling(day: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-6@mochi"),
            property("SUMMARY", "Later"),
            EventProperty("RECURRENCE-ID", mapOf("TZID" to listOf(LONDON), "RANGE" to listOf("THISANDFUTURE")), "${day}T110000"),
            property("DTSTART", "${day}T120000", "TZID", LONDON),
            property("DTEND", "${day}T130000", "TZID", LONDON),
        ),
    )

    /** Each override's `RECURRENCE-ID`, its `RANGE`, its start and its title. */
    private fun ruled(tree: List<EventComponent>) = tree.filter { it.exception() }.map { override ->
        val named = override.property("RECURRENCE-ID")!!
        listOf(named.value, named.parameter("RANGE"), override.value("DTSTART"), override.value("SUMMARY"))
    }.sortedBy { it[0] }

    /** The 5th at 11:00 in London, the occurrence the override for this and future occurrences names. */
    private val FIFTH = utc("2026-10-05T10:00:00Z")

    /**
     * "This event" on the occurrence an override for this and future
     * occurrences names writes the edit as that occurrence's alone and moves
     * the override on to the next occurrence, its start a day on and its
     * range kept, so the occurrences after the 5th stay at 12:00 and Later.
     */
    @Test
    fun `this event on a range override's own occurrence keeps the later occurrences governed`() {
        val tree = ranging()
        val form = draft(tree[1], LONDON).copy(title = "Later, just this once", occurrence = FIFTH)
        assertEquals(
            "THE POINT: the range on from the 6th, the 5th's own",
            listOf(
                listOf("20261005T110000", null, "20261005T120000", "Later, just this once"),
                listOf("20261006T110000", "THISANDFUTURE", "20261006T120000", "Later"),
            ),
            ruled(components(form, tree, Scope.ONE, LONDON)),
        )
    }

    /** Deleting that occurrence alone leaves the later ones governed the same way. */
    @Test
    fun `this event deleted on a range override's own occurrence keeps the later occurrences governed`() {
        val tree = excluded(ranging(), FIFTH, LONDON)
        assertEquals("20261005T110000", tree[0].value("EXDATE"))
        assertEquals(
            "THE POINT: the range on from the 6th",
            listOf(listOf("20261006T110000", "THISANDFUTURE", "20261006T120000", "Later")),
            ruled(tree),
        )
    }

    /**
     * The range moves on to the first later occurrence with no override of
     * its own; it goes where none follows, or where a later override for
     * this and future occurrences takes over first.
     */
    @Test
    fun `a range override moves past an occurrence with its own override, and goes where it governs nothing after`() {
        val sixth = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-6@mochi"),
                property("SUMMARY", "Sixth"),
                property("RECURRENCE-ID", "20261006T110000", "TZID", LONDON),
                property("DTSTART", "20261006T090000", "TZID", LONDON),
                property("DTEND", "20261006T100000", "TZID", LONDON),
            ),
        )
        assertEquals(
            "THE POINT: past the 6th's own, onto the 7th",
            listOf(
                listOf("20261006T110000", null, "20261006T090000", "Sixth"),
                listOf("20261007T110000", "THISANDFUTURE", "20261007T120000", "Later"),
            ),
            ruled(excluded(ranging("FREQ=DAILY", sixth), FIFTH, LONDON)),
        )
        assertEquals("the series' last occurrence: none follows", emptyList<List<String?>>(), ruled(excluded(ranging("FREQ=DAILY;COUNT=4"), FIFTH, LONDON)))
        assertEquals(
            "another range takes over from the 6th",
            listOf(listOf("20261006T110000", "THISANDFUTURE", "20261006T120000", "Later")),
            ruled(excluded(ranging("FREQ=DAILY", ruling("20261006")), FIFTH, LONDON)),
        )
    }

    // ---- a floating event, whose times name no zone ----

    private fun floating(rrule: String? = "FREQ=WEEKLY") = EventComponent(
        name = "VEVENT",
        properties = listOfNotNull(
            property("UID", "uid-2@mochi"),
            property("SUMMARY", "Yoga"),
            property("DTSTART", "20260922T100000"),
            property("DTEND", "20260922T110000"),
            rrule?.let { property("RRULE", it) },
        ),
    )

    /** 10:00 on the 22nd, and a week later, in New York. */
    private val YORK = 1_790_085_600L
    private val YORK_NEXT = YORK + 7 * 86_400

    @Test
    fun `a floating event reads at its clock time in the user's zone`() {
        val read = draft(floating(null), NEW_YORK)
        assertEquals(YORK, read.start)
        assertEquals(YORK + 3600, read.finish)
        assertEquals(NEW_YORK, read.floating)
    }

    @Test
    fun `a floating event stays floating through a save that kept its zone`() {
        val read = draft(floating(null), NEW_YORK)
        val tree = components(read.copy(title = "Yoga, upstairs"), listOf(floating(null)), Scope.ALL, NEW_YORK)
        assertEquals(property("DTSTART", "20260922T100000"), tree[0].property("DTSTART"))
        assertEquals(property("DTEND", "20260922T110000"), tree[0].property("DTEND"))
    }

    @Test
    fun `a floating event given a zone is pinned there`() {
        val read = draft(floating(null), NEW_YORK)
        val tree = components(read.copy(zone = Zone(LONDON, LONDON)), listOf(floating(null)), Scope.ALL, NEW_YORK)
        assertEquals(property("DTSTART", "20260922T150000", "TZID", LONDON), tree[0].property("DTSTART"))
    }

    /**
     * Floating is the event's, not an end's: RFC 5545 has `DTEND` float
     * exactly when `DTSTART` does. A floating event whose end alone is given
     * another zone has both ends pinned, the start under the zone it was
     * read in, so its length is the same wherever it is read.
     */
    @Test
    fun `a floating event whose end alone is given a zone is pinned at both ends`() {
        val read = draft(floating(null), NEW_YORK)
        val tree = components(read.copy(zone = Zone(NEW_YORK, LONDON)), listOf(floating(null)), Scope.ALL, NEW_YORK)
        assertEquals(property("DTSTART", "20260922T100000", "TZID", NEW_YORK), tree[0].property("DTSTART"))
        assertEquals(LONDON, tree[0].property("DTEND")?.parameter("TZID"))
        assertEquals(YORK + 3600, finish(tree[0]))
    }

    /**
     * The mirror: both ends pinned through the start, then the end set back
     * to the zone the event was read in. The start is still elsewhere, so
     * the end stays pinned too, rather than floating beside a zoned start.
     */
    @Test
    fun `a pinned floating event whose end is set back to the zone it was read in stays pinned at both ends`() {
        val read = draft(floating(null), NEW_YORK)
        val tree = components(read.copy(zone = Zone(LONDON, NEW_YORK)), listOf(floating(null)), Scope.ALL, NEW_YORK)
        assertEquals(LONDON, tree[0].property("DTSTART")?.parameter("TZID"))
        assertEquals(NEW_YORK, tree[0].property("DTEND")?.parameter("TZID"))
        assertEquals(YORK + 3600, finish(tree[0]))
    }

    @Test
    fun `a floating series names its occurrences floating`() {
        val read = draft(floating(), NEW_YORK, YORK_NEXT)
        val tree = components(read.copy(title = "Just this one", occurrence = YORK_NEXT), listOf(floating()), Scope.ONE, NEW_YORK)
        assertEquals(property("RECURRENCE-ID", "20260929T100000"), tree[1].property("RECURRENCE-ID"))
        assertEquals(property("DTSTART", "20260929T100000"), tree[1].property("DTSTART"))
        val gone = excluded(listOf(floating()), YORK_NEXT, NEW_YORK)
        assertEquals(property("EXDATE", "20260929T100000"), gone[0].property("EXDATE"))
    }

    @Test
    fun `a floating series cut there ends floating, as its start is`() {
        val cut = truncated(listOf(floating()), YORK_NEXT, NEW_YORK)!!.first()
        assertEquals("FREQ=WEEKLY;UNTIL=20260929T095959", cut.value("RRULE"))
    }

    /** A floating daily series at the reading [time] from [day]. */
    private fun loosely(day: String, time: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-5@mochi"),
            property("SUMMARY", "Early"),
            property("DTSTART", "${day}T$time"),
            property("DURATION", "PT30M"),
            property("RRULE", "FREQ=DAILY"),
        ),
    )

    /**
     * The server bounds a floating UNTIL by the readings the rule builds at:
     * cut at New York's 10 March 2024 occurrence, written at 02:30, which the
     * clocks skip and the server places at 03:30, the series ends at 02:29:59,
     * not at 03:29:59, which would let the cut occurrence in, whether or not
     * the listing gives its reading.
     */
    @Test
    fun `a floating series cut at a reading the clocks skip ends the second before that reading`() {
        val series = loosely("20240301", "023000")
        val cut = java.time.LocalDateTime.of(2024, 3, 10, 3, 30).atZone(ZoneId.of(NEW_YORK)).toEpochSecond()
        assertEquals(
            "THE POINT: before 02:30, as given and as found",
            listOf("FREQ=DAILY;UNTIL=20240310T022959", "FREQ=DAILY;UNTIL=20240310T022959"),
            listOf(
                truncated(listOf(series), cut, NEW_YORK, "20240310T023000")!![0].value("RRULE"),
                truncated(listOf(series), cut, NEW_YORK)!![0].value("RRULE"),
            ),
        )
    }

    /**
     * Cut at the second time London's 01:30 comes round on 27 October 2024,
     * which no reading names, a floating series ends at the last reading that
     * names an instant before it, 01:59:59, keeping the first 01:30, which the
     * reading of the second before, 01:29:59, would cut off.
     */
    @Test
    fun `a floating series cut the second time a reading comes round keeps the first`() {
        val series = loosely("20241020", "013000")
        val second = java.time.Instant.parse("2024-10-27T01:30:00Z").epochSecond
        assertEquals("FREQ=DAILY;UNTIL=20241027T015959", truncated(listOf(series), second, LONDON)!![0].value("RRULE"))
    }

    @Test
    fun `a floating series' end on a day is floating`() {
        val until = Recurrence(Frequency.WEEKLY, ending = org.mochios.calendars.ui.editor.Ending.UNTIL, until = java.time.LocalDate.of(2026, 10, 20))
        assertEquals("FREQ=WEEKLY;UNTIL=20261020T235959", until.rule(NEW_YORK, floating = true))
    }

    // ---- a series of listed dates alone ----

    private fun listed() = master(rrule = null).let {
        it.copy(properties = it.properties + property("RDATE", "20260925T100000,20260929T100000,20261006T100000", "TZID", LONDON))
    }

    @Test
    fun `a series of listed dates alone keeps them through a save of all events`() {
        val read = draft(listed(), LONDON)
        val tree = components(read.copy(title = "Renamed"), listOf(listed()), Scope.ALL, LONDON)
        assertEquals("20260925T100000,20260929T100000,20261006T100000", tree[0].value("RDATE"))
        val moved = components(shifted(read, 3600), listOf(listed()), Scope.ALL, LONDON)
        assertEquals("20260925T110000,20260929T110000,20261006T110000", moved[0].value("RDATE"))
    }

    // ---- a series' end moves with it ----

    /** Wednesdays at 09:00 in London from 2 September 2026, cut at the 30th: the 2nd, 9th, 16th and 23rd. */
    private fun cut(rule: String = "FREQ=WEEKLY;BYDAY=WE;UNTIL=20260930T075959Z") = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-3@mochi"),
            property("SUMMARY", "Review"),
            property("DTSTART", "20260902T090000", "TZID", LONDON),
            property("DTEND", "20260902T100000", "TZID", LONDON),
            property("RRULE", rule),
        ),
    )

    /**
     * A series moved whole keeps the occurrences it had, as one ending after
     * a COUNT does: its `UNTIL` moves as far as its start, in the form it
     * had. A cut series moved an hour earlier gains no occurrence on the day
     * it was cut at, nor one moved a day earlier the day before it.
     */
    @Test
    fun `a cut series moved whole moves its end with it`() {
        val read = draft(cut(), LONDON)
        assertEquals(
            "THE POINT: an hour earlier, ending an hour earlier",
            "FREQ=WEEKLY;BYDAY=WE;UNTIL=20260930T065959Z",
            components(shifted(read, -3_600), listOf(cut()), Scope.ALL, LONDON)[0].value("RRULE"),
        )
        assertEquals(
            "a day earlier, on Tuesdays, ending a day earlier",
            "FREQ=WEEKLY;BYDAY=TU;UNTIL=20260929T075959Z",
            components(advanced(read, -1), listOf(cut()), Scope.ALL, LONDON)[0].value("RRULE"),
        )
    }

    @Test
    fun `a series ending on a day moved a day later ends a day later, as a date, a floating time and in UTC`() {
        val whole = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-4@mochi"),
                property("SUMMARY", "Away"),
                property("DTSTART", "20260901", "VALUE", "DATE"),
                property("DTEND", "20260902", "VALUE", "DATE"),
                property("RRULE", "FREQ=DAILY;UNTIL=20260910"),
            ),
        )
        val loose = floating("FREQ=WEEKLY;UNTIL=20261020T235959")
        assertEquals(
            "THE POINT: each a day on, in its own form",
            listOf("FREQ=DAILY;UNTIL=20260911", "FREQ=WEEKLY;UNTIL=20261021T235959", "FREQ=WEEKLY;BYDAY=TH;UNTIL=20261001T225959Z"),
            listOf(
                components(advanced(draft(whole, LONDON), 1), listOf(whole), Scope.ALL, LONDON)[0].value("RRULE"),
                components(advanced(draft(loose, NEW_YORK), 1), listOf(loose), Scope.ALL, NEW_YORK)[0].value("RRULE"),
                cut("FREQ=WEEKLY;BYDAY=WE;UNTIL=20260930T225959Z").let { timed -> components(advanced(draft(timed, LONDON), 1), listOf(timed), Scope.ALL, LONDON)[0].value("RRULE") },
            ),
        )
    }

    /**
     * Made all day, the cut series' end is the last day it let in, the 29th
     * (the 30th's 09:00 was cut); moved a day earlier with it, onto
     * Tuesdays, it ends on the 28th, so the 29th, the cut's own week, gains
     * no occurrence.
     */
    @Test
    fun `a series made all day and moved a day earlier keeps its last day a day earlier`() {
        val read = draft(cut(), LONDON)
        val day = java.time.LocalDate.of(2026, 9, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val whole = read.copy(allday = true, start = day, finish = day + 86_400, reading = Reading())
        assertEquals(
            "THE POINT: Tuesdays to the 28th",
            "FREQ=WEEKLY;BYDAY=TU;UNTIL=20260928",
            components(whole, listOf(cut()), Scope.ALL, LONDON)[0].value("RRULE"),
        )
    }

    @Test
    fun `a copy of a cut series moved an hour earlier ends an hour earlier, as the save would`() {
        val read = draft(cut(), LONDON)
        val copy = duplicate(shifted(read, -3_600), Scope.ALL, listOf(cut()), LONDON)
        assertEquals("FREQ=WEEKLY;BYDAY=WE;UNTIL=20260930T065959Z", copy.recurrence.rule(LONDON))
    }

    @Test
    fun `a series whose end the settings wrote in the save ends where the form shows`() {
        val read = draft(cut(), LONDON)
        val set = read.recurrence.copy(rule = null, frequency = Frequency.WEEKLY, days = setOf(3), ending = org.mochios.calendars.ui.editor.Ending.UNTIL, until = java.time.LocalDate.of(2026, 10, 14))
        val tree = components(shifted(read, -3_600).copy(recurrence = set), listOf(cut()), Scope.ALL, LONDON)
        assertTrue(tree[0].value("RRULE"), tree[0].value("RRULE").endsWith("UNTIL=20261014T225959Z"))
    }

    @Test
    fun `a series of listed dates alone is cut at the occurrence`() {
        val cut = truncated(listOf(listed()), NEXT, LONDON)
        assertNotNull(cut)
        assertEquals("20260925T100000", cut!!.single().value("RDATE"))
        assertNull(cut.single().property("RRULE"))
    }

    // ---- alarms the editor keeps ----

    private fun alarm(minutes: Int, action: String, description: String) = EventComponent(
        "VALARM",
        listOf(
            property("ACTION", action),
            property("DESCRIPTION", description),
            property("TRIGGER", CalendarsMapping.trigger(minutes)),
            property("X-WR-ALARMUID", "alarm-$minutes-$action"),
        ),
    )

    @Test
    fun `an alarm whose reminder the form still has is kept as the event holds it`() {
        val carried = master().copy(
            components = listOf(alarm(15, "EMAIL", "Leave now"), alarm(15, "DISPLAY", "Leave now"), alarm(30, "AUDIO", "Soon")),
        )
        val read = draft(carried, LONDON)
        assertEquals(listOf(15, 30), read.reminders)
        val tree = components(read.copy(title = "Renamed", reminders = listOf(15, 60)), listOf(carried), Scope.ALL, LONDON)
        val alarms = tree[0].components.filter { it.name == "VALARM" }
        assertEquals(alarm(15, "EMAIL", "Leave now"), alarms[0])
        assertEquals(alarm(15, "DISPLAY", "Leave now"), alarms[1])
        assertEquals(listOf("-PT60M"), alarms.drop(2).map { it.value("TRIGGER") })
        assertEquals(3, alarms.size)
    }

    @Test
    fun `a new override keeps the series' alarms the form showed`() {
        val carried = master().copy(components = listOf(alarm(15, "EMAIL", "Leave now")))
        val read = draft(carried, LONDON, NEXT)
        val tree = components(read.copy(title = "Just this one", occurrence = NEXT), listOf(carried), Scope.ONE, LONDON)
        assertEquals(listOf(alarm(15, "EMAIL", "Leave now")), tree[1].components.filter { it.name == "VALARM" })
    }

    // ---- a series moved across a clock change ----

    /** The instant [time], as `yyyyMMdd'T'HHmmss`, reads on London's clock. */
    private fun london(time: String) =
        java.time.LocalDateTime.parse(time, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
            .atZone(java.time.ZoneId.of(LONDON)).toEpochSecond()

    /**
     * A weekly London series at 10:00 from Friday [from], with the 10 April
     * occurrence moved to 14:00, the 17th's excluded and Wednesday the 22nd
     * added: every one of them in summer time, which London's clocks go on
     * to on Sunday 29 March.
     */
    private fun spring(from: String): List<EventComponent> = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "${from}T100000", "TZID", LONDON),
                property("DTEND", "${from}T110000", "TZID", LONDON),
                property("RRULE", "FREQ=WEEKLY"),
                property("EXDATE", "20260417T100000", "TZID", LONDON),
                property("RDATE", "20260422T100000", "TZID", LONDON),
            ),
        ),
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up, late"),
                property("RECURRENCE-ID", "20260410T100000", "TZID", LONDON),
                property("DTSTART", "20260410T140000", "TZID", LONDON),
                property("DTEND", "20260410T150000", "TZID", LONDON),
            ),
        ),
    )

    /** What [tree]'s series and its 10 April override, moved on three days by the clock, are written as. */
    private fun movedOnThreeDays(tree: List<EventComponent>) {
        val head = tree.first { it.property("RECURRENCE-ID") == null }
        val late = tree.single { it.property("RECURRENCE-ID") != null }
        assertEquals("THE POINT: the override still names the 13 April 10:00 the series now holds", "20260413T100000", late.value("RECURRENCE-ID"))
        assertEquals("and starts at 14:00 that day still", "20260413T140000", late.value("DTSTART"))
        assertEquals("20260413T150000", late.value("DTEND"))
        assertEquals("THE POINT: the exclusion moves to 10:00 on the 20th, not 09:00", "20260420T100000", head.value("EXDATE"))
        assertEquals("and the added date to 10:00 on the 25th", "20260425T100000", head.value("RDATE"))
    }

    @Test
    fun `a series moved whole across a clock change takes its overrides and dates along by the clock`() {
        // From Friday 27 March, in winter time, to Monday the 30th, in summer:
        // three days on the clock, an hour short of that by the watch.
        val form = form(start = london("20260330T100000"), finish = london("20260330T110000"), occurrence = 0, series = 0)
        val tree = components(form, spring("20260327"), Scope.ALL, LONDON)
        assertEquals("20260330T100000", tree[0].value("DTSTART"))
        movedOnThreeDays(tree)
    }

    @Test
    fun `a series moved from one occurrence across a clock change takes its overrides and dates along by the clock`() {
        // From the 27 March occurrence on, moved to Monday the 30th.
        val carried = spring("20260320")
        val form = draft(carried[0], LONDON, london("20260327T100000"))
            .copy(start = london("20260330T100000"), finish = london("20260330T110000"))
        val (_, after) = org.mochios.calendars.ui.editor.split(carried, form, london("20260327T100000"), LONDON)!!
        assertEquals("20260330T100000", after[0].value("DTSTART"))
        movedOnThreeDays(after)
    }

    @Test
    fun `a series moved from an occurrence opened across a clock change moves its start by the clock`() {
        // The 27 March occurrence opened in winter time and moved to Monday
        // the 30th, in summer time, then saved to the whole series from the 20th.
        val form = form(
            start = london("20260330T100000"),
            finish = london("20260330T110000"),
            occurrence = london("20260327T100000"),
            series = london("20260320T100000"),
        )
        val tree = components(form, spring("20260320"), Scope.ALL, LONDON)
        assertEquals("THE POINT: three days on at 10:00, not at 09:00", "20260323T100000", tree[0].value("DTSTART"))
        movedOnThreeDays(tree)
    }

    // ---- an hour the clocks read twice or skip ----

    /** The instant [time], as `yyyyMMdd'T'HHmmss`, reads on the clock in [zone]. */
    private fun at(time: String, zone: String) =
        java.time.LocalDateTime.parse(time, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
            .atZone(java.time.ZoneId.of(zone)).toEpochSecond()

    @Test
    fun `a date moved into the hour the clocks read twice falls where the server places the series' own occurrence`() {
        // A daily London series at 01:30 from Friday 25 October 2024, whose
        // exclusion of Saturday's, written in UTC, and a date added at the
        // same instant, written in New York, move with it a day on to Sunday
        // the 27th, when 01:30 comes round twice: the server places that
        // occurrence at the first, in summer time, 00:30 UTC.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Night shift"),
                    property("DTSTART", "20241025T013000", "TZID", LONDON),
                    property("DTEND", "20241025T023000", "TZID", LONDON),
                    property("RRULE", "FREQ=DAILY"),
                    property("EXDATE", "20241026T003000Z"),
                    property("RDATE", "20241025T203000", "TZID", NEW_YORK),
                ),
            ),
        )
        val form = form(start = london("20241026T013000"), finish = london("20241026T023000"), occurrence = 0, series = 0)
        val head = components(form, tree, Scope.ALL, LONDON)[0]
        assertEquals(
            "THE POINT: both at 01:30 in summer time, 20:30 in New York, not in winter time",
            listOf("20241027T003000Z", "20241026T203000"),
            listOf(head.value("EXDATE"), head.value("RDATE")),
        )
    }

    @Test
    fun `a date moved into the hour the clocks skip falls where the server places the series' own occurrence`() {
        // A daily New York series at 02:30 from Friday 8 March 2024, whose
        // exclusion of Saturday's, written in UTC, moves with it a day on to
        // Sunday the 10th, whose 02:30 the clocks skip: the server places that
        // occurrence after the gap, at 03:30 in summer time, 07:30 UTC.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Night shift"),
                    property("DTSTART", "20240308T023000", "TZID", NEW_YORK),
                    property("DTEND", "20240308T033000", "TZID", NEW_YORK),
                    property("RRULE", "FREQ=DAILY"),
                    property("EXDATE", "20240309T073000Z"),
                ),
            ),
        )
        val form = form(
            start = at("20240309T023000", NEW_YORK),
            finish = at("20240309T033000", NEW_YORK),
            occurrence = 0,
            series = 0,
            recurrence = Recurrence(Frequency.DAILY),
        ).copy(zone = Zone(NEW_YORK, NEW_YORK))
        val head = components(form, tree, Scope.ALL, NEW_YORK)[0]
        assertEquals("THE POINT: 07:30 UTC, not 06:30", "20240310T073000Z", head.value("EXDATE"))
    }

    // ---- a series moved into another zone ----

    /**
     * A daily London series at 09:00 from [from], with Tuesday 29 October
     * 2024's occurrence moved to 14:00, Wednesday the 30th's excluded and
     * 18:00 on Thursday the 31st added. London's clocks go back on Sunday the
     * 27th and New York's on Sunday 3 November, so in the week between, where
     * each of those falls, the two cities are four hours apart, not five.
     */
    private fun window(from: String = "20241023"): List<EventComponent> = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "${from}T090000", "TZID", LONDON),
                property("DTEND", "${from}T100000", "TZID", LONDON),
                property("RRULE", "FREQ=DAILY"),
                property("EXDATE", "20241030T090000", "TZID", LONDON),
                property("RDATE", "20241031T180000", "TZID", LONDON),
            ),
        ),
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up, late"),
                property("RECURRENCE-ID", "20241029T090000", "TZID", LONDON),
                property("DTSTART", "20241029T140000", "TZID", LONDON),
                property("DTEND", "20241029T150000", "TZID", LONDON),
            ),
        ),
    )

    /**
     * What [tree] writes for its series and its one override: the series'
     * start and the zone it is in, the override's occurrence, start and end,
     * and the series' excluded and added dates.
     */
    private fun carries(tree: List<EventComponent>): List<String?> {
        val head = tree.first { it.property("RECURRENCE-ID") == null }
        val late = tree.single { it.property("RECURRENCE-ID") != null }
        return listOf(
            head.value("DTSTART"),
            head.property("DTSTART")?.parameter("TZID"),
            late.value("RECURRENCE-ID"),
            late.value("DTSTART"),
            late.value("DTEND"),
            head.value("EXDATE"),
            head.value("RDATE"),
        )
    }

    /**
     * What [carries] reads once [window]'s series is at 09:00 in New York
     * from the 23rd: the override still names its occurrence's 09:00 there
     * and starts five hours on from it, at 14:00 New York time, and the listed
     * dates keep their New York times, each as London's clock then reads it.
     * By London's clock all four land an hour later.
     */
    private val CARRIED = listOf(
        "20241023T090000",
        NEW_YORK,
        "20241029T090000",
        "20241029T180000",
        "20241029T190000",
        "20241030T130000",
        "20241031T220000",
    )

    /** The form at [start] to an hour on, as `yyyyMMdd'T'HHmmss` in New York, in that zone. */
    private fun york(start: String, occurrence: Long = 0, series: Long = 0): EventForm {
        val begins = at(start, NEW_YORK)
        return form(start = begins, finish = begins + 3_600, occurrence = occurrence, series = series, recurrence = Recurrence(Frequency.DAILY))
            .copy(zone = Zone(NEW_YORK, NEW_YORK))
    }

    @Test
    fun `a series moved into another zone takes its overrides and dates onto that zone's clock`() {
        val tree = components(york("20241023T090000"), window(), Scope.ALL, LONDON)
        assertEquals("THE POINT: each an hour before where London's clock puts it", CARRIED, carries(tree))
    }

    @Test
    fun `a series moved into another zone from an occurrence between the clock changes lands on that zone's clock`() {
        // Monday the 28th's occurrence, 09:00 in London, set to 09:00 in New
        // York and saved to the whole series: the series goes to 09:00 in New
        // York from the 23rd, not 08:00.
        val form = york("20241028T090000", occurrence = london("20241028T090000"), series = london("20241023T090000"))
        val tree = components(form, window(), Scope.ALL, LONDON)
        assertEquals("THE POINT: the series at 09:00 New York time, not 08:00", CARRIED, carries(tree))
    }

    @Test
    fun `a series moved into another zone from one occurrence on takes its overrides and dates onto that zone's clock`() {
        val carried = window("20241020")
        val cut = london("20241023T090000")
        val (_, after) = org.mochios.calendars.ui.editor.split(carried, york("20241023T090000"), cut, LONDON)!!
        assertEquals("THE POINT: each an hour before where London's clock puts it", CARRIED, carries(after))
    }

    @Test
    fun `a copy of all events from an occurrence set to another zone lands on the series' start by that zone's clock`() {
        val form = york("20241028T090000", occurrence = london("20241028T090000"), series = london("20241023T090000"))
        val copy = duplicate(form, Scope.ALL, window(), LONDON)
        assertEquals(
            "THE POINT: 09:00 to 10:00 New York time on the 23rd, not 08:00 to 09:00",
            listOf(at("20241023T090000", NEW_YORK), at("20241023T100000", NEW_YORK)),
            listOf(copy.start, copy.finish),
        )
    }

    @Test
    fun `a series set to another zone at the same instant takes its overrides and dates onto that zone's clock`() {
        // 09:00 in London on the 23rd is 04:00 in New York: the series starts
        // where it did, but in the week between the clock changes its
        // occurrences fall an hour before London's 09:00, and what it carries
        // goes with them: the override still five hours on from its own.
        val form = york("20241023T040000")
        assertEquals(london("20241023T090000"), form.start)
        assertEquals(
            "THE POINT: each an hour before where it was",
            listOf(
                "20241023T040000",
                NEW_YORK,
                "20241029T040000",
                "20241029T130000",
                "20241029T140000",
                "20241030T080000",
                "20241031T170000",
            ),
            carries(components(form, window(), Scope.ALL, LONDON)),
        )
    }

    // ---- a stored time in an hour the clocks read twice or skip ----

    /**
     * A daily series in [zone] from [from] to [until], `yyyyMMdd'T'HHmmss`,
     * with [added] added and moved two hours on by an override of its own.
     */
    private fun added(zone: String, from: String, until: String, added: String, moved: String): List<EventComponent> = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", from, "TZID", zone),
                property("DTEND", until, "TZID", zone),
                property("RRULE", "FREQ=DAILY"),
                property("RDATE", added, "TZID", zone),
            ),
        ),
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift, late"),
                property("RECURRENCE-ID", added, "TZID", zone),
                property("DTSTART", moved, "TZID", zone),
            ),
        ),
    )

    /**
     * Where [carried] cut at [cut] by [split] puts the added date and its
     * override: the old series' added dates and overrides, then the new
     * one's, and whether the override names the added occurrence at
     * [occurrence], where the server lists it.
     */
    private fun halves(carried: List<EventComponent>, cut: Long, occurrence: Long, user: String): List<Any> {
        val form = draft(carried[0], user, cut)
        val (before, after) = org.mochios.calendars.ui.editor.split(carried, form, cut, user)!!
        fun dates(tree: List<EventComponent>) = tree[0].all("RDATE").map { it.value }
        fun overrides(tree: List<EventComponent>) = tree.drop(1).map { it.value("RECURRENCE-ID") }
        return listOf(dates(before), overrides(before), dates(after), overrides(after), matches(carried[1], occurrence, user))
    }

    @Test
    fun `a stored time London's clocks read twice is read where the server places it`() {
        // A daily series at 01:00 from Friday 25 October 2024, with 01:30 on
        // Sunday the 27th added, when London's 01:00 to 02:00 comes round
        // twice, and cut at that Sunday's 01:00: the server places both in
        // summer time, the first time round, 00:00 and 00:30 UTC, so the
        // added date falls after the cut and goes with the new series.
        val carried = added(LONDON, "20241025T010000", "20241025T020000", "20241027T013000", "20241027T033000")
        assertEquals(
            "THE POINT: 01:30 in summer time, after the cut",
            listOf(emptyList<String>(), emptyList<String>(), listOf("20241027T013000"), listOf("20241027T013000"), true),
            halves(carried, 1_729_987_200L, 1_729_989_000L, LONDON),
        )
    }

    @Test
    fun `a stored time New York's clocks skip is read where the server places it`() {
        // A daily series at 03:00 from Friday 8 March 2024, with 02:30 on
        // Sunday the 10th added, which New York's clocks skip, and cut at
        // that Sunday's 03:00: the server places 02:30 after the gap, at
        // 03:30 in summer time, 07:30 UTC, so the added date falls after the
        // cut at 07:00 UTC and goes with the new series.
        val carried = added(NEW_YORK, "20240308T030000", "20240308T040000", "20240310T023000", "20240310T043000")
        assertEquals(
            "THE POINT: an hour on, after the cut, not an hour back before it",
            listOf(emptyList<String>(), emptyList<String>(), listOf("20240310T023000"), listOf("20240310T023000"), true),
            halves(carried, 1_710_054_000L, 1_710_055_800L, NEW_YORK),
        )
    }

    // ---- a series stored in UTC ----

    /**
     * A weekly series stored in UTC, at 09:00 UTC from Tuesday 22 September
     * 2026, 10:00 in London's summer time, with 3 November, in its winter
     * time, excluded and 10 November moved to 14:00.
     */
    private fun universal(): List<EventComponent> = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20260922T090000Z"),
                property("DTEND", "20260922T100000Z"),
                property("RRULE", "FREQ=WEEKLY"),
                property("EXDATE", "20261103T090000Z"),
            ),
        ),
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up, late"),
                property("RECURRENCE-ID", "20261110T090000Z"),
                property("DTSTART", "20261110T140000Z"),
                property("DTEND", "20261110T150000Z"),
            ),
        ),
    )

    /**
     * What [tree]'s series says of when it happens: its start as written,
     * the instants of its first eight weeks less those it excludes, each a
     * week on by the clock of the zone its start is in, and its override's
     * occurrence and start.
     */
    private fun schedule(tree: List<EventComponent>): List<Any?> {
        val master = tree.first { it.property("RECURRENCE-ID") == null }
        val late = tree.single { it.property("RECURRENCE-ID") != null }
        val starts = master.property("DTSTART")!!
        val first = java.time.Instant.ofEpochMilli(CalendarsMapping.moment(starts, LONDON))
            .atZone(java.time.ZoneId.of(CalendarsMapping.zone(starts, LONDON)))
        val excluded = master.all("EXDATE").map { CalendarsMapping.moment(it, LONDON) / 1000 }.toSet()
        val weeks = (0L until 8L).map { first.plusWeeks(it).toEpochSecond() }.filterNot { it in excluded }
        return listOf(
            starts,
            weeks,
            CalendarsMapping.moment(late.property("RECURRENCE-ID")!!, LONDON) / 1000,
            CalendarsMapping.moment(late.property("DTSTART")!!, LONDON) / 1000,
        )
    }

    @Test
    fun `a series stored in UTC renamed with all events stays in UTC and keeps every occurrence`() {
        // The editor opened on 29 September and only the title changed.
        val carried = universal()
        val form = draft(carried[0], LONDON, NEXT).copy(title = "Stand-up, renamed", occurrence = NEXT, series = TEN)
        val tree = components(form, carried, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: renamed, still 09:00 UTC, so its winter weeks stay at 09:00 UTC, not 10:00",
            listOf<Any?>("Stand-up, renamed") + schedule(carried),
            listOf<Any?>(tree[0].value("SUMMARY")) + schedule(tree),
        )
    }

    // ---- a time typed or moved into an hour the clocks skip or read twice ----
    //
    // Each is placed where the server places it, as RFC 5545 says: New
    // York's skipped 02:30 on 10 March 2024 after the gap, at 03:30 in
    // summer time, and London's 01:30 on 27 October 2024, which comes round
    // twice, the first time, in summer time.

    private val HAVANA = "America/Havana"
    private val AMMAN = "Asia/Amman"

    /** An instant, written in UTC. */
    private fun utc(text: String) = java.time.Instant.parse(text).epochSecond

    @Test
    fun `a time moved to a zone whose clocks skip or read it twice lands where the server places it`() {
        // 02:30 and 01:30 by UTC's clock, moved onto New York's and London's.
        assertEquals(
            "THE POINT: 03:30 in New York's summer time, and London's 01:30 in summer time",
            listOf(utc("2024-03-10T07:30:00Z"), utc("2024-10-27T00:30:00Z")),
            listOf(
                moved(utc("2024-03-10T02:30:00Z"), CalendarsMapping.UTC, NEW_YORK),
                moved(utc("2024-10-27T01:30:00Z"), CalendarsMapping.UTC, LONDON),
            ),
        )
    }

    @Test
    fun `a form moved a day onto a time the clocks skip or read twice lands where the server places it`() {
        // An hour long, from 02:30 on 9 March in New York and from 01:30 on
        // 26 October in London, each a day on.
        val york = form(start = at("20240309T023000", NEW_YORK), finish = at("20240309T033000", NEW_YORK))
            .copy(zone = Zone(NEW_YORK, NEW_YORK))
        val london = form(start = at("20241026T013000", LONDON), finish = at("20241026T023000", LONDON))
        // Each end an hour after its start: 04:30 in New York's summer time,
        // and in London the second 01:30, 01:30 UTC.
        assertEquals(
            "THE POINT: each start where the server places it, each still an hour long",
            listOf(utc("2024-03-10T07:30:00Z"), utc("2024-03-10T08:30:00Z"), utc("2024-10-27T00:30:00Z"), utc("2024-10-27T01:30:00Z")),
            listOf(advanced(york, 1), advanced(london, 1)).flatMap { listOf(it.start, it.finish) },
        )
    }

    @Test
    fun `one occurrence that ends the second time its reading comes round moved a day keeps its length`() {
        // London's first 01:30 on 27 October 2024 to its second, an hour,
        // moved to the 28th, saved for this event alone: 01:30 to 02:30.
        val first = utc("2024-10-27T00:30:00Z")
        val carried = twice("20241020")
        val form = advanced(draft(carried[0], LONDON, first).copy(occurrence = first), 1, LONDON)
        assertEquals(
            "THE POINT: until 02:30, an hour, not until 01:30 again",
            listOf(listOf("20241028T013000", LONDON), listOf("20241028T023000", LONDON)),
            times(components(form, carried, Scope.ONE, LONDON).single { it.exception() }),
        )
    }

    @Test
    fun `a floating event that ends the second time its reading comes round where it is read is written by its length`() {
        // Floating, read in London, from its first 01:30 on 27 October 2024
        // to its second: no floating reading names that end, so it goes as
        // an hour, which reads back an hour on.
        val carried = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Night shift"),
                    property("DTSTART", "20241027T013000"),
                    property("DTEND", "20241027T023000"),
                ),
            ),
        )
        val form = draft(carried[0], LONDON).let { it.copy(finish = it.start + 3_600, reading = it.reading.copy(finish = null)) }
        val written = components(form, carried, Scope.ALL, LONDON).single()
        assertEquals(
            "THE POINT: an hour by its length, not until 01:30, which reads as the first",
            listOf<Any?>("20241027T013000", "PT3600S", null, utc("2024-10-27T01:30:00Z")),
            listOf(written.value("DTSTART"), written.value("DURATION"), written.property("DTEND"), draft(written, LONDON).finish),
        )
    }

    @Test
    fun `a floating event that ends at a reading that names it goes on ending there`() {
        val carried = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Night shift"),
                    property("DTSTART", "20241027T003000"),
                    property("DTEND", "20241027T023000"),
                ),
            ),
        )
        val written = components(draft(carried[0], LONDON).copy(title = "Night shift, renamed"), carried, Scope.ALL, LONDON).single()
        assertEquals(listOf<Any?>("20241027T023000", null), listOf(written.value("DTEND"), written.property("DURATION")))
    }

    @Test
    fun `an all-day form begins at a midnight the clocks skip or read twice where the server places it`() {
        // Havana's clocks go from midnight to 01:00 on 10 March 2024, and
        // Amman's back from 01:00 to midnight on 30 October 2020: the server
        // places Havana's midnight after the gap, at 01:00 that day, and
        // Amman's the first time round.
        val day = { date: LocalDate -> EventForm(allday = true, start = date.atStartOfDay(ZoneOffset.UTC).toEpochSecond()) }
        assertEquals(
            "THE POINT: an hour on in Havana, the first midnight in Amman",
            listOf(utc("2024-03-10T05:00:00Z"), utc("2020-10-29T21:00:00Z")),
            listOf(instant(day(LocalDate.of(2024, 3, 10)), HAVANA), instant(day(LocalDate.of(2020, 10, 30)), AMMAN)),
        )
    }

    @Test
    fun `days picked whose working hours the clocks skip or read twice begin where the server places them`() {
        // Working hours from 02:00 on New York's 10 March and from 01:00 on
        // London's 27 October.
        val now = java.time.LocalDateTime.of(2026, 1, 1, 12, 0)
        val york = picked(LocalDate.of(2024, 3, 10), LocalDate.of(2024, 3, 10), Hours(start = 2), 60, ZoneId.of(NEW_YORK), now)
        val london = picked(LocalDate.of(2024, 10, 27), LocalDate.of(2024, 10, 27), Hours(start = 1), 60, ZoneId.of(LONDON), now)
        // New York's 02:00 and 03:00 that day are one instant, 03:00 in
        // summer time.
        assertEquals(
            "THE POINT: 03:00 in New York's summer time, and London's 01:00 in summer time",
            listOf(utc("2024-03-10T07:00:00Z"), utc("2024-03-10T07:00:00Z"), utc("2024-10-27T00:00:00Z"), utc("2024-10-27T02:00:00Z")),
            listOf(york.first, york.second, london.first, london.second),
        )
    }

    // ---- an all-day occurrence on a midnight the clocks skip ----

    /** An all-day daily series from 1 March 2025. */
    private val days = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("DTSTART", "20250301", "VALUE", "DATE"),
                property("RRULE", "FREQ=DAILY"),
            ),
        ),
    )

    /** The UTC midnight of [date], which the tree names a whole day by. */
    private fun midnight(date: LocalDate) = date.atStartOfDay(ZoneOffset.UTC).toEpochSecond()

    @Test
    fun `two all-day occurrences that start at one instant are each named by the date the listing gives it`() {
        // Kiritimati's clocks went from 23:59 on 30 December 1994 to midnight
        // on 1 January 1995, so the 31st's midnight and the 1st's are one
        // instant, 10:00 UTC on the 31st: only the date tells them apart.
        val kiritimati = "Pacific/Kiritimati"
        val instant = utc("1994-12-31T10:00:00Z")
        assertEquals(
            "THE POINT: the 31st and the 1st, each by its date",
            listOf(midnight(LocalDate.of(1994, 12, 31)), midnight(LocalDate.of(1995, 1, 1))),
            listOf(named(days, instant, kiritimati, "1994-12-31"), named(days, instant, kiritimati, "1995-01-01")),
        )
    }

    @Test
    fun `an all-day occurrence with no date is named by the day its start reads on`() {
        // Havana's on 9 March 2025, when its clocks went from midnight to
        // 01:00, starts at 01:00 that day.
        assertEquals(
            listOf(midnight(LocalDate.of(2025, 3, 9)), midnight(LocalDate.of(2025, 3, 12))),
            listOf(named(days, utc("2025-03-09T05:00:00Z"), HAVANA), named(days, utc("2025-03-12T04:00:00Z"), HAVANA)),
        )
    }

    // ---- a date listed as a period ----

    /** A weekly series at 09:00 UTC from 3 December 2024, which lists 25 December from 09:00 as [period]. */
    private fun periodic(period: String) = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241203T090000Z"),
                property("DTEND", "20241203T100000Z"),
                property("RRULE", "FREQ=WEEKLY"),
                property("RDATE", period, "VALUE", "PERIOD"),
            ),
        ),
    )

    /** The series [periodic] lists moved an hour on for all events, as a drag of it from its first occurrence moves it. */
    private fun later(period: String): EventComponent {
        val start = utc("2024-12-03T09:00:00Z")
        val form = draft(periodic(period)[0], LONDON).copy(start = start + 3_600, finish = start + 7_200, reading = Reading())
        return components(form, periodic(period), Scope.ALL, LONDON)[0]
    }

    @Test
    fun `a series moved whole takes a date it lists as a period of a duration along, its duration kept`() {
        assertEquals(
            "THE POINT: an hour on, still two hours long, not dropped",
            listOf(property("RDATE", "20241225T100000Z/PT2H", "VALUE", "PERIOD")),
            later("20241225T090000Z/PT2H").all("RDATE"),
        )
    }

    @Test
    fun `a series moved whole takes a date it lists as a period with an end along, its end as far on`() {
        assertEquals(
            "THE POINT: an hour on at both ends, not dropped",
            listOf(property("RDATE", "20241225T100000Z/20241225T120000Z", "VALUE", "PERIOD")),
            later("20241225T090000Z/20241225T110000Z").all("RDATE"),
        )
    }

    @Test
    fun `a series cut before a date it lists as a period gives the period to the series after the cut`() {
        // Cut at 17 December's occurrence, the title alone changed.
        val carried = periodic("20241225T090000Z/PT2H")
        val cut = utc("2024-12-17T09:00:00Z")
        val (before, after) = org.mochios.calendars.ui.editor.split(carried, draft(carried[0], LONDON, cut), cut, LONDON)!!
        assertEquals(
            "THE POINT: the period goes on after the cut, and the series before it keeps none",
            listOf(emptyList(), listOf(property("RDATE", "20241225T090000Z/PT2H", "VALUE", "PERIOD"))),
            listOf(before[0].all("RDATE"), after[0].all("RDATE")),
        )
    }

    // ---- an end the second time a reading comes round ----
    //
    // London's clocks go back from 02:00 to 01:00 on 27 October 2024, so
    // 01:30 comes round twice: the server reads 01:30 as the first, 00:30
    // UTC, and an hour from it ends at the second, 01:30 UTC, which no
    // reading on London's clock names.

    /** A daily London series from 01:30 to 02:30, from [from]; its end as [ends] where given. */
    private fun twice(from: String, ends: EventProperty? = null) = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "${from}T013000", "TZID", LONDON),
                ends ?: property("DTEND", "${from}T023000", "TZID", LONDON),
                property("RRULE", "FREQ=DAILY"),
            ),
        ),
    )

    /** The `DTSTART` and `DTEND` of [component], or the `DURATION` in its place, each as its value and `TZID`. */
    private fun times(component: EventComponent): List<List<String?>> =
        listOf(component.property("DTSTART"), component.property("DTEND") ?: component.property("DURATION"))
            .map { listOf(it!!.value, it.parameter("TZID")) }

    @Test
    fun `this event saved on an hour that ends the second time its reading comes round keeps that end`() {
        val first = utc("2024-10-27T00:30:00Z")
        val carried = twice("20241020")
        val form = draft(carried[0], LONDON, first).copy(title = "Night shift, late", occurrence = first)
        val late = components(form, carried, Scope.ONE, LONDON).single { it.exception() }
        assertEquals(
            "THE POINT: for an hour, not until 01:30 on London's clock, which is the first",
            listOf(listOf("20241027T013000", LONDON), listOf("PT3600S", null)),
            times(late),
        )
    }

    @Test
    fun `all events saved on a series that ends the second time its reading comes round keeps that end`() {
        // From 01:30 on the 27th, written ending at 01:30 UTC, or lasting an
        // hour.
        for (ends in listOf(property("DTEND", "20241027T013000Z"), property("DURATION", "PT1H"))) {
            val carried = twice("20241027", ends)
            val form = draft(carried[0], LONDON).copy(title = "Night shift, renamed")
            assertEquals(
                "THE POINT: for an hour still, not until 01:30 on London's clock",
                listOf(listOf("20241027T013000", LONDON), listOf("PT3600S", null)),
                times(components(form, carried, Scope.ALL, LONDON).single()),
            )
        }
    }

    /**
     * What moving a daily London series at 09:00 from 20 October 2024, whose
     * 26th moved to the first 01:30 on the 27th until the second, 01:30 UTC,
     * [days] whole days for all events writes as that override's ends.
     */
    private fun carrying(days: Long): List<List<String?>> {
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Stand-up"),
                    property("DTSTART", "20241020T090000", "TZID", LONDON),
                    property("DTEND", "20241020T100000", "TZID", LONDON),
                    property("RRULE", "FREQ=DAILY"),
                ),
            ),
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Stand-up, at night"),
                    property("RECURRENCE-ID", "20241026T090000", "TZID", LONDON),
                    property("DTSTART", "20241027T013000", "TZID", LONDON),
                    property("DTEND", "20241027T013000Z"),
                ),
            ),
        )
        val form = advanced(draft(tree[0], LONDON), days)
        return times(components(form, tree, Scope.ALL, LONDON).single { it.exception() })
    }

    @Test
    fun `a series moved whole moves an override's end held the second time its reading comes round by the override's length`() {
        // A day on, from 01:30 on the 28th, which reads once, until 02:30 an
        // hour later.
        assertEquals(
            "THE POINT: an hour, until 02:30, not until 01:30 again",
            listOf(listOf("20241028T013000", LONDON), listOf("20241028T023000", LONDON)),
            carrying(1),
        )
    }

    @Test
    fun `a series moved whole onto another day the clocks go back keeps an override's held end there`() {
        // 52 weeks back, from the first 01:30 on 29 October 2023, when
        // London's clocks went back too, until its second, 01:30 UTC.
        assertEquals(
            "THE POINT: for an hour, not until the first 01:30",
            listOf(listOf("20231029T013000", LONDON), listOf("PT3600S", null)),
            carrying(-364),
        )
    }

    /**
     * A daily New York series at 02:30 from 1 March 2024 whose 10th, which
     * the clocks skip from 02:00 to 03:00, is moved to 02:50 until 03:50:
     * one instant as the server places it, no length at all.
     */
    private val gap = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "20240301T023000", "TZID", NEW_YORK),
                property("DTEND", "20240301T033000", "TZID", NEW_YORK),
                property("RRULE", "FREQ=DAILY"),
            ),
        ),
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift, late"),
                property("RECURRENCE-ID", "20240310T023000", "TZID", NEW_YORK),
                property("DTSTART", "20240310T025000", "TZID", NEW_YORK),
                property("DTEND", "20240310T035000", "TZID", NEW_YORK),
            ),
        ),
    )

    @Test
    fun `a series moved whole keeps the length an override has as the server places it`() {
        // An hour on: the override from 03:50, still with no length.
        val form = draft(gap[0], NEW_YORK).let { it.copy(start = it.start + 3_600, finish = it.finish + 3_600, reading = Reading()) }
        assertEquals(
            "THE POINT: from 03:50 to 03:50, as long as it was, not to 04:50",
            listOf(listOf("20240310T035000", NEW_YORK), listOf("20240310T035000", NEW_YORK)),
            times(components(form, gap, Scope.ALL, NEW_YORK).single { it.exception() }),
        )
    }

    @Test
    fun `a series cut and moved keeps the length an override after the cut has as the server places it`() {
        // Cut at the 5th's occurrence, moved an hour on from there.
        val cut = java.time.LocalDateTime.of(2024, 3, 5, 2, 30).atZone(ZoneId.of(NEW_YORK)).toEpochSecond()
        val form = draft(gap[0], NEW_YORK, cut).let { it.copy(start = it.start + 3_600, finish = it.finish + 3_600, reading = Reading()) }
        val (_, after) = org.mochios.calendars.ui.editor.split(gap, form, cut, NEW_YORK)!!
        assertEquals(
            "THE POINT: from 03:50 to 03:50, as long as it was, not to 04:50",
            listOf(listOf("20240310T035000", NEW_YORK), listOf("20240310T035000", NEW_YORK)),
            times(after.single { it.exception() }),
        )
    }

    @Test
    fun `a series moved whole keeps a listed period's length, written as its length where its end has no reading`() {
        // Weekly at 09:00 London from 20 October 2024, listing 00:30 to 01:30
        // on the 27th, an hour; moved an hour on, it runs from the first
        // 01:30 to the second, which no reading on London's clock names.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("DTSTART", "20241020T090000", "TZID", LONDON),
                    property("DTEND", "20241020T100000", "TZID", LONDON),
                    property("RRULE", "FREQ=WEEKLY"),
                    EventProperty("RDATE", mapOf("VALUE" to listOf("PERIOD"), "TZID" to listOf(LONDON)), "20241027T003000/20241027T013000"),
                ),
            ),
        )
        val form = draft(tree[0], LONDON).let { it.copy(start = it.start + 3_600, finish = it.finish + 3_600, reading = Reading()) }
        assertEquals(
            "THE POINT: an hour from the first 01:30, not to 02:30",
            listOf("20241027T013000/PT3600S"),
            components(form, tree, Scope.ALL, LONDON).single().all("RDATE").map { it.value },
        )
    }

    @Test
    fun `this and following from an occurrence that ends the second time its reading comes round keeps that end`() {
        val first = utc("2024-10-27T00:30:00Z")
        val carried = twice("20241020")
        val (_, after) = org.mochios.calendars.ui.editor.split(carried, draft(carried[0], LONDON, first), first, LONDON)!!
        assertEquals(
            "THE POINT: the series from the 27th for an hour, not until 01:30 on London's clock",
            listOf(listOf("20241027T013000", LONDON), listOf("PT3600S", null)),
            times(after[0]),
        )
    }

    /** What a new event from [start] to [finish] in [zone] writes as its times, and the form it reopens as. */
    private fun made(start: String, finish: String, zone: Zone): Pair<List<List<String?>>, EventForm> {
        val component = components(
            EventForm(title = "Night shift", start = utc(start), finish = utc(finish), zone = zone),
            emptyList(),
            Scope.ALL,
        ).single()
        return times(component) to draft(component, LONDON)
    }

    @Test
    fun `an event that ends the second time its reading comes round reopens in its zone, ending there`() {
        val (written, reopened) = made("2024-10-27T00:30:00Z", "2024-10-27T01:30:00Z", Zone(LONDON, LONDON))
        assertEquals(
            "THE POINT: by its length, not until 01:30 UTC nor the first 01:30",
            listOf(listOf("20241027T013000", LONDON), listOf("PT3600S", null)),
            written,
        )
        assertEquals(listOf(Zone(LONDON, LONDON), utc("2024-10-27T01:30:00Z")), listOf(reopened.zone, reopened.finish))
    }

    @Test
    fun `an event that ends in another zone the second time its reading comes round there keeps that end`() {
        // From midnight in London on 3 November 2024 to New York's second
        // 01:30, 06:30 UTC.
        val (written, reopened) = made("2024-11-03T00:00:00Z", "2024-11-03T06:30:00Z", Zone(LONDON, NEW_YORK))
        assertEquals(
            "THE POINT: until 06:30 UTC, not New York's first 01:30",
            listOf(listOf("20241103T000000", LONDON), listOf("20241103T063000Z", null)),
            written,
        )
        assertEquals(utc("2024-11-03T06:30:00Z"), reopened.finish)
    }

    @Test
    fun `an event that starts the second time its reading comes round keeps that start`() {
        val (written, reopened) = made("2024-10-27T01:30:00Z", "2024-10-27T02:30:00Z", Zone(LONDON, LONDON))
        assertEquals(
            "THE POINT: from 01:30 UTC, not the first 01:30",
            listOf(listOf("20241027T013000Z", null), listOf("20241027T023000", LONDON)),
            written,
        )
        assertEquals(
            listOf(utc("2024-10-27T01:30:00Z"), utc("2024-10-27T02:30:00Z")),
            listOf(reopened.start, reopened.finish),
        )
    }

    // ---- a start the second time a reading comes round that its event cannot keep ----

    @Test
    fun `a new event from the second time its reading comes round made to repeat keeps its hour`() {
        val form = EventForm(
            title = "Night shift",
            start = utc("2024-10-27T01:30:00Z"),
            finish = utc("2024-10-27T02:30:00Z"),
            zone = Zone(LONDON, LONDON),
            recurrence = Recurrence(Frequency.WEEKLY),
        )
        // The series starts at 01:30 on London's clock, the first, 00:30 UTC.
        assertEquals(
            "THE POINT: an hour from the first 01:30, not two until 02:30",
            listOf(listOf("20241027T013000", LONDON), listOf("PT3600S", null)),
            times(components(form, emptyList(), Scope.ALL).single()),
        )
    }

    @Test
    fun `a floating event moved to the second time its reading comes round keeps its hour`() {
        val carried = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Night shift"),
                    property("DTSTART", "20241027T090000"),
                    property("DTEND", "20241027T100000"),
                ),
            ),
        )
        val form = draft(carried[0], LONDON).copy(start = utc("2024-10-27T01:30:00Z"), finish = utc("2024-10-27T02:30:00Z"), reading = Reading())
        assertEquals(
            "THE POINT: an hour from the first 01:30, the only one a floating time names, not two until 02:30",
            listOf(listOf("20241027T013000", null), listOf("PT3600S", null)),
            times(components(form, carried, Scope.ALL, LONDON).single()),
        )
    }

    /**
     * A London series at 09:00 by [rule] from 20 October 2024, with the second
     * 01:30 on the 27th and [more] listed besides.
     */
    private fun listing(rule: String, vararg more: EventProperty) = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241020T090000", "TZID", LONDON),
                property("DTEND", "20241020T100000", "TZID", LONDON),
                property("RRULE", rule),
                property("RDATE", "20241027T013000Z"),
            ) + more,
        ),
    )

    /** The second 01:30 on London's 27 October 2024. */
    private val second = utc("2024-10-27T01:30:00Z")

    /** [tree]'s form at its occurrence at [second], as the editor opens it. */
    private fun opened(tree: List<EventComponent>) = draft(tree[0], LONDON, second).copy(occurrence = second, series = utc("2024-10-20T08:00:00Z"))

    @Test
    fun `this and following from a date listed the second time a reading comes round starts there, and keeps its hour`() {
        val tree = listing("FREQ=WEEKLY", property("RDATE", "20241102T120000", "TZID", LONDON))
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, opened(tree), second, LONDON)!!
        assertEquals(
            "THE POINT: an hour, not two until 02:30",
            listOf(listOf("20241027T013000", LONDON), listOf("PT3600S", null)),
            times(after.single()),
        )
        assertEquals(
            "THE POINT: the first 01:30 excluded, the second listed, and the 2 November as far on as the series' time of day",
            listOf(
                property("EXDATE", "20241027T013000", "TZID", LONDON),
                property("RDATE", "20241027T013000Z"),
                property("RDATE", "20241102T043000", "TZID", LONDON),
            ),
            after.single().all("EXDATE") + after.single().all("RDATE"),
        )
    }

    /** What [tree] cut at [second] with only its title changed goes on as: the old series' rule and the new one's dates and rule. */
    private fun cut(tree: List<EventComponent>): Pair<String, List<EventProperty>> {
        val (before, after) = org.mochios.calendars.ui.editor.split(tree, opened(tree).copy(title = "Night shift, late"), second, LONDON)!!
        val head = after.single()
        return before.single().value("RRULE") to listOf("DTSTART", "RRULE", "EXDATE", "RDATE").flatMap { head.all(it) }
    }

    @Test
    fun `this and following from the second time a series' own reading comes round leaves the first to the series before`() {
        // Daily at 01:30, with the second 01:30 on the 27th listed besides:
        // the series before keeps the first, the rule's own that day.
        val tree = twice("20241020").map { it.copy(properties = it.properties + property("RDATE", "20241027T013000Z")) }
        assertEquals(
            "THE POINT: before until just before the second, after from it, the first in the one before alone",
            "FREQ=DAILY;UNTIL=20241027T012959Z" to listOf(
                property("DTSTART", "20241027T013000", "TZID", LONDON),
                property("RRULE", "FREQ=DAILY"),
                property("EXDATE", "20241027T013000", "TZID", LONDON),
                property("RDATE", "20241027T013000Z"),
            ),
            cut(tree),
        )
        // Not listed, as when the listing it was opened from is out of date.
        assertEquals(
            "THE POINT: starting at the second still",
            listOf(property("EXDATE", "20241027T013000", "TZID", LONDON), property("RDATE", "20241027T013000Z")),
            cut(twice("20241020")).second.drop(2),
        )
    }

    @Test
    fun `a series that starts the second time its reading comes round moved a day keeps its first occurrence`() {
        val tree = twice("20241027").map {
            it.copy(
                properties = it.properties + property("EXDATE", "20241027T013000", "TZID", LONDON) + property("RDATE", "20241027T013000Z"),
            )
        }
        val moved = components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON).single()
        assertEquals(
            "THE POINT: listed on the 28th, when 01:30 comes round once, and not excluded",
            listOf(property("DTSTART", "20241028T013000", "TZID", LONDON), property("RDATE", "20241028T013000Z")),
            listOf("DTSTART", "EXDATE", "RDATE").flatMap { moved.all(it) },
        )
        // An exclusion of the date listed itself goes on excluding it.
        val taken = tree.map { it.copy(properties = it.properties.filterNot { property -> property.name == "EXDATE" } + property("EXDATE", "20241027T013000Z")) }
        assertEquals(
            listOf(property("EXDATE", "20241028T013000Z"), property("RDATE", "20241028T013000Z")),
            components(advanced(draft(taken[0], LONDON), 1), taken, Scope.ALL, LONDON).single().let { it.all("EXDATE") + it.all("RDATE") },
        )
    }

    // ---- a count carried onto a series cut at a date it lists ----
    //
    // The server takes off a new series' COUNT the occurrences the rule gave
    // before the cut, which a date the series lists is none of: one the new
    // rule gives as well would otherwise cost the series its last.

    /**
     * The rule of the series that goes on from [at], cut there with only its
     * title changed, of one by [rule] from [start] which lists [dates]: each
     * on London's clock, in UTC with a Z, or a day. Null where it has none.
     */
    private fun onward(rule: String, start: String, at: String, vararg dates: String): String? {
        fun written(name: String, value: String) = when {
            value.length == 8 -> property(name, value, "VALUE", "DATE")
            value.endsWith("Z") -> property(name, value)
            else -> property(name, value, "TZID", LONDON)
        }
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Stand-up"),
                    written("DTSTART", start),
                    property("DURATION", if (start.length == 8) "P1D" else "PT1H"),
                    property("RRULE", rule),
                ) + dates.map { written("RDATE", it) },
            ),
        )
        val occurrence = CalendarsMapping.moment(written("DTSTART", at)) / 1000
        val form = draft(tree[0], LONDON, occurrence).copy(title = "Stand-up, late", occurrence = occurrence)
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, form, occurrence, LONDON)!!
        assertEquals("the dates listed go on", dates.size, after.single().all("RDATE").size)
        return after.single().property("RRULE")?.value
    }

    /** [onward] without a COUNT and with one of ten. */
    private fun both(rule: String, start: String, at: String, vararg dates: String): List<String?> =
        listOf(onward(rule, start, at, *dates), onward("$rule;COUNT=10", start, at, *dates))

    @Test
    fun `this and following from the second time a counted series' reading comes round leaves as many occurrences`() {
        // The first, excluded, counts where the rule gives its day, Sunday 27
        // October 2024.
        assertEquals(
            "THE POINT: one more, for the first",
            listOf(
                listOf("FREQ=DAILY", "FREQ=DAILY;COUNT=11"),
                listOf("FREQ=WEEKLY;BYDAY=SU", "FREQ=WEEKLY;BYDAY=SU;COUNT=11"),
            ),
            listOf(
                both("FREQ=DAILY", "20241020T013000", "20241027T013000Z", "20241027T013000Z"),
                both("FREQ=WEEKLY;BYDAY=SU", "20241020T013000", "20241027T013000Z", "20241027T013000Z"),
            ),
        )
        assertEquals(
            "THE POINT: none more where the rule gives Mondays alone",
            listOf("FREQ=WEEKLY;BYDAY=MO", "FREQ=WEEKLY;BYDAY=MO;COUNT=10"),
            both("FREQ=WEEKLY;BYDAY=MO", "20241021T013000", "20241027T013000Z", "20241027T013000Z"),
        )
        // Not listed, as when the listing it was opened from is out of date.
        val tree = twice("20241020").map { master ->
            master.copy(properties = master.properties.filterNot { it.name == "RRULE" } + property("RRULE", "FREQ=DAILY;COUNT=10"))
        }
        assertEquals("THE POINT: one more where it is not listed too", "FREQ=DAILY;COUNT=11", cut(tree).second.single { it.name == "RRULE" }.value)
    }

    @Test
    fun `this and following from a date a counted series lists at another time of day leaves as many occurrences`() {
        assertEquals(
            "THE POINT: one more, for the date the new rule gives as its start, later that day or earlier",
            listOf(
                listOf("FREQ=DAILY", "FREQ=DAILY;COUNT=11"),
                listOf("FREQ=DAILY", "FREQ=DAILY;COUNT=11"),
            ),
            listOf(
                both("FREQ=DAILY", "20241020T090000", "20241024T150000", "20241024T150000"),
                both("FREQ=DAILY", "20241020T090000", "20241024T070000", "20241024T070000"),
            ),
        )
        assertEquals(
            "THE POINT: in UTC and by the day too",
            listOf("FREQ=DAILY;COUNT=11", "FREQ=DAILY;INTERVAL=2;COUNT=6"),
            listOf(
                onward("FREQ=DAILY;COUNT=10", "20241020T090000Z", "20241024T150000Z", "20241024T150000Z"),
                onward("FREQ=DAILY;INTERVAL=2;COUNT=5", "20241020", "20241023", "20241023"),
            ),
        )
    }

    @Test
    fun `this and following from a date a counted series lists on a weekday its rule does not give leaves its count`() {
        assertEquals(
            "THE POINT: ten still, Mondays, the Sunday listed",
            listOf("FREQ=WEEKLY;BYDAY=MO", "FREQ=WEEKLY;BYDAY=MO;COUNT=10"),
            both("FREQ=WEEKLY;BYDAY=MO", "20241021T090000", "20241027T090000", "20241027T090000"),
        )
    }

    @Test
    fun `this and following from an occurrence a counted series' rule gives leaves its count, whatever it lists`() {
        assertEquals(
            "THE POINT: ten still, one listed too standing for one",
            listOf("FREQ=DAILY;COUNT=10", "FREQ=DAILY;COUNT=10", "FREQ=DAILY;COUNT=10"),
            listOf(
                onward("FREQ=DAILY;COUNT=10", "20241020T090000", "20241024T090000", "20241024T090000"),
                onward("FREQ=DAILY;COUNT=10", "20241020T090000", "20241024T090000", "20241029T090000"),
                onward("FREQ=DAILY;COUNT=10", "20241020T090000", "20241024T090000", "20241026T150000"),
            ),
        )
    }

    @Test
    fun `this and following from a date a counted series lists counts each date the new rule gives`() {
        // Five left at 09:00 from the 25th, and 15:00 on the 24th and the
        // 26th: six at 15:00 from the 24th, and the 26th's 15:00, moved as
        // far as the series' time of day, at 21:00.
        assertEquals(
            "THE POINT: one more, for the date at the start",
            "FREQ=DAILY;COUNT=11",
            onward("FREQ=DAILY;COUNT=10", "20241020T090000", "20241024T150000", "20241024T150000", "20241026T150000"),
        )
    }

    @Test
    fun `this and following from a date a counted series lists after its last leaves that date alone`() {
        assertEquals(
            "THE POINT: one by the rule, which gives it, and no rule where it would give another",
            listOf("FREQ=DAILY;COUNT=3", null),
            listOf(
                onward("FREQ=DAILY;COUNT=2", "20241020T090000", "20241024T150000", "20241024T150000"),
                onward("FREQ=WEEKLY;BYDAY=MO;COUNT=1", "20241021T090000", "20241027T090000", "20241027T090000"),
            ),
        )
    }

    @Test
    fun `this and following from a date a counted series lists by a rule whose days are not read lets one more in where it may give it`() {
        assertEquals(
            "THE POINT: none for one that gives 09:00 or first Mondays alone",
            listOf("FREQ=DAILY;BYHOUR=9;COUNT=10", "FREQ=MONTHLY;BYDAY=MO;BYSETPOS=1;COUNT=10"),
            listOf(
                onward("FREQ=DAILY;BYHOUR=9;COUNT=10", "20241020T090000", "20241024T150000", "20241024T150000"),
                onward("FREQ=MONTHLY;BYDAY=MO;BYSETPOS=1;COUNT=10", "20241007T090000", "20241027T090000", "20241027T090000"),
            ),
        )
    }

    @Test
    fun `this and following from a date listed the second time a reading comes round, not to repeat, stays there`() {
        val tree = listing("FREQ=WEEKLY")
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, opened(tree).copy(recurrence = Recurrence()), second, LONDON)!!
        assertEquals(
            "THE POINT: from 01:30 UTC, as it was, not the first 01:30",
            listOf(listOf("20241027T013000Z", null), listOf("20241027T023000", LONDON)),
            times(after.single()),
        )
    }

    // ---- a date listed in another zone than its series' ----

    /**
     * What the list [name] holds, [value] in New York, once a daily London
     * series at 04:30 from 20 October 2024 moves two hours on. New York's
     * clocks go back on 3 November, when its second 01:30 is 06:30 UTC.
     */
    private fun elsewhere(name: String, value: String, vararg params: Pair<String, String>): List<EventProperty> {
        val listed = EventProperty(name, mapOf("TZID" to listOf(NEW_YORK)) + params.associate { (key, text) -> key to listOf(text) }, value)
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("DTSTART", "20241020T043000", "TZID", LONDON),
                    property("DTEND", "20241020T053000", "TZID", LONDON),
                    property("RRULE", "FREQ=DAILY"),
                    listed,
                ),
            ),
        )
        val form = draft(tree[0], LONDON).let { it.copy(start = it.start + 7_200, finish = it.finish + 7_200, reading = Reading()) }
        return components(form, tree, Scope.ALL, LONDON).single().all(name)
    }

    @Test
    fun `a date listed in another zone moved to the second time its reading comes round there is listed by its instant`() {
        // 00:30 in New York on each day, 04:30 in London.
        assertEquals(
            "THE POINT: 06:30 UTC, not New York's first 01:30, the 2nd's in New York still",
            listOf(property("RDATE", "20241102T023000", "TZID", NEW_YORK), property("RDATE", "20241103T063000Z")),
            elsewhere("RDATE", "20241102T003000,20241103T003000"),
        )
    }

    @Test
    fun `a date excluded in another zone moved to the second time its reading comes round there is excluded by its instant`() {
        assertEquals(
            "THE POINT: 06:30 UTC, not New York's first 01:30",
            listOf(property("EXDATE", "20241103T063000Z")),
            elsewhere("EXDATE", "20241103T003000"),
        )
    }

    @Test
    fun `a period listed in another zone moved to the second time its reading comes round there keeps its length`() {
        assertEquals(
            "THE POINT: half an hour from 06:30 UTC",
            listOf(property("RDATE", "20241103T063000Z/PT1800S", "VALUE", "PERIOD")),
            elsewhere("RDATE", "20241103T003000/20241103T010000", "VALUE" to "PERIOD"),
        )
    }

    // ---- a series made not to repeat ----

    /** A weekly London series at 10:00 from 22 September 2026, with a date listed, one excluded and two moved. */
    private val weekly = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20260922T100000", "TZID", LONDON),
                property("DTEND", "20260922T110000", "TZID", LONDON),
                property("RRULE", "FREQ=WEEKLY"),
                property("RDATE", "20261008T100000", "TZID", LONDON),
                property("EXDATE", "20261013T100000", "TZID", LONDON),
            ),
        ),
        belated("20261006T100000"),
        belated("20261020T100000"),
    )

    /** An override of [weekly]'s occurrence at [replaced], an hour later that day. */
    private fun belated(replaced: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Stand-up, late"),
            property("RECURRENCE-ID", replaced, "TZID", LONDON),
            property("DTSTART", replaced.replace("T10", "T11"), "TZID", LONDON),
            property("DTEND", replaced.replace("T10", "T12"), "TZID", LONDON),
        ),
    )

    @Test
    fun `all events made not to repeat keeps no moved occurrence, listed date or exclusion`() {
        val form = draft(weekly[0], LONDON).copy(recurrence = Recurrence())
        for (moved in listOf(form, form.copy(start = form.start + 3_600, finish = form.finish + 3_600, reading = Reading()))) {
            val saved = components(moved, weekly, Scope.ALL, LONDON)
            assertEquals("THE POINT: the event alone", 1, saved.size)
            assertEquals(emptyList<EventProperty>(), listOf("RRULE", "RDATE", "EXDATE").flatMap { saved[0].all(it) })
        }
    }

    @Test
    fun `this and following made not to repeat keeps no moved occurrence, listed date or exclusion`() {
        val form = draft(weekly[0], LONDON, NEXT).copy(recurrence = Recurrence(), occurrence = NEXT, series = TEN)
        for (moved in listOf(form, form.copy(start = form.start + 3_600, finish = form.finish + 3_600, reading = Reading()))) {
            val (before, after) = org.mochios.calendars.ui.editor.split(weekly, moved, NEXT, LONDON)!!
            assertEquals("the series before the 29th", 1, before.size)
            assertEquals("THE POINT: the event alone", 1, after.size)
            assertEquals(
                "THE POINT: no date of the series'",
                emptyList<EventProperty>(),
                listOf("RRULE", "RDATE", "EXDATE").flatMap { after[0].all(it) },
            )
        }
    }

    @Test
    fun `a series of listed dates alone keeps its moved occurrences, as the repeat setting cannot say it`() {
        val tree = listOf(weekly[0].copy(properties = weekly[0].properties.filterNot { it.name == "RRULE" }), belated("20261008T100000"))
        val saved = components(draft(tree[0], LONDON).copy(title = "Stand-up, renamed"), tree, Scope.ALL, LONDON)
        assertEquals(2, saved.size)
        assertEquals(listOf("20261008T100000"), saved[0].all("RDATE").map { it.value })
    }

    // ---- an occurrence named ----

    /** The [name] property of [component], which names an occurrence, as its value and `TZID`. */
    private fun named(component: EventComponent, name: String): List<String?> =
        component.all(name).single().let { listOf(it.value, it.parameter("TZID")) }

    @Test
    fun `a date listed the second time a reading comes round is excluded, and replaced, by its instant`() {
        // Daily at 01:30, so the rule gives the first 01:30 that day.
        val tree = twice("20241020").map { it.copy(properties = it.properties + property("RDATE", "20241027T013000Z")) }
        val form = opened(tree).copy(title = "Handover")
        val late = components(form, tree, Scope.ONE, LONDON).single { it.exception() }
        assertEquals(
            "THE POINT: 01:30 UTC, not the rule's first 01:30",
            listOf(listOf("20241027T013000Z", null), listOf("20241027T013000Z", null)),
            listOf(named(excluded(tree, second, LONDON)[0], "EXDATE"), named(late, "RECURRENCE-ID")),
        )
        // The rule's own that day, as the rule gives it.
        val first = utc("2024-10-27T00:30:00Z")
        assertEquals(listOf("20241027T013000", LONDON), named(excluded(tree, first, LONDON)[0], "EXDATE"))
    }

    @Test
    fun `an occurrence of a floating series listed the second time a reading comes round is excluded by its instant`() {
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("DTSTART", "20241020T013000"),
                    property("DTEND", "20241020T023000"),
                    property("RRULE", "FREQ=DAILY"),
                    property("RDATE", "20241027T013000Z"),
                ),
            ),
        )
        assertEquals("THE POINT: 01:30 UTC, not the floating 01:30", listOf("20241027T013000Z", null), named(excluded(tree, second, LONDON)[0], "EXDATE"))
        assertEquals(listOf("20241027T013000", null), named(excluded(tree, utc("2024-10-27T00:30:00Z"), LONDON)[0], "EXDATE"))
    }

    @Test
    fun `an occurrence the clocks skip is excluded, and replaced, by the reading its series gives it`() {
        val tree = listOf(gap[0])
        val tenth = utc("2024-03-10T07:30:00Z")
        val form = draft(tree[0], NEW_YORK, tenth).copy(title = "Handover", occurrence = tenth, series = utc("2024-03-01T07:30:00Z"))
        val late = components(form, tree, Scope.ONE, NEW_YORK).single { it.exception() }
        assertEquals(
            "THE POINT: 02:30, not the 03:30 its instant reads",
            listOf(listOf("20240310T023000", NEW_YORK), listOf("20240310T023000", NEW_YORK)),
            listOf(named(excluded(tree, tenth, NEW_YORK)[0], "EXDATE"), named(late, "RECURRENCE-ID")),
        )
    }

    @Test
    fun `a date listed at another time the clocks skip is excluded, and replaced, by the reading the listing gives it`() {
        val tree = listOf(
            gap[0].copy(
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("DTSTART", "20240301T090000", "TZID", NEW_YORK),
                    property("DTEND", "20240301T100000", "TZID", NEW_YORK),
                    property("RRULE", "FREQ=DAILY"),
                    property("RDATE", "20240310T023000", "TZID", NEW_YORK),
                ),
            ),
        )
        val tenth = utc("2024-03-10T07:30:00Z")
        val form = draft(tree[0], NEW_YORK, tenth).copy(title = "Handover", occurrence = tenth, series = utc("2024-03-01T14:00:00Z"))
        val late = components(form, tree, Scope.ONE, NEW_YORK, "20240310T023000").single { it.exception() }
        assertEquals(
            "THE POINT: 02:30, as listed, not the 03:30 its instant reads",
            listOf(listOf("20240310T023000", NEW_YORK), listOf("20240310T023000", NEW_YORK)),
            listOf(named(excluded(tree, tenth, NEW_YORK, "20240310T023000")[0], "EXDATE"), named(late, "RECURRENCE-ID")),
        )
    }

    @Test
    fun `an override names its occurrence in its series' form, whatever its own`() {
        // One occurrence of a timed series made all day, one of an all-day
        // series made timed, and one moved to another zone.
        val timed = draft(weekly[0], LONDON, NEXT).copy(occurrence = NEXT, series = TEN)
        val replaced = { form: EventForm, tree: List<EventComponent> ->
            named(components(form, tree, Scope.ONE, LONDON).last { it.exception() }, "RECURRENCE-ID")
        }
        val day = midnight(LocalDate.of(2026, 9, 29))
        assertEquals(
            "THE POINT: by the series' clock",
            listOf(listOf("20260929T100000", LONDON), listOf("20260929T100000", LONDON)),
            listOf(
                replaced(timed.copy(allday = true, start = day, finish = day + 86_400, reading = Reading()), weekly),
                replaced(timed.copy(zone = Zone(NEW_YORK, NEW_YORK), reading = Reading()), weekly),
            ),
        )
        val third = midnight(LocalDate.of(2025, 3, 3))
        assertEquals(
            "THE POINT: by the series' date",
            listOf("20250303", null),
            replaced(EventForm(start = third + 36_000, finish = third + 39_600, zone = Zone(LONDON, LONDON), occurrence = third, series = third), days),
        )
    }

    // ---- a series moved to another weekday ----
    //
    // The server counts only the starts a rule gives, so a series whose start
    // moves to another weekday takes its rule's weekdays along.

    /** [rule] once a series starting on [from] moves to [to], each as `yyyy-MM-dd`. */
    private fun rolled(rule: String, from: String, to: String) =
        org.mochios.calendars.ui.editor.turning(rule, LocalDate.parse(from), LocalDate.parse(to))?.rule

    @Test
    fun `a weekly or daily rule's weekdays move by as many days as its start`() {
        assertEquals(
            "THE POINT: each weekday a day on, or back, the interval as it was and the week start kept, as no weekday passes it",
            listOf(
                "FREQ=WEEKLY;BYDAY=TU",
                "FREQ=WEEKLY;INTERVAL=2;BYDAY=TU,TH;WKST=SU",
                "FREQ=WEEKLY;BYDAY=SU",
                "FREQ=DAILY;BYDAY=TU,WE,TH,FR,SA",
                "FREQ=WEEKLY;BYDAY=MO",
                "FREQ=WEEKLY",
            ),
            listOf(
                rolled("FREQ=WEEKLY;BYDAY=MO", "2024-10-07", "2024-10-08"),
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE;WKST=SU", "2024-10-07", "2024-10-08"),
                rolled("FREQ=WEEKLY;BYDAY=MO", "2024-10-07", "2024-10-06"),
                rolled("FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR", "2024-10-07", "2024-10-08"),
                rolled("FREQ=WEEKLY;BYDAY=MO", "2024-10-07", "2024-10-14"),
                rolled("FREQ=WEEKLY", "2024-10-07", "2024-10-08"),
            ),
        )
    }

    @Test
    fun `a monthly or yearly rule's plain weekdays move by as many days as its start`() {
        assertEquals(
            "THE POINT: Tuesdays of each month, and Tuesdays and Thursdays of January",
            listOf("FREQ=MONTHLY;BYDAY=TU", "FREQ=YEARLY;BYMONTH=1;BYDAY=TU,TH"),
            listOf(
                rolled("FREQ=MONTHLY;BYDAY=MO", "2025-01-06", "2025-01-07"),
                rolled("FREQ=YEARLY;BYMONTH=1;BYDAY=MO,WE", "2025-01-06", "2025-01-07"),
            ),
        )
    }

    @Test
    fun `a monthly or yearly rule's one ordinal weekday becomes its new start's`() {
        assertEquals(
            "THE POINT: the 3rd Wednesday, the 4th Friday from the end, the 5th Friday of November",
            listOf("FREQ=MONTHLY;BYDAY=3WE", "FREQ=MONTHLY;BYDAY=-4FR", "FREQ=YEARLY;BYMONTH=11;BYDAY=5FR"),
            listOf(
                // Tuesday 14 January 2025, the 2nd, to Wednesday the 15th.
                rolled("FREQ=MONTHLY;BYDAY=2TU", "2025-01-14", "2025-01-15"),
                // Friday 31 January 2025, the last, to Friday 7 February.
                rolled("FREQ=MONTHLY;BYDAY=-1FR", "2025-01-31", "2025-02-07"),
                // Thursday 28 November 2024, the 4th, to Friday the 29th.
                rolled("FREQ=YEARLY;BYMONTH=11;BYDAY=4TH", "2024-11-28", "2024-11-29"),
            ),
        )
    }

    @Test
    fun `a yearly rule's one month follows its ordinal weekday into another`() {
        // Thursday 31 October 2024, the last of October, to Thursday 7
        // November, the 4th from the end of November.
        assertEquals("THE POINT: November's, not October's", "FREQ=YEARLY;BYMONTH=11;BYDAY=-4TH", rolled("FREQ=YEARLY;BYMONTH=10;BYDAY=-1TH", "2024-10-31", "2024-11-07"))
    }

    @Test
    fun `a yearly rule naming no month counts its ordinal weekday in the year`() {
        // Monday 10 March 2025 is the year's 10th Monday, and Tuesday the
        // 11th its 10th Tuesday, though the 2nd of March.
        assertEquals("THE POINT: 10TU, not 2TU", "FREQ=YEARLY;BYDAY=10TU", rolled("FREQ=YEARLY;BYDAY=10MO", "2025-03-10", "2025-03-11"))
    }

    // ---- days a move cannot carry ----
    //
    // A rule naming days a move cannot land its occurrences on refuses it
    // (null), and the move is not written; a move within the day changes
    // nothing of its days.

    @Test
    fun `a rule naming several ordinal weekdays, or one its start is not, refuses a move`() {
        assertEquals(
            "THE POINT: several ordinals, one its start is not, and ordinals beside plain weekdays, refused",
            listOf(null, null, null),
            listOf(
                rolled("FREQ=MONTHLY;BYDAY=1MO,3MO", "2025-01-06", "2025-01-07"),
                // Tuesday 21 January 2025 is the 3rd.
                rolled("FREQ=MONTHLY;BYDAY=2TU", "2025-01-21", "2025-01-22"),
                rolled("FREQ=WEEKLY;BYDAY=MO,1WE", "2025-01-06", "2025-01-07"),
            ),
        )
        assertEquals("moved within the day, nothing to carry", "FREQ=MONTHLY;BYDAY=1MO,3MO", rolled("FREQ=MONTHLY;BYDAY=1MO,3MO", "2025-01-06", "2025-01-06"))
    }

    @Test
    fun `a rule naming an ordinal weekday beside days of the month refuses a move`() {
        // The first Monday by its days, 1 to 7.
        assertNull(rolled("FREQ=MONTHLY;BYDAY=1MO;BYMONTHDAY=1,2,3,4,5,6,7", "2025-01-06", "2025-01-07"))
    }

    @Test
    fun `a rule repeating more often than daily and naming weekdays refuses a move by days`() {
        assertEquals(
            "THE POINT: Mondays hourly and every half hour of Mondays and Tuesdays, moved a day, refused; within the day, as they were",
            listOf(null, null, "FREQ=HOURLY;BYDAY=MO"),
            listOf(
                rolled("FREQ=HOURLY;BYDAY=MO", "2025-01-06", "2025-01-07"),
                rolled("FREQ=MINUTELY;INTERVAL=30;BYDAY=MO,TU", "2025-01-06", "2025-01-07"),
                rolled("FREQ=HOURLY;BYDAY=MO", "2025-01-06", "2025-01-06"),
            ),
        )
    }

    @Test
    fun `a rule naming positions in anything but a week refuses a move`() {
        assertEquals(
            "THE POINT: the first Monday of a month and the first weekday of a day, refused",
            listOf(null, null),
            listOf(
                rolled("FREQ=MONTHLY;BYDAY=MO;BYSETPOS=1", "2025-01-06", "2025-01-07"),
                rolled("FREQ=DAILY;BYDAY=MO,TU;BYSETPOS=1", "2025-01-06", "2025-01-07"),
            ),
        )
    }

    @Test
    fun `a rule naming days of the year or weeks refuses a move`() {
        assertEquals(
            "THE POINT: Mondays of week 2, the 100th day and Mondays on it, refused",
            listOf(null, null, null),
            listOf(
                rolled("FREQ=YEARLY;BYWEEKNO=2;BYDAY=MO", "2025-01-06", "2025-01-07"),
                rolled("FREQ=YEARLY;BYYEARDAY=100", "2025-04-10", "2025-04-11"),
                rolled("FREQ=YEARLY;BYYEARDAY=100;BYDAY=MO", "2025-04-07", "2025-04-08"),
            ),
        )
    }

    @Test
    fun `a rule naming days of the month past the 28th either way refuses a move`() {
        assertEquals(
            "THE POINT: the 28th to the 29th, the 30th, the last day to the 31st from the end, the 1st to the day before, refused",
            listOf(null, null, null, null),
            listOf(
                rolled("FREQ=MONTHLY;BYMONTHDAY=28", "2025-01-28", "2025-01-29"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=30", "2025-01-30", "2025-01-31"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=-1", "2025-01-31", "2025-03-01"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=1", "2025-01-01", "2024-12-31"),
            ),
        )
    }

    @Test
    fun `a rule's days of the month a move leaves where they were are kept as written, whatever they are`() {
        assertEquals(
            "THE POINT: the 31st and the last day from 31 January to 31 March, and the 31st beside the 17th from the end moved to the 14th, kept",
            listOf("FREQ=MONTHLY;BYMONTHDAY=31", "FREQ=MONTHLY;BYMONTHDAY=-1", "FREQ=MONTHLY;BYMONTHDAY=31,-14"),
            listOf(
                rolled("FREQ=MONTHLY;BYMONTHDAY=31", "2025-01-31", "2025-03-31"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=-1", "2025-01-31", "2025-03-31"),
                // 15 January is the 17th from the end, 15 February the 14th.
                rolled("FREQ=MONTHLY;BYMONTHDAY=31,-17", "2025-01-15", "2025-02-15"),
            ),
        )
        assertEquals("exactly as written", "FREQ=MONTHLY;BYMONTHDAY=031", rolled("FREQ=MONTHLY;BYMONTHDAY=031", "2025-01-31", "2025-03-31"))
        assertNull("one it moves past the 28th is refused still", rolled("FREQ=MONTHLY;BYMONTHDAY=31,-17", "2025-01-15", "2025-02-16"))
    }

    @Test
    fun `all events of a series on the 31st moved to another month's 31st carries each date to its month's, and drops one with none`() {
        // The 31st from 31 January 2025, May's and December's excluded and
        // August's moved to 12:00, moved to 31 March: May's goes to July's,
        // August's to October's, and December's, two months on, to no 31
        // February, so it goes.
        val tree = bearing(
            "20250131",
            "FREQ=MONTHLY;BYMONTHDAY=31",
            listOf(property("EXDATE", "20250531T100000", "TZID", LONDON), property("EXDATE", "20251231T100000", "TZID", LONDON)),
            replacing("20250831T100000", "20250831T120000"),
        )
        assertEquals(
            "THE POINT: the rule as written, the 31sts two months on",
            listOf("20250331T100000", "FREQ=MONTHLY;BYMONTHDAY=31", listOf("20250731T100000"), listOf(listOf("20251031T100000", "20251031T120000"))),
            outcome(components(advanced(draft(tree[0], LONDON), 59), tree, Scope.ALL, LONDON)),
        )
    }

    @Test
    fun `a rule naming several months, or another, refuses a move into another month`() {
        // Every Monday of March and April, of May, and the last Thursday of
        // October and November, each moved into the next month.
        assertEquals(
            "THE POINT: refused",
            listOf(null, null, null),
            listOf(
                rolled("FREQ=YEARLY;BYMONTH=3,4;BYDAY=MO", "2025-03-31", "2025-04-01"),
                rolled("FREQ=YEARLY;BYMONTH=5;BYDAY=MO", "2025-03-31", "2025-04-01"),
                rolled("FREQ=YEARLY;BYMONTH=10,11;BYDAY=-1TH", "2024-10-31", "2024-11-07"),
            ),
        )
    }

    // ---- days a move carries ----

    @Test
    fun `a rule's days of the month move as far as its start within the 28 every month has`() {
        assertEquals(
            "THE POINT: the 16th, the 3rd and 17th, the last day, the Tuesday 7th and 8th, the first Tuesday by its days, and Saturday the 14th",
            listOf(
                "FREQ=MONTHLY;BYMONTHDAY=16",
                "FREQ=MONTHLY;BYMONTHDAY=3,17",
                "FREQ=MONTHLY;BYMONTHDAY=-1",
                "FREQ=MONTHLY;BYDAY=TU;BYMONTHDAY=7,8",
                "FREQ=MONTHLY;BYDAY=TU;BYMONTHDAY=2,3,4,5,6,7,8",
                "FREQ=DAILY;BYDAY=SA;BYMONTHDAY=14",
                "FREQ=WEEKLY;BYDAY=SA;BYMONTHDAY=14",
            ),
            listOf(
                rolled("FREQ=MONTHLY;BYMONTHDAY=15", "2025-01-15", "2025-01-16"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=1,15", "2025-01-01", "2025-01-03"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=-2", "2025-01-30", "2025-01-31"),
                rolled("FREQ=MONTHLY;BYDAY=MO;BYMONTHDAY=6,7", "2025-01-06", "2025-01-07"),
                rolled("FREQ=MONTHLY;BYDAY=MO;BYMONTHDAY=1,2,3,4,5,6,7", "2025-01-06", "2025-01-07"),
                rolled("FREQ=DAILY;BYDAY=FR;BYMONTHDAY=13", "2024-12-13", "2024-12-14"),
                rolled("FREQ=WEEKLY;BYDAY=FR;BYMONTHDAY=13", "2024-12-13", "2024-12-14"),
            ),
        )
    }

    @Test
    fun `a monthly or yearly rule's plain weekdays refuse a move out of its one month`() {
        // Every Monday of March, from Monday 31 March 2025, moved to Tuesday
        // 1 April: April's Tuesdays would drop March's other Mondays, and
        // March's Tuesdays would not give the new start.
        assertEquals(
            "THE POINT: refused",
            listOf(null, null),
            listOf(
                rolled("FREQ=YEARLY;BYMONTH=3;BYDAY=MO", "2025-03-31", "2025-04-01"),
                rolled("FREQ=MONTHLY;BYMONTH=3;BYDAY=MO", "2025-03-31", "2025-04-01"),
            ),
        )
        assertEquals("a move within the month keeps it", "FREQ=YEARLY;BYMONTH=3;BYDAY=TU", rolled("FREQ=YEARLY;BYMONTH=3;BYDAY=MO", "2025-03-24", "2025-03-25"))
    }

    @Test
    fun `a rule's one month follows its start into another only where it gives one day a month`() {
        assertEquals(
            "THE POINT: April's, every year on its start's day, on the 15th and on the 1st Tuesday; every day, Mondays and several days of March refused",
            listOf(
                "FREQ=YEARLY;BYMONTH=4",
                "FREQ=MONTHLY;BYMONTH=4;BYMONTHDAY=15",
                "FREQ=YEARLY;BYMONTH=4;BYDAY=1TU",
                null,
                null,
                null,
            ),
            listOf(
                rolled("FREQ=YEARLY;BYMONTH=3", "2025-03-31", "2025-04-01"),
                rolled("FREQ=MONTHLY;BYMONTH=3;BYMONTHDAY=15", "2025-03-15", "2025-04-15"),
                // Monday 31 March 2025, the 5th, to Tuesday 1 April, the 1st.
                rolled("FREQ=YEARLY;BYMONTH=3;BYDAY=5MO", "2025-03-31", "2025-04-01"),
                rolled("FREQ=DAILY;BYMONTH=3", "2025-03-31", "2025-04-01"),
                rolled("FREQ=WEEKLY;BYMONTH=3;BYDAY=MO", "2025-03-31", "2025-04-01"),
                rolled("FREQ=YEARLY;BYMONTH=3;BYMONTHDAY=1,15", "2025-03-15", "2025-04-15"),
            ),
        )
    }

    @Test
    fun `a weekly rule picking positions in its weeks moves them with its start`() {
        // The first of Monday, Wednesday and Friday, from Monday 6 January
        // 2025, moved to Thursday the 9th: Thursdays still.
        assertEquals(
            "THE POINT: the first of Thursday, Saturday and Monday in weeks from Thursday, not left as it was",
            "FREQ=WEEKLY;BYDAY=TH,SA,MO;BYSETPOS=1;WKST=TH",
            rolled("FREQ=WEEKLY;BYDAY=MO,WE,FR;BYSETPOS=1", "2025-01-06", "2025-01-09"),
        )
    }

    @Test
    fun `a weekly rule repeating every so many weeks moves its week start with its weekdays`() {
        // Saturday and Sunday every other week, from Saturday 4 January 2025,
        // moved a day: Sunday and Monday in one week, which starts on Tuesday.
        // Weeks from Saturday, moved a day, keep both in one week, and so
        // does a Monday moved to Tuesday.
        assertEquals(
            "THE POINT: the week start moved, added where the rule named none, where a weekday passes it, and kept where none does",
            listOf(
                "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;WKST=TU",
                "FREQ=WEEKLY;INTERVAL=2;WKST=SA;BYDAY=SU,MO",
                "FREQ=WEEKLY;INTERVAL=2;BYDAY=TU;COUNT=5",
            ),
            listOf(
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU", "2025-01-04", "2025-01-05"),
                rolled("FREQ=WEEKLY;INTERVAL=2;WKST=SA;BYDAY=SA,SU", "2025-01-04", "2025-01-05"),
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO;COUNT=5", "2025-01-06", "2025-01-07"),
            ),
        )
        assertEquals(
            "every week, every other month, or whole weeks on, the weeks start where they did",
            listOf("FREQ=WEEKLY;BYDAY=SU,MO", "FREQ=MONTHLY;INTERVAL=2;BYDAY=SU", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU"),
            listOf(
                rolled("FREQ=WEEKLY;BYDAY=SA,SU", "2025-01-04", "2025-01-05"),
                rolled("FREQ=MONTHLY;INTERVAL=2;BYDAY=SA", "2025-01-04", "2025-01-05"),
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU", "2025-01-04", "2025-01-18"),
            ),
        )
    }

    @Test
    fun `this and following of an every-other-weekend series moved a day keeps a later override, a day on`() {
        // Saturday and Sunday every other week at 10:00 from Saturday 8 March
        // 2025, the 22nd's moved to 14:00; cut at Sunday the 9th and moved to
        // Monday the 10th. The new weeks start on Tuesday, so the 23rd is in
        // the series' third week, as the 22nd was.
        val tree = bearing("20250308", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU", emptyList(), replacing("20250322T100000", "20250322T140000"))
        val occurrence = CalendarsMapping.moment(property("DTSTART", "20250309T100000", "TZID", LONDON)) / 1000
        val form = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, advanced(form, 1), occurrence, LONDON)!!
        assertEquals(
            "THE POINT: the override kept, on the 23rd",
            listOf("FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;WKST=TU", listOf(listOf("20250323T100000", "20250323T140000"))),
            listOf(after[0].value("RRULE"), after.drop(1).map { listOf(it.value("RECURRENCE-ID"), it.value("DTSTART")) }),
        )
    }

    @Test
    fun `a copy of all events from the custom settings moved a day keeps the week start the move gives`() {
        // Saturday and Sunday every other week from Saturday 4 January 2025,
        // as the custom settings say it, moved to Sunday.
        val tree = dated("20250104", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU")
        val form = advanced(draft(tree[0], LONDON), 1).copy(recurrence = Recurrence(Frequency.WEEKLY, interval = 2, days = setOf(6, 0)))
        val copy = duplicate(form, Scope.ALL, tree, LONDON)
        assertEquals(
            "THE POINT: Monday and Sunday every other week from Tuesday, not weeks from Monday that part them",
            "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;WKST=TU",
            components(copy, emptyList(), Scope.ALL, LONDON).single().value("RRULE"),
        )
    }

    @Test
    fun `a week start keeps its place in a rule, follows the times of day a move adds, and comes last from the settings`() {
        // Saturday and Sunday every other week from Saturday 4 January 2025
        // at 10:00, listing 10:20 on the 18th; cut there and moved to 11:20 on
        // Sunday the 19th: the hour moves, the minute is named, and the week
        // start follows them.
        val tree = bearing("20250104", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU;BYHOUR=10", listOf(property("RDATE", "20250118T102000", "TZID", LONDON)))
        val occurrence = london("20250118T102000")
        val opened = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, shifted(opened, 90_000).copy(reading = Reading()), occurrence, LONDON)!!
        assertEquals(
            "THE POINT: written where it was, after the times of day, and after the count",
            listOf(
                "FREQ=WEEKLY;INTERVAL=2;WKST=TU;BYDAY=SU,MO",
                "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;BYHOUR=11;BYMINUTE=0;WKST=TU",
                "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,SA;COUNT=5;WKST=SU",
            ),
            listOf(
                rolled("FREQ=WEEKLY;INTERVAL=2;WKST=MO;BYDAY=SA,SU", "2025-01-04", "2025-01-05"),
                after[0].value("RRULE"),
                Recurrence(Frequency.WEEKLY, interval = 2, days = setOf(6, 0), ending = org.mochios.calendars.ui.editor.Ending.COUNT, count = 5, week = 0).rule(LONDON),
            ),
        )
    }

    /** A London series at [time] by [rule] from [day], `yyyyMMdd`, an hour long. */
    private fun dated(day: String, rule: String, time: String = "100000") = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "${day}T$time", "TZID", LONDON),
                property("DURATION", "PT1H"),
                property("RRULE", rule),
            ),
        ),
    )

    /** [tree]'s master as all events writes it once [change] is made to its form. */
    private fun whole(tree: List<EventComponent>, change: (EventForm) -> EventForm): EventComponent =
        components(change(draft(tree[0], LONDON)), tree, Scope.ALL, LONDON).first()

    @Test
    fun `a series moved whole to another weekday writes its rule with the new start's weekdays`() {
        assertEquals(
            "THE POINT: Tuesdays from the 8th, and Tuesdays from a move across midnight",
            listOf(
                listOf(property("DTSTART", "20241008T100000", "TZID", LONDON), property("RRULE", "FREQ=WEEKLY;BYDAY=TU")),
                listOf(property("DTSTART", "20241008T010000", "TZID", LONDON), property("RRULE", "FREQ=WEEKLY;BYDAY=TU")),
            ),
            listOf(
                whole(dated("20241007", "FREQ=WEEKLY;BYDAY=MO")) { advanced(it, 1) },
                whole(dated("20241007", "FREQ=WEEKLY;BYDAY=MO", "230000")) { shifted(it, 7_200).copy(reading = Reading()) },
            ).map { listOf(it.property("DTSTART"), it.property("RRULE")) },
        )
    }

    @Test
    fun `a series moved whole to another zone at its reading keeps its weekdays`() {
        // 22:00 on Mondays in London, moved to 22:00 in New York: 03:00 on
        // Tuesdays in London.
        val master = whole(dated("20241007", "FREQ=WEEKLY;BYDAY=MO", "220000")) { form ->
            form.copy(zone = Zone(NEW_YORK, NEW_YORK), start = moved(form.start, LONDON, NEW_YORK), finish = moved(form.finish, LONDON, NEW_YORK), reading = Reading())
        }
        assertEquals("THE POINT: Mondays still", "FREQ=WEEKLY;BYDAY=MO", master.value("RRULE"))
    }

    @Test
    fun `a series moved whole with weekdays the editor set otherwise keeps them as set`() {
        val master = whole(dated("20241007", "FREQ=WEEKLY;BYDAY=MO")) { form ->
            advanced(form, 1).copy(recurrence = Recurrence(Frequency.WEEKLY, days = setOf(3)))
        }
        assertEquals("THE POINT: Wednesdays, as set", "FREQ=WEEKLY;BYDAY=WE", master.value("RRULE"))
    }

    /** What [tree] cut at its occurrence on [day] and moved a day goes on as, and what it leaves before. */
    private fun onto(tree: List<EventComponent>, day: String): Pair<EventComponent, EventComponent> {
        val occurrence = CalendarsMapping.moment(property("DTSTART", "${day}T100000", "TZID", LONDON)) / 1000
        val form = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val (before, after) = org.mochios.calendars.ui.editor.split(tree, advanced(form, 1), occurrence, LONDON)!!
        return before.single() to after.single()
    }

    /** The instant [tree]'s master starts at. */
    private fun begun(tree: List<EventComponent>) = CalendarsMapping.moment(tree[0].property("DTSTART")!!) / 1000

    @Test
    fun `this and following moved to another weekday writes the new series with the new start's weekdays`() {
        val (before, after) = onto(dated("20241007", "FREQ=WEEKLY;BYDAY=MO"), "20241021")
        assertEquals(
            "THE POINT: Mondays until the cut, Tuesdays from the 22nd",
            listOf("FREQ=WEEKLY;BYDAY=MO;UNTIL=20241021T085959Z", "20241022T100000", "FREQ=WEEKLY;BYDAY=TU"),
            listOf(before.value("RRULE"), after.value("DTSTART"), after.value("RRULE")),
        )
    }

    /**
     * Mondays at 10:00 from 7 October 2024 ending on 4 November, cut at the
     * 21st and moved a day later: the new series' end moves with it, so it
     * keeps the 21st, the 28th and the 4th as the 22nd, the 29th and the 5th.
     */
    @Test
    fun `this and following moved a day later moves the series' end a day later`() {
        val (_, after) = onto(dated("20241007", "FREQ=WEEKLY;BYDAY=MO;UNTIL=20241104T235959Z"), "20241021")
        assertEquals("THE POINT: ending a day later", "FREQ=WEEKLY;BYDAY=TU;UNTIL=20241105T235959Z", after.value("RRULE"))
    }

    @Test
    fun `this and following moved off its ordinal weekday writes the new series with the cut's new weekday`() {
        // Tuesday 11 February 2025, the 2nd, to Wednesday the 12th, the 2nd.
        val (_, after) = onto(dated("20250114", "FREQ=MONTHLY;BYDAY=2TU"), "20250211")
        assertEquals("THE POINT: the 2nd Wednesday, as the 12th is", "FREQ=MONTHLY;BYDAY=2WE", after.value("RRULE"))
    }

    @Test
    fun `a copy of all events with the start moved to another weekday moves the weekdays as a save would`() {
        val tree = dated("20241007", "FREQ=WEEKLY;BYDAY=MO")
        val occurrence = begun(tree) + 14 * 86_400
        val form = advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), 1)
        val copy = duplicate(form, Scope.ALL, tree, LONDON)
        assertEquals(
            "THE POINT: Tuesdays from the 8th, as the series it copies would be",
            listOf("20241008T100000", "FREQ=WEEKLY;BYDAY=TU"),
            components(copy, emptyList(), Scope.ALL, LONDON).single().let { listOf(it.value("DTSTART"), it.value("RRULE")) },
        )
        // One copied as it stands keeps it.
        val kept = duplicate(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), Scope.ALL, tree, LONDON)
        assertEquals("FREQ=WEEKLY;BYDAY=MO", kept.recurrence.rule)
    }

    /** [dated] with [extra] properties on its master and [others] beside it. */
    private fun bearing(day: String, rule: String, extra: List<EventProperty>, vararg others: EventComponent) =
        listOf(dated(day, rule)[0].let { it.copy(properties = it.properties + extra) }) + others

    /** An override of the occurrence at [replaced], `yyyyMMdd'T'HHmmss` in London, from [start] for an hour. */
    private fun replacing(replaced: String, start: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Stand-up, moved"),
            property("RECURRENCE-ID", replaced, "TZID", LONDON),
            property("DTSTART", start, "TZID", LONDON),
            property("DURATION", "PT1H"),
        ),
    )

    @Test
    fun `a series moved whole off its ordinal weekday takes its exclusions and overrides to the days its rule then gives`() {
        // The 2nd Tuesday from 14 January 2025, moved to the 3rd Wednesday:
        // February's exclusion, of the 11th, goes to the 19th, and March's
        // override, of the 11th moved to 11:00, names the 19th.
        val tree = bearing(
            "20250114",
            "FREQ=MONTHLY;BYDAY=2TU",
            listOf(property("EXDATE", "20250211T100000", "TZID", LONDON)),
            replacing("20250311T100000", "20250311T110000"),
        )
        val saved = components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: the 19ths, not the 12ths",
            listOf("20250219T100000", "20250319T100000"),
            listOf(saved[0].value("EXDATE"), saved[1].value("RECURRENCE-ID")),
        )
    }

    @Test
    fun `a series moved whole off its ordinal weekday keeps a moved override beside its occurrence`() {
        // March's 2nd Tuesday, the 11th, moved to 11:00 that day and
        // February's to 15:00 the day before: each stays as far from its
        // occurrence, the 3rd Wednesday, the 19th, as it was.
        val tree = bearing(
            "20250114",
            "FREQ=MONTHLY;BYDAY=2TU",
            emptyList(),
            replacing("20250311T100000", "20250311T110000"),
            replacing("20250211T100000", "20250210T150000"),
        )
        val saved = components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: from 11:00 on the 19th and 15:00 on the 18th, not the 12th and 11th",
            listOf(listOf("20250319T100000", "20250319T110000"), listOf("20250219T100000", "20250218T150000")),
            saved.drop(1).map { listOf(it.value("RECURRENCE-ID"), it.value("DTSTART")) },
        )
    }

    @Test
    fun `a series moved whole onto a fifth weekday drops the exclusions and overrides of months that have none`() {
        // The 4th Tuesday from 22 October 2024 moved a week on, to the 5th:
        // November has four Tuesdays, December five.
        val tree = bearing(
            "20241022",
            "FREQ=MONTHLY;BYDAY=4TU",
            listOf(property("EXDATE", "20241126T100000", "TZID", LONDON), property("EXDATE", "20241224T100000", "TZID", LONDON)),
            replacing("20241126T100000", "20241126T110000"),
            replacing("20241224T100000", "20241224T110000"),
        )
        val saved = components(advanced(draft(tree[0], LONDON), 7), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: November's gone, December's on the 31st",
            listOf(
                "FREQ=MONTHLY;BYDAY=5TU",
                listOf(property("EXDATE", "20241231T100000", "TZID", LONDON)),
                listOf(listOf("20241231T100000", "20241231T110000")),
            ),
            listOf(
                saved[0].value("RRULE"),
                saved[0].all("EXDATE"),
                saved.drop(1).map { listOf(it.value("RECURRENCE-ID"), it.value("DTSTART")) },
            ),
        )
    }

    @Test
    fun `the occurrences of a series moved off its ordinal weekday land on the days its new rule gives`() {
        val tree = dated("20250114", "FREQ=MONTHLY;BYDAY=2TU")
        val series = whole(tree) { advanced(it, 1) }
        val land = org.mochios.calendars.ui.editor.landings(tree[0], series, Long.MIN_VALUE, LONDON)!!
        assertEquals(
            "THE POINT: the 3rd Wednesdays, not a day after each 2nd Tuesday, and a day on for a date the rule does not give",
            listOf(LocalDate.of(2025, 1, 15), LocalDate.of(2025, 2, 19), LocalDate.of(2025, 3, 19), LocalDate.of(2025, 2, 13)).map { it.atTime(10, 0) },
            listOf(LocalDate.of(2025, 1, 14), LocalDate.of(2025, 2, 11), LocalDate.of(2025, 3, 11), LocalDate.of(2025, 2, 12)).map { land(it.atTime(10, 0)) },
        )
        assertNull(
            "a month with no 5th Tuesday gives none",
            org.mochios.calendars.ui.editor.landings(dated("20241022", "FREQ=MONTHLY;BYDAY=4TU")[0], whole(dated("20241022", "FREQ=MONTHLY;BYDAY=4TU")) { advanced(it, 7) }, Long.MIN_VALUE, LONDON)!!
                .invoke(LocalDate.of(2024, 11, 26).atTime(10, 0)),
        )
        assertNull(
            "a series moved by plain weekdays lands where a move by days puts it",
            org.mochios.calendars.ui.editor.landings(dated("20241007", "FREQ=WEEKLY;BYDAY=MO")[0], whole(dated("20241007", "FREQ=WEEKLY;BYDAY=MO")) { advanced(it, 1) }, Long.MIN_VALUE, LONDON),
        )
    }

    // ---- this and following from a date listed at another time of day ----
    //
    // Daily at 09:00 in London from Sunday 20 October 2024, listing 15:00 on
    // the 24th and the 28th; the 26th's excluded, and a stale exclusion of
    // 10:00 on the 29th; the 27th's moved to 11:00, and an override of 10:30
    // on the 30th, which names no occurrence. Cut at the 24th's 15:00, with
    // only its title changed, the series goes on daily at 15:00, six hours
    // on, and what it carries moves as far.

    private val besides = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241020T090000", "TZID", LONDON),
                property("DTEND", "20241020T100000", "TZID", LONDON),
                property("RRULE", "FREQ=DAILY"),
                property("RDATE", "20241024T150000", "TZID", LONDON),
                property("RDATE", "20241028T150000", "TZID", LONDON),
                property("EXDATE", "20241026T090000", "TZID", LONDON),
                property("EXDATE", "20241029T100000", "TZID", LONDON),
            ),
        ),
        aside("20241027T090000", "20241027T110000"),
        aside("20241030T103000", "20241030T103000"),
    )

    /** An override of [besides]' occurrence at [replaced], from [start] for an hour. */
    private fun aside(replaced: String, start: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Stand-up, moved"),
            property("RECURRENCE-ID", replaced, "TZID", LONDON),
            property("DTSTART", start, "TZID", LONDON),
            property("DURATION", "PT1H"),
        ),
    )

    /** What [tree] goes on as from its date listed at [at], cut there with only its title changed. */
    private fun from(tree: List<EventComponent>, at: String): List<EventComponent> {
        val occurrence = CalendarsMapping.moment(property("DTSTART", at, "TZID", LONDON)) / 1000
        val form = draft(tree[0], LONDON, occurrence).copy(title = "Stand-up, late", occurrence = occurrence, series = begun(tree))
        return org.mochios.calendars.ui.editor.split(tree, form, occurrence, LONDON)!!.second
    }

    @Test
    fun `this and following from a date listed at another time of day moves the exclusions as far as the series' time of day`() {
        assertEquals(
            "THE POINT: the 26th's 15:00 excluded, and the stale exclusion, naming nothing, gone",
            listOf(property("EXDATE", "20241026T150000", "TZID", LONDON)),
            from(besides, "20241024T150000")[0].all("EXDATE"),
        )
    }

    @Test
    fun `this and following from a date listed at another time of day moves the other dates listed, and leaves the one cut at`() {
        assertEquals(
            "THE POINT: the 24th's at the start still, the 28th's six hours on",
            listOf(property("RDATE", "20241024T150000", "TZID", LONDON), property("RDATE", "20241028T210000", "TZID", LONDON)),
            from(besides, "20241024T150000")[0].all("RDATE"),
        )
    }

    @Test
    fun `this and following from a date listed at another time of day moves the overrides, and drops one naming no occurrence`() {
        val overrides = from(besides, "20241024T150000").drop(1)
        assertEquals(
            "THE POINT: the 27th's replacing its 15:00, from 17:00; none for the 30th's 16:30",
            listOf(listOf("20241027T150000", "20241027T170000")),
            overrides.map { listOf(it.value("RECURRENCE-ID"), it.value("DTSTART")) },
        )
    }

    @Test
    fun `this and following from a date an hourly series lists between its steps is refused`() {
        // Every three hours from 09:00, with 15:30 listed and 18:00 excluded:
        // the new series cannot step from both 15:30 and the rule's own hours.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("DTSTART", "20241020T090000", "TZID", LONDON),
                    property("DURATION", "PT1H"),
                    property("RRULE", "FREQ=HOURLY;INTERVAL=3"),
                    property("RDATE", "20241020T153000", "TZID", LONDON),
                    property("EXDATE", "20241020T180000", "TZID", LONDON),
                ),
            ),
        )
        org.junit.Assert.assertThrows("THE POINT: refused", org.mochios.calendars.ui.editor.Immovable::class.java) { from(tree, "20241020T153000") }
    }

    @Test
    fun `this and following dragged from a date listed at another time of day takes that date's override along`() {
        // Daily at 09:00, listing 15:00 on the 24th, which has an override
        // ("Special") at its own time, dragged an hour on for it and those
        // after it. A drag's form names no occurrence, so the override goes
        // with the drag.
        val tree = listOf(
            besides[0].copy(properties = besides[0].properties.filterNot { it.name == "EXDATE" || it.value == "20241028T150000" }),
            aside("20241024T150000", "20241024T150000").let { own -> own.copy(properties = own.properties.map { if (it.name == "SUMMARY") property("SUMMARY", "Special") else it }) },
        )
        val cut = CalendarsMapping.moment(property("DTSTART", "20241024T150000", "TZID", LONDON)) / 1000
        // As the calendar's drag builds it.
        val placed = org.mochios.calendars.ui.editor.drafted(tree[0], cut, LONDON)
        val form = org.mochios.calendars.ui.editor.dropped(placed, draft(tree[1], LONDON), cut + 3_600, 3_600)
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, form, cut, LONDON)!!
        assertEquals(
            "THE POINT: the new series from 16:00, its first occurrence's override moved with it, not dropped",
            listOf("20241024T160000", listOf(listOf("Special", "20241024T160000", "20241024T160000"))),
            listOf(after[0].value("DTSTART"), after.drop(1).map { listOf(it.value("SUMMARY"), it.value("RECURRENCE-ID"), it.value("DTSTART")) }),
        )
    }

    @Test
    fun `this and following from an occurrence its rule gives at another hour leaves what it carries where it was`() {
        // Daily at 09:00 and 17:00 from Sunday 20 October 2024, the 22nd's
        // 09:00 and the 23rd's 17:00 excluded and the 22nd's 17:00 moved to
        // 17:30. Cut at the 21st's 17:00, which the rule gives, with only its
        // title changed: no time of day moved.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Stand-up"),
                    property("DTSTART", "20241020T090000", "TZID", LONDON),
                    property("DURATION", "PT1H"),
                    property("RRULE", "FREQ=DAILY;BYHOUR=9,17"),
                    property("EXDATE", "20241022T090000", "TZID", LONDON),
                    property("EXDATE", "20241023T170000", "TZID", LONDON),
                ),
            ),
            aside("20241022T170000", "20241022T173000"),
        )
        val after = from(tree, "20241021T170000")
        assertEquals(
            "THE POINT: the exclusions and the override where they were",
            listOf(
                "20241021T170000",
                listOf(property("EXDATE", "20241022T090000", "TZID", LONDON), property("EXDATE", "20241023T170000", "TZID", LONDON)),
                listOf(listOf("20241022T170000", "20241022T173000")),
            ),
            listOf(after[0].value("DTSTART"), after[0].all("EXDATE"), after.drop(1).map { listOf(it.value("RECURRENCE-ID"), it.value("DTSTART")) }),
        )
    }

    // ---- a rule naming its times of day, moved ----

    /** [rule] as a series from [start] moved from [from] to [to] writes it, each `yyyyMMdd'T'HHmmss` ([clocking]). */
    private fun clocks(rule: String, start: String, from: String, to: String): String? {
        val read = { text: String -> org.mochios.calendars.ui.editor.stated(text)!! }
        return org.mochios.calendars.ui.editor.clocking(rule, read(start), read(from), read(to))
    }

    @Test
    fun `a rule naming its times of day moves them as far as its start`() {
        // Daily at 09:00 and 17:00 from Sunday 20 October 2024.
        assertEquals(
            "THE POINT: its 17:00 moved to 18:00 gives 10:00 and 18:00, hourly too; to 17:30, its minutes move; a day on as well, its hours alone",
            listOf("FREQ=DAILY;BYHOUR=10,18", "FREQ=HOURLY;BYHOUR=10,18", "FREQ=DAILY;BYHOUR=9,17;BYMINUTE=30", "FREQ=WEEKLY;BYDAY=MO;BYHOUR=10,18"),
            listOf(
                clocks("FREQ=DAILY;BYHOUR=9,17", "20241020T090000", "20241021T170000", "20241021T180000"),
                clocks("FREQ=HOURLY;BYHOUR=9,17", "20241020T090000", "20241021T170000", "20241021T180000"),
                clocks("FREQ=DAILY;BYHOUR=9,17;BYMINUTE=0", "20241020T090000", "20241021T170000", "20241021T173000"),
                clocks("FREQ=WEEKLY;BYDAY=MO;BYHOUR=9,17", "20241021T090000", "20241021T170000", "20241022T180000"),
            ),
        )
        assertEquals(
            "one naming no time of day, or one moved by whole days, exactly as written",
            listOf("FREQ=DAILY", "FREQ=DAILY;BYHOUR=17,9"),
            listOf(
                clocks("FREQ=DAILY", "20241020T090000", "20241021T090000", "20241021T100000"),
                clocks("FREQ=DAILY;BYHOUR=17,9", "20241020T090000", "20241021T170000", "20241022T170000"),
            ),
        )
    }

    @Test
    fun `a daily rule naming its hours moves one past midnight to the next day`() {
        assertEquals(
            "THE POINT: 23:00 two hours on is the next day's 01:00, and 17:00 eight hours on is",
            listOf("FREQ=DAILY;BYHOUR=1,11", "FREQ=DAILY;BYHOUR=1,17"),
            listOf(
                clocks("FREQ=DAILY;BYHOUR=9,23", "20241020T090000", "20241021T230000", "20241022T010000"),
                clocks("FREQ=DAILY;BYHOUR=9,17", "20241020T090000", "20241021T170000", "20241022T010000"),
            ),
        )
    }

    @Test
    fun `a rule picking days whose hours a move carries past midnight is left as it is`() {
        // Monday 21 October 2024's 23:00 moved to 01:00 on Tuesday.
        assertEquals(
            "THE POINT: weekdays, weeks, every other day, a position and a day of the month would give it on the wrong day",
            listOf(null, null, null, null, null),
            listOf(
                "FREQ=WEEKLY;BYDAY=MO;BYHOUR=9,23",
                "FREQ=WEEKLY;BYHOUR=9,23",
                "FREQ=DAILY;INTERVAL=2;BYHOUR=9,23",
                "FREQ=DAILY;BYHOUR=9,23;BYSETPOS=-1",
                "FREQ=MONTHLY;BYMONTHDAY=21;BYHOUR=9,23",
            ).map { clocks(it, "20241021T090000", "20241021T230000", "20241022T010000") },
        )
    }

    @Test
    fun `a rule naming its minutes alone names the hour a move takes them to`() {
        // Daily at 09:00 and 09:30, cut at 15:00, a date it lists, moved to
        // 16:00: 10:00 and 10:30 from a start at 16:00.
        assertEquals(
            "THE POINT: the hour named",
            "FREQ=DAILY;BYMINUTE=0,30;BYHOUR=10",
            clocks("FREQ=DAILY;BYMINUTE=0,30", "20241020T090000", "20241024T150000", "20241024T160000"),
        )
        assertEquals(
            "the start moved an hour gives the hour itself",
            "FREQ=DAILY;BYMINUTE=0,30",
            clocks("FREQ=DAILY;BYMINUTE=0,30", "20241020T090000", "20241020T090000", "20241020T100000"),
        )
    }

    @Test
    fun `a rule whose moved times are no longer each hour with each minute is left as it is`() {
        // 09:00, 09:30, 17:00 and 17:30 half an hour on are 09:30, 10:00,
        // 17:30 and 18:00, which no hours and minutes give alone; so are
        // 09:00, 09:45, 17:00 and 17:45.
        assertEquals(
            listOf(null, null),
            listOf("FREQ=DAILY;BYHOUR=9,17;BYMINUTE=0,30", "FREQ=DAILY;BYHOUR=9,17;BYMINUTE=0,45")
                .map { clocks(it, "20241020T090000", "20241021T170000", "20241021T173000") },
        )
    }

    /** Daily at 09:00 and 17:00 in London from Sunday 20 October 2024, the 22nd's 09:00 and the 23rd's 17:00 excluded, the 22nd's 17:00 moved to 17:30. */
    private val hourly = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241020T090000", "TZID", LONDON),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=DAILY;BYHOUR=9,17"),
                property("EXDATE", "20241022T090000", "TZID", LONDON),
                property("EXDATE", "20241023T170000", "TZID", LONDON),
            ),
        ),
        aside("20241022T170000", "20241022T173000"),
    )

    /** What [tree] goes on as cut at its occurrence at [at] and moved [seconds] on. */
    private fun onward(tree: List<EventComponent>, at: String, seconds: Long): List<EventComponent> {
        val occurrence = CalendarsMapping.moment(property("DTSTART", at, "TZID", LONDON)) / 1000
        val form = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        return org.mochios.calendars.ui.editor.split(tree, shifted(form, seconds).copy(reading = Reading()), occurrence, LONDON)!!.second
    }

    /** [series]' start, rule and excluded dates, and its overrides' RECURRENCE-ID and DTSTART. */
    private fun outcome(series: List<EventComponent>) = listOf(
        series[0].value("DTSTART"),
        series[0].value("RRULE"),
        series[0].all("EXDATE").flatMap { it.value.split(",") },
        series.drop(1).map { listOf(it.value("RECURRENCE-ID"), it.value("DTSTART")) },
    )

    @Test
    fun `this and following moved an hour from an occurrence its rule gives at another hour moves its hours and what it carries`() {
        assertEquals(
            "THE POINT: 10:00 and 18:00 from the 21st's 18:00, the exclusions and override an hour on",
            listOf(
                "20241021T180000",
                "FREQ=DAILY;BYHOUR=10,18",
                listOf("20241022T100000", "20241023T180000"),
                listOf(listOf("20241022T180000", "20241022T183000")),
            ),
            outcome(onward(hourly, "20241021T170000", 3_600)),
        )
    }

    @Test
    fun `all events of a series naming its hours moved an hour moves its hours and what it carries`() {
        val saved = components(shifted(draft(hourly[0], LONDON), 3_600).copy(reading = Reading()), hourly, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: 10:00 and 18:00 from the 20th's 10:00, the exclusions and override an hour on",
            listOf(
                "20241020T100000",
                "FREQ=DAILY;BYHOUR=10,18",
                listOf("20241022T100000", "20241023T180000"),
                listOf(listOf("20241022T180000", "20241022T183000")),
            ),
            outcome(saved),
        )
    }

    /**
     * 09:00 and 23:00 on Mondays in London from 21 October 2024, the [excluded]
     * 23:00 taken out and the [moved] 09:00 at 09:30.
     */
    private fun nightly(excluded: String, moved: String) = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241021T090000", "TZID", LONDON),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=WEEKLY;BYDAY=MO;BYHOUR=9,23"),
                property("EXDATE", "${excluded}T230000", "TZID", LONDON),
            ),
        ),
        aside("${moved}T090000", "${moved}T093000"),
    )

    @Test
    fun `all events of a series picking weekdays moved so a time of day would pass midnight is refused`() {
        val tree = nightly("20241028", "20241104")
        org.junit.Assert.assertThrows("THE POINT: refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            components(shifted(draft(tree[0], LONDON), 7_200).copy(reading = Reading()), tree, Scope.ALL, LONDON)
        }
    }

    @Test
    fun `this and following of a series picking weekdays moved past midnight is refused`() {
        // The 28th's 23:00 moved to 01:00 on Tuesday the 29th.
        org.junit.Assert.assertThrows("THE POINT: refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            onward(nightly("20241104", "20241111"), "20241028T230000", 7_200)
        }
    }

    /** Yearly on its 100th day at 10:00 in London from Thursday 10 April 2025. */
    private val hundredth = dated("20250410", "FREQ=YEARLY;BYYEARDAY=100")

    /** [hundredth]'s occurrence on 10 April 2026, opened in the editor. */
    private fun hundred(): EventForm {
        val occurrence = CalendarsMapping.moment(property("DTSTART", "20260410T100000", "TZID", LONDON)) / 1000
        return draft(hundredth[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(hundredth))
    }

    @Test
    fun `a series naming days a move cannot carry, saved with its repeat changed, writes the repeat set`() {
        // The refusal is judged on the rule the save writes: the 100th day,
        // moved a day and set to repeat yearly, is yearly from the 11th.
        val saved = components(advanced(hundred(), 1).copy(recurrence = Recurrence(Frequency.YEARLY)), hundredth, Scope.ALL, LONDON).first()
        assertEquals("THE POINT: written, not refused", listOf("20250411T100000", "FREQ=YEARLY"), listOf(saved.value("DTSTART"), saved.value("RRULE")))
    }

    @Test
    fun `a copy of a series naming days a move cannot carry, moved a day, is refused`() {
        org.junit.Assert.assertThrows("THE POINT: refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            duplicate(advanced(hundred(), 1), Scope.ALL, hundredth, LONDON)
        }
    }

    @Test
    fun `a series naming days a move cannot carry refuses all events, and this and following, and not this event`() {
        val opened = hundred()
        val occurrence = opened.occurrence
        val immovable = org.mochios.calendars.ui.editor.Immovable::class.java
        org.junit.Assert.assertThrows("all events", immovable) { components(advanced(opened, 1), hundredth, Scope.ALL, LONDON) }
        org.junit.Assert.assertThrows("this and following", immovable) {
            org.mochios.calendars.ui.editor.split(hundredth, advanced(opened, 1), occurrence, LONDON)
        }
        assertEquals(
            "THE POINT: this event alone moves, and a move within the day carries",
            listOf("20260411T100000", "FREQ=YEARLY;BYYEARDAY=100"),
            listOf(
                components(advanced(opened, 1), hundredth, Scope.ONE, LONDON).last().value("DTSTART"),
                components(shifted(opened, 3_600).copy(reading = Reading()), hundredth, Scope.ALL, LONDON).first().value("RRULE"),
            ),
        )
    }

    @Test
    fun `all events of a series naming a day of the month moved a day moves it and what it carries`() {
        // The 15th at 10:00 from 15 January 2025, February's excluded, moved
        // to the 16th.
        val tree = bearing("20250115", "FREQ=MONTHLY;BYMONTHDAY=15", listOf(property("EXDATE", "20250215T100000", "TZID", LONDON)))
        val saved = components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: the 16th, February's exclusion a day on",
            listOf("20250116T100000", "FREQ=MONTHLY;BYMONTHDAY=16", listOf("20250216T100000"), emptyList<List<String>>()),
            outcome(saved),
        )
    }

    @Test
    fun `this and following from a date listed at another time of a series naming its hours names the minute its new start does not give`() {
        // Daily at 09:00 and 15:00 from Sunday 20 October 2024, listing 12:30
        // on the 24th, the 25th's 09:00 excluded; cut at that 12:30 and moved
        // to 13:30: 10:00 and 16:00 from a start at 13:30.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Stand-up"),
                    property("DTSTART", "20241020T090000", "TZID", LONDON),
                    property("DURATION", "PT1H"),
                    property("RRULE", "FREQ=DAILY;BYHOUR=9,15"),
                    property("RDATE", "20241024T123000", "TZID", LONDON),
                    property("EXDATE", "20241025T090000", "TZID", LONDON),
                ),
            ),
        )
        assertEquals(
            "THE POINT: the minute named, the exclusion an hour on",
            listOf("20241024T133000", "FREQ=DAILY;BYHOUR=10,16;BYMINUTE=0", listOf("20241025T100000"), emptyList<List<String>>()),
            outcome(onward(tree, "20241024T123000", 3_600)),
        )
    }

    /** The 2nd Tuesday at 09:00 and 17:00 in London from [day], `yyyyMMdd`, with [extra] properties and [others] beside it. */
    private fun tuesdays(day: String, extra: List<EventProperty> = emptyList(), vararg others: EventComponent) = listOf(
        EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "${day}T090000", "TZID", LONDON),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=MONTHLY;BYDAY=2TU;BYHOUR=9,17"),
            ) + extra,
        ),
    ) + others

    @Test
    fun `all events of an ordinal series naming its hours moved off its weekday lands each occurrence at its own time moved`() {
        // From Tuesday 14 January 2025, the 2nd, moved to 10:00 on Wednesday
        // the 15th, the 3rd: February's 17:00 lands at 18:00 on the 19th, its
        // 3rd Wednesday, and March's on the 19th too.
        val tree = tuesdays(
            "20250114",
            listOf(property("EXDATE", "20250311T170000", "TZID", LONDON)),
            aside("20250211T170000", "20250211T173000"),
        )
        val saved = components(shifted(draft(tree[0], LONDON), 90_000).copy(reading = Reading()), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: the 3rd Wednesday at 10:00 and 18:00, February's override and March's exclusion at 18:00 on the 19th",
            listOf(
                "20250115T100000",
                "FREQ=MONTHLY;BYDAY=3WE;BYHOUR=10,18",
                listOf("20250319T180000"),
                listOf(listOf("20250219T180000", "20250219T183000")),
            ),
            outcome(saved),
        )
        // The web client's: from Tuesday 8 October 2024 to 10:00 on Wednesday
        // the 9th, November's 17:00 goes to 18:00 on the 13th.
        val october = tuesdays("20241008")
        val land = org.mochios.calendars.ui.editor.landings(
            october[0],
            components(shifted(draft(october[0], LONDON), 90_000).copy(reading = Reading()), october, Scope.ALL, LONDON).first(),
            Long.MIN_VALUE,
            LONDON,
        )!!
        assertEquals(LocalDate.of(2024, 11, 13).atTime(18, 0), land(LocalDate.of(2024, 11, 12).atTime(17, 0)))
    }

    @Test
    fun `all events saved from an occurrence the write moves to another day goes on at that occurrence`() {
        // The 2nd Tuesday at 10:00 from 14 January 2025; February's, opened,
        // moved to Wednesday the 12th for all events: the series is the 2nd
        // Wednesday from January's, the 8th, so February's is the 12th, where
        // it was put.
        val tree = dated("20250114", "FREQ=MONTHLY;BYDAY=2TU")
        val occurrence = CalendarsMapping.moment(property("DTSTART", "20250211T100000", "TZID", LONDON)) / 1000
        val opened = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val form = advanced(opened, 1)
        val series = components(form, tree, Scope.ALL, LONDON).first()
        assertEquals("sanity", listOf("20250108T100000", "FREQ=MONTHLY;BYDAY=2WE"), listOf(series.value("DTSTART"), series.value("RRULE")))
        val placed = org.mochios.calendars.ui.editor.placing(form, tree[0], series, LONDON)!!
        val twelfth = CalendarsMapping.moment(property("DTSTART", "20250212T100000", "TZID", LONDON)) / 1000
        assertEquals("THE POINT: the 12th", listOf(twelfth, twelfth), listOf(placed.start, placed.occurrence))
        // Mondays from 7 October 2024, the 21st's moved to Tuesday the 22nd:
        // the write puts it where the form does.
        val mondays = dated("20241007", "FREQ=WEEKLY;BYDAY=MO")
        val monday = CalendarsMapping.moment(property("DTSTART", "20241021T100000", "TZID", LONDON)) / 1000
        val plain = draft(mondays[0], LONDON, monday).copy(occurrence = monday, series = begun(mondays))
        assertNull(
            "one the write puts where the form does",
            org.mochios.calendars.ui.editor.placing(advanced(plain, 1), mondays[0], components(advanced(plain, 1), mondays, Scope.ALL, LONDON).first(), LONDON),
        )
    }

    @Test
    fun `a copy of all events of a series naming its hours moved an hour moves its hours`() {
        val copy = duplicate(shifted(draft(hourly[0], LONDON), 3_600).copy(reading = Reading()), Scope.ALL, hourly, LONDON)
        assertEquals("THE POINT: 10:00 and 18:00", "FREQ=DAILY;BYHOUR=10,18", components(copy, emptyList(), Scope.ALL, LONDON).single().value("RRULE"))
    }

    // ---- what all events leaves naming nothing ----

    @Test
    fun `all events moved drops an exclusion and an override that named an occurrence and name none of the series moved`() {
        // Every Monday of March from Monday 3 March 2025, the 31st's excluded
        // and 31 March 2031's moved to 12:00, beside an exclusion and an
        // override of Wednesday the 5th, which the rule never gave. Moved to
        // Tuesday the 4th: the 31st's land on 1 April, which Tuesdays of
        // March never give; the Wednesday's named nothing and stay, a day on.
        val march = bearing(
            "20250303",
            "FREQ=YEARLY;BYMONTH=3;BYDAY=MO",
            listOf(property("EXDATE", "20250331T100000", "TZID", LONDON), property("EXDATE", "20250305T100000", "TZID", LONDON)),
            replacing("20310331T100000", "20310331T120000"),
            replacing("20250305T100000", "20250305T120000"),
        )
        // Every Monday of every other month: 31 March's lands on 1 April,
        // a month the series skips.
        val alternate = bearing(
            "20250303",
            "FREQ=MONTHLY;INTERVAL=2;BYDAY=MO",
            listOf(property("EXDATE", "20250331T100000", "TZID", LONDON)),
            replacing("20250331T100000", "20250331T120000"),
        )
        assertEquals(
            "THE POINT: neither of the 31st's left, the Wednesday's kept a day on",
            listOf(
                listOf("20250304T100000", "FREQ=YEARLY;BYMONTH=3;BYDAY=TU", listOf("20250306T100000"), listOf(listOf("20250306T100000", "20250306T120000"))),
                listOf("20250304T100000", "FREQ=MONTHLY;INTERVAL=2;BYDAY=TU", emptyList<String>(), emptyList<List<String>>()),
            ),
            listOf(march, alternate).map { tree -> outcome(components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON)) },
        )
    }

    // ---- times of day a move carries ----

    @Test
    fun `a daily rule naming anything but its interval, end, week start and times carries no time past midnight`() {
        // 09:00 and 23:00 from Monday 21 October 2024, moved two hours.
        assertEquals(
            "THE POINT: a calendar scale or a month named refuses it; every day, named so, carries it",
            listOf(null, null, "FREQ=DAILY;INTERVAL=1;BYHOUR=1,11"),
            listOf("RSCALE=GREGORIAN;FREQ=DAILY;BYHOUR=9,23", "FREQ=DAILY;BYMONTH=10;BYHOUR=9,23", "FREQ=DAILY;INTERVAL=1;BYHOUR=9,23")
                .map { clocks(it, "20241021T090000", "20241021T090000", "20241021T110000") },
        )
        val scaled = dated("20241021", "RSCALE=GREGORIAN;FREQ=DAILY;BYHOUR=9,23", "090000")
        org.junit.Assert.assertThrows("all events refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            whole(scaled) { shifted(it, 7_200).copy(reading = Reading()) }
        }
    }

    @Test
    fun `a rule repeating more often than daily moves the times of day it names as far as its start`() {
        assertEquals(
            "THE POINT: 09:00 to 11:00 hourly an hour on, and every quarter hour of 09:00 an hour on",
            listOf("FREQ=HOURLY;BYHOUR=10,11,12", "FREQ=MINUTELY;INTERVAL=15;BYHOUR=10"),
            listOf(
                clocks("FREQ=HOURLY;BYHOUR=9,10,11", "20241021T090000", "20241021T090000", "20241021T100000"),
                clocks("FREQ=MINUTELY;INTERVAL=15;BYHOUR=9", "20241021T090000", "20241021T090000", "20241021T100000"),
            ),
        )
        assertEquals(
            "all events writes it so",
            "FREQ=HOURLY;BYHOUR=10,11,12",
            whole(dated("20241021", "FREQ=HOURLY;BYHOUR=9,10,11", "090000")) { shifted(it, 3_600).copy(reading = Reading()) }.value("RRULE"),
        )
    }

    @Test
    fun `a rule repeating more often than daily refuses a move that would have it name a time it leaves unnamed`() {
        // Hourly at 09:00 and 10:00, cut at 09:20, a date it lists, and moved
        // an hour: its minute is its start's, which it never names. Every
        // minute of 09:00 moved half an hour runs into 10:00, which hours and
        // minutes cannot give alone. A daily rule names the minute instead.
        assertEquals(
            "THE POINT: refused, where a daily rule names the minute",
            listOf(null, null, "FREQ=DAILY;BYHOUR=10,11;BYMINUTE=0"),
            listOf(
                clocks("FREQ=HOURLY;BYHOUR=9,10", "20241021T090000", "20241021T092000", "20241021T102000"),
                clocks("FREQ=MINUTELY;BYHOUR=9", "20241021T090000", "20241021T090000", "20241021T093000"),
                clocks("FREQ=DAILY;BYHOUR=9,10", "20241021T090000", "20241021T092000", "20241021T102000"),
            ),
        )
    }

    @Test
    fun `a move that changes the time of day writes every time part the rule names sorted and plain, and one that does not leaves them`() {
        assertEquals(
            "THE POINT: minutes named 00, and 30,0, written 0 and 0,30, though they do not move",
            listOf("FREQ=DAILY;BYHOUR=10,18;BYMINUTE=0", "FREQ=DAILY;BYHOUR=10,18;BYMINUTE=0,30"),
            listOf(
                clocks("FREQ=DAILY;BYHOUR=9,17;BYMINUTE=00", "20241020T090000", "20241020T090000", "20241020T100000"),
                clocks("FREQ=DAILY;BYHOUR=17,9;BYMINUTE=30,0", "20241020T090000", "20241020T090000", "20241020T100000"),
            ),
        )
        val unsorted = dated("20241020", "FREQ=DAILY;BYHOUR=17,9;BYMINUTE=30,0", "090000")
        assertEquals(
            "a title saved, and a move of whole days, leave them as written",
            listOf("FREQ=DAILY;BYHOUR=17,9;BYMINUTE=30,0", "FREQ=DAILY;BYHOUR=17,9;BYMINUTE=30,0"),
            listOf(
                whole(unsorted) { it.copy(title = "Stand-up, renamed") }.value("RRULE"),
                whole(unsorted) { advanced(it, 1) }.value("RRULE"),
            ),
        )
    }

    // ---- rules no move can be read from ----

    @Test
    fun `a move of a series whose rule is malformed is refused, and a title saved writes it as it is`() {
        val rules = listOf(
            "FREQ=WEEKLY;BYDAY=MO,",
            "FREQ=DAILY;BYHOUR=9,",
            "FREQ=WEEKLY;BYMONTH=X;BYDAY=MO",
            "BYDAY=MO",
            "FREQ=DAILY;BYHOUR=24",
            "FREQ=WEEKLY;BYDAY=XX",
            "FREQ=WEEKLY;INTERVAL=0;BYDAY=MO",
            "FREQ=MONTHLY;BYMONTHDAY=32",
        )
        assertEquals(
            "THE POINT: each refused",
            rules.map { true },
            rules.map { rule -> runCatching { whole(dated("20241021", rule)) { advanced(it, 1) } }.exceptionOrNull() is org.mochios.calendars.ui.editor.Immovable },
        )
        assertEquals("written as it is", "FREQ=WEEKLY;BYDAY=MO,", whole(dated("20241021", "FREQ=WEEKLY;BYDAY=MO,")) { it.copy(title = "Stand-up, renamed") }.value("RRULE"))
    }

    @Test
    fun `a copy of all events of a series whose rule is malformed, moved a day, is refused`() {
        val tree = dated("20241021", "FREQ=WEEKLY;BYDAY=MO,")
        org.junit.Assert.assertThrows("THE POINT: refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            duplicate(advanced(draft(tree[0], LONDON), 1), Scope.ALL, tree, LONDON)
        }
    }

    // ---- weekdays the settings show ----

    @Test
    fun `all events of an ordinal series set to weekly on its weekday, moved a day, turns that weekday`() {
        // The 2nd Tuesday from 8 October 2024, set to weekly in the settings
        // with Tuesday still on, moved to Wednesday the 9th; and the same
        // from November's, the 12th, for it and those after it.
        val tree = dated("20241008", "FREQ=MONTHLY;BYDAY=2TU")
        val weekly = { form: EventForm -> advanced(form, 1).copy(recurrence = form.recurrence.copy(frequency = Frequency.WEEKLY, rule = null, expressible = true)) }
        val november = london("20241112T100000")
        val opened = draft(tree[0], LONDON, november).copy(occurrence = november, series = begun(tree))
        val (_, after) = org.mochios.calendars.ui.editor.split(tree, weekly(opened), november, LONDON)!!
        assertEquals(
            "THE POINT: Wednesdays from the 9th, and from the 13th",
            listOf("20241009T100000", "FREQ=WEEKLY;BYDAY=WE", "20241113T100000", "FREQ=WEEKLY;BYDAY=WE"),
            listOf(whole(tree, weekly).value("DTSTART"), whole(tree, weekly).value("RRULE"), after[0].value("DTSTART"), after[0].value("RRULE")),
        )
    }

    @Test
    fun `a copy of all events of an ordinal series set to weekly on its weekday, moved a day, turns that weekday`() {
        val tree = dated("20241008", "FREQ=MONTHLY;BYDAY=2TU")
        val form = advanced(draft(tree[0], LONDON), 1).let { it.copy(recurrence = it.recurrence.copy(frequency = Frequency.WEEKLY, rule = null, expressible = true)) }
        assertEquals("THE POINT: Wednesdays", "FREQ=WEEKLY;BYDAY=WE", duplicate(form, Scope.ALL, tree, LONDON).recurrence.rule(LONDON))
    }

    // ---- a day of the month moved ----

    @Test
    fun `a monthly or yearly rule's day of the month moves as far as its start's day of the month`() {
        assertEquals(
            "THE POINT: April's 15th and 16th, the 15th of each month moved a month, and to the 16th",
            listOf("FREQ=YEARLY;BYMONTH=4;BYMONTHDAY=15", "FREQ=YEARLY;BYMONTH=4;BYMONTHDAY=16", "FREQ=MONTHLY;BYMONTHDAY=15", "FREQ=MONTHLY;BYMONTHDAY=16"),
            listOf(
                rolled("FREQ=YEARLY;BYMONTH=3;BYMONTHDAY=15", "2025-03-15", "2025-04-15"),
                rolled("FREQ=YEARLY;BYMONTH=3;BYMONTHDAY=15", "2025-03-15", "2025-04-16"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=15", "2025-01-15", "2025-02-15"),
                rolled("FREQ=MONTHLY;BYMONTHDAY=15", "2025-01-15", "2025-02-16"),
            ),
        )
    }

    @Test
    fun `all events of a series on one day a month moved into another month carries each date to its month as far on`() {
        // The 15th from 15 January 2025, February's excluded, moved to 16
        // February: the 16th of each month, so February's exclusion is 16
        // March's, not 19 March, 32 days on; and monthly on its start's day
        // the same.
        val named = bearing("20250115", "FREQ=MONTHLY;BYMONTHDAY=15", listOf(property("EXDATE", "20250215T100000", "TZID", LONDON)))
        val plain = bearing("20250115", "FREQ=MONTHLY", listOf(property("EXDATE", "20250215T100000", "TZID", LONDON)))
        // The last day from 31 January moved to 27 February, the day before
        // February's last: February's last is the day before March's, the 30th.
        val last = bearing("20250131", "FREQ=MONTHLY;BYMONTHDAY=-1", listOf(property("EXDATE", "20250228T100000", "TZID", LONDON)))
        // Monthly from 30 January moved to the 31st: March's exclusion is the
        // 31st's, and April's override lands on no 31 April, and goes.
        val thirtieth = bearing(
            "20250130",
            "FREQ=MONTHLY",
            listOf(property("EXDATE", "20250330T100000", "TZID", LONDON)),
            replacing("20250430T100000", "20250430T120000"),
        )
        assertEquals(
            "THE POINT: 16 March, 30 March, and the 31st's, April's gone",
            listOf(
                listOf("20250216T100000", "FREQ=MONTHLY;BYMONTHDAY=16", listOf("20250316T100000"), emptyList<List<String>>()),
                listOf("20250216T100000", "FREQ=MONTHLY", listOf("20250316T100000"), emptyList<List<String>>()),
                listOf("20250227T100000", "FREQ=MONTHLY;BYMONTHDAY=-2", listOf("20250330T100000"), emptyList<List<String>>()),
                listOf("20250131T100000", "FREQ=MONTHLY", listOf("20250331T100000"), emptyList<List<String>>()),
            ),
            listOf(named to 32L, plain to 32L, last to 27L, thirtieth to 1L).map { (tree, days) ->
                outcome(components(advanced(draft(tree[0], LONDON), days), tree, Scope.ALL, LONDON))
            },
        )
        val series = components(advanced(draft(named[0], LONDON), 32), named, Scope.ALL, LONDON).first()
        val land = org.mochios.calendars.ui.editor.landings(named[0], series, Long.MIN_VALUE, LONDON)!!
        assertEquals("drawn so", LocalDate.of(2025, 3, 16).atTime(10, 0), land(LocalDate.of(2025, 2, 15).atTime(10, 0)))
    }

    @Test
    fun `all events of a series on one day a month saved with a rule the settings wrote of the same meaning carries its dates to their months`() {
        // Monthly on the 15th from 15 January 2025, February's excluded, set
        // to end after twelve and moved to 16 February: the rule means what
        // the turned one does but for its end, so the exclusion is 16 March's,
        // and drawn so.
        val tree = bearing("20250115", "FREQ=MONTHLY", listOf(property("EXDATE", "20250215T100000", "TZID", LONDON)))
        val form = advanced(draft(tree[0], LONDON), 32).let { it.copy(recurrence = it.recurrence.copy(ending = org.mochios.calendars.ui.editor.Ending.COUNT, count = 12, rule = null)) }
        val saved = components(form, tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: carried to 16 March",
            listOf("20250216T100000", "FREQ=MONTHLY;COUNT=12", listOf("20250316T100000"), emptyList<List<String>>()),
            outcome(saved),
        )
        val land = org.mochios.calendars.ui.editor.landings(tree[0], saved.first(), Long.MIN_VALUE, LONDON)
        assertEquals("drawn so", LocalDate.of(2025, 3, 16).atTime(10, 0), land?.invoke(LocalDate.of(2025, 2, 15).atTime(10, 0)))
    }

    @Test
    fun `all events of a series on one day a month saved with a rule the settings wrote of another meaning carries its dates as far as its start`() {
        // As above, set to every third month: April's exclusion moves 32 days,
        // to 17 May, which the new series does not give, so it goes; carried
        // to its month it would be 16 May, which the series gives.
        val tree = bearing("20250115", "FREQ=MONTHLY", listOf(property("EXDATE", "20250415T100000", "TZID", LONDON)))
        val form = advanced(draft(tree[0], LONDON), 32).let { it.copy(recurrence = it.recurrence.copy(interval = 3, rule = null)) }
        assertEquals(
            "THE POINT: not carried to 16 May",
            listOf("20250216T100000", "FREQ=MONTHLY;INTERVAL=3", emptyList<String>(), emptyList<List<String>>()),
            outcome(components(form, tree, Scope.ALL, LONDON)),
        )
    }

    @Test
    fun `all events of an ordinal series whose end the editor writes in another form takes its dates to the turned rule's days`() {
        // The 2nd Tuesday from 14 January 2025 until 31 December written as a
        // date, February's excluded and March's moved to 15:00; and all day,
        // until a time. Moved to Wednesday: the end is rewritten, the rule
        // means the turned one still.
        val timed = bearing(
            "20250114",
            "FREQ=MONTHLY;BYDAY=2TU;UNTIL=20251231",
            listOf(property("EXDATE", "20250211T100000", "TZID", LONDON)),
            replacing("20250311T100000", "20250311T150000"),
        )
        val whole = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Away"),
                    property("DTSTART", "20250114", "VALUE", "DATE"),
                    property("DTEND", "20250115", "VALUE", "DATE"),
                    property("RRULE", "FREQ=MONTHLY;BYDAY=2TU;UNTIL=20251231T235959Z"),
                    property("EXDATE", "20250211", "VALUE", "DATE"),
                ),
            ),
        )
        val ruled = { tree: List<EventComponent> ->
            outcome(components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON)).let { listOf(it[1].toString().substringBefore(";UNTIL")) + it.drop(2) }
        }
        assertEquals(
            "THE POINT: February's exclusion on the 19th, March's override on the 19th, not dropped",
            listOf(
                listOf("FREQ=MONTHLY;BYDAY=3WE", listOf("20250219T100000"), listOf(listOf("20250319T100000", "20250319T150000"))),
                listOf("FREQ=MONTHLY;BYDAY=3WE", listOf("20250219"), emptyList<List<String>>()),
            ),
            listOf(ruled(timed), ruled(whole)),
        )
    }

    // ---- a month named ----

    @Test
    fun `this and following of every day of one month cut at its last and moved into the next is refused`() {
        // Every day of December from 1 December 2026, cut at the 31st and
        // moved to 1 January 2027: BYMONTH=1 would give every day of January.
        val tree = dated("20261201", "FREQ=DAILY;BYMONTH=12")
        val occurrence = london("20261231T100000")
        val form = advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), 1)
        org.junit.Assert.assertThrows("THE POINT: refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            org.mochios.calendars.ui.editor.split(tree, form, occurrence, LONDON)
        }
    }

    // ---- where the editor goes on ----

    @Test
    fun `all events saved from an override at another time goes on at the occurrence the write puts it at`() {
        // The 2nd Tuesday at 10:00 from 14 January 2025; February's, the
        // 11th, moved to 14:00. Opened on that override and moved to
        // Wednesday the 12th: the series is the 2nd Wednesday at 14:00 from
        // January's, the 8th, so February's is the 12th at 14:00. A title
        // saved next leaves the series there.
        val tree = dated("20250114", "FREQ=MONTHLY;BYDAY=2TU") + replacing("20250211T100000", "20250211T140000")
        val occurrence = london("20250211T100000")
        val own = draft(tree[1], LONDON)
        val opened = draft(tree[0], LONDON, occurrence).copy(start = own.start, finish = own.finish, reading = own.reading, occurrence = occurrence, series = begun(tree))
        val form = advanced(opened, 1)
        val head = components(form, tree, Scope.ALL, LONDON).first()
        assertEquals("sanity", listOf("20250108T140000", "FREQ=MONTHLY;BYDAY=2WE"), listOf(head.value("DTSTART"), head.value("RRULE")))
        val placed = org.mochios.calendars.ui.editor.placing(form, tree[0], head, LONDON)!!
        val twelfth = london("20250212T140000")
        val again = components(placed.copy(title = "Stand-up, renamed", series = london("20250108T140000")), listOf(head), Scope.ALL, LONDON).first()
        assertEquals(
            "THE POINT: on the 12th at 14:00, not 18:00, and the series left at 14:00",
            listOf(twelfth, twelfth, "20250108T140000"),
            listOf(placed.start, placed.occurrence, again.value("DTSTART")),
        )
    }

    @Test
    fun `all events of a monthly or yearly series saved from a later occurrence moved into another month moves the series by months`() {
        // Monthly from 15 January 2025, April's excluded; February's moved to
        // 16 March: the series is the 16th from 16 February, not the 13th
        // from 13 February, 29 days on, and the editor goes on at 16 March.
        val plain = bearing("20250115", "FREQ=MONTHLY", listOf(property("EXDATE", "20250415T100000", "TZID", LONDON)))
        // The 4th Tuesday from 22 October 2024, November's, the 26th, moved a
        // week on to 3 December, the 1st: the 1st Tuesday from November's,
        // the 5th, not the 5th from 29 October.
        val ordinal = dated("20241022", "FREQ=MONTHLY;BYDAY=4TU")
        // The 2nd Tuesday from 14 January 2025, September's, the 9th, moved
        // to Wednesday the 10th, the 2nd: the 2nd Wednesday from the 8th.
        val second = dated("20250114", "FREQ=MONTHLY;BYDAY=2TU")
        val saved = { tree: List<EventComponent>, at: String, days: Long ->
            val occurrence = london(at)
            val opened = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
            val form = advanced(opened, days)
            val written = components(form, tree, Scope.ALL, LONDON)
            val placed = org.mochios.calendars.ui.editor.placing(form, tree[0], written.first(), LONDON)
            outcome(written).take(3) + listOf(placed?.start)
        }
        assertEquals(
            "THE POINT: by months, and on where it was put",
            listOf(
                listOf("20250216T100000", "FREQ=MONTHLY", listOf("20250516T100000"), london("20250316T100000")),
                listOf("20241105T100000", "FREQ=MONTHLY;BYDAY=1TU", emptyList<String>(), london("20241203T100000")),
                listOf("20250108T100000", "FREQ=MONTHLY;BYDAY=2WE", emptyList<String>(), london("20250910T100000")),
            ),
            listOf(saved(plain, "20250215T100000", 29), saved(ordinal, "20241126T100000", 7), saved(second, "20250909T100000", 1)),
        )
    }

    /**
     * What all events of [tree] writes once its occurrence at [at] moves
     * [days] on: its start, rule and exclusions, and where the editor goes on.
     */
    private fun monthly(tree: List<EventComponent>, at: String, days: Long): List<Any?> {
        val occurrence = london(at)
        val opened = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val form = advanced(opened, days)
        val written = components(form, tree, Scope.ALL, LONDON)
        return outcome(written).take(3) + listOf(org.mochios.calendars.ui.editor.placing(form, tree[0], written.first(), LONDON)?.start)
    }

    @Test
    fun `all events of a monthly series moved by months onto a day its start's month lacks starts in the first month that has it`() {
        // Monthly from 31 January 2025, May's excluded, March's moved to 30
        // April: February has no 30th, so the series is the 30th from 30
        // March, May's exclusion goes a month on, to 30 June, as March's
        // occurrence did, and the editor goes on at 30 April.
        assertEquals(
            "THE POINT: from 30 March, its occurrences as many months on as the one moved",
            listOf("20250330T100000", "FREQ=MONTHLY", listOf("20250630T100000"), london("20250430T100000")),
            monthly(bearing("20250131", "FREQ=MONTHLY", listOf(property("EXDATE", "20250531T100000", "TZID", LONDON))), "20250331T100000", 30),
        )
    }

    @Test
    fun `all events of a series every other month moved by months onto a day its start's month lacks starts in its next month that has it`() {
        // Every other month from 31 January 2025, March's moved to 30 April.
        assertEquals(
            "THE POINT: from 30 April, not 30 March, which it does not repeat in",
            listOf("20250430T100000", "FREQ=MONTHLY;INTERVAL=2", emptyList<String>(), london("20250430T100000")),
            monthly(dated("20250131", "FREQ=MONTHLY;INTERVAL=2"), "20250331T100000", 30),
        )
    }

    @Test
    fun `all events of an ordinal series moved by months onto a weekday its start's month lacks starts in the first month that has it`() {
        // The 2nd Tuesday from 14 January 2025, September's, the 9th, moved to
        // the 30th, the 5th: January to March have four, so the 5th Tuesday
        // from 29 April, and the editor goes on at 30 September.
        assertEquals(
            "THE POINT: from 29 April, and on at 30 September",
            listOf("20250429T100000", "FREQ=MONTHLY;BYDAY=5TU", emptyList<String>(), london("20250930T100000")),
            monthly(dated("20250114", "FREQ=MONTHLY;BYDAY=2TU"), "20250909T100000", 21),
        )
    }

    // ---- a date excluded ----

    @Test
    fun `all events of a timed series moved a day takes a date it excludes a day on, across a clock change`() {
        // Daily at 10:00 in New York from 1 March 2024, excluding the dates 10
        // March, when its clocks go forward, and 5 March; moved a day.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Stand-up"),
                    property("DTSTART", "20240301T100000", "TZID", NEW_YORK),
                    property("DURATION", "PT1H"),
                    property("RRULE", "FREQ=DAILY"),
                    property("EXDATE", "20240310", "VALUE", "DATE"),
                    property("EXDATE", "20240305", "VALUE", "DATE"),
                ),
            ),
        )
        val saved = components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON).first()
        assertEquals("THE POINT: the 11th and the 6th, not the 10th again", listOf("20240311", "20240306"), saved.all("EXDATE").map { it.value })
    }

    /** [dated] at [time], with [extra] properties on its master. */
    private fun timed(day: String, rule: String, time: String, vararg extra: EventProperty) =
        dated(day, rule, time).let { listOf(it[0].copy(properties = it[0].properties + extra)) }

    // ---- several days of the month ----

    @Test
    fun `all events of a series on several days of the month moved into another month carries each date to its month's`() {
        // The 10th and 20th at 10:00 from 10 January 2025, 20 February's
        // excluded and 20 March's moved to 12:00; moved to 10, and to 11,
        // February.
        val tree = bearing(
            "20250110",
            "FREQ=MONTHLY;BYMONTHDAY=10,20",
            listOf(property("EXDATE", "20250220T100000", "TZID", LONDON)),
            replacing("20250320T100000", "20250320T120000"),
        )
        assertEquals(
            "THE POINT: each a month on, on its day moved as far as the start's",
            listOf(
                listOf("20250210T100000", "FREQ=MONTHLY;BYMONTHDAY=10,20", listOf("20250320T100000"), listOf(listOf("20250420T100000", "20250420T120000"))),
                listOf("20250211T100000", "FREQ=MONTHLY;BYMONTHDAY=11,21", listOf("20250321T100000"), listOf(listOf("20250421T100000", "20250421T120000"))),
            ),
            listOf(31L, 32L).map { days -> outcome(components(advanced(draft(tree[0], LONDON), days), tree, Scope.ALL, LONDON)) },
        )
    }

    @Test
    fun `a rule naming weekdays beside days of the month refuses a move into another month`() {
        // Friday the 13th from 13 September 2024, moved to 13 December, and
        // to Saturday the 14th.
        assertEquals(
            "THE POINT: refused into another month, moved within one",
            listOf(null, "FREQ=MONTHLY;BYDAY=SA;BYMONTHDAY=14"),
            listOf(
                rolled("FREQ=MONTHLY;BYDAY=FR;BYMONTHDAY=13", "2024-09-13", "2024-12-13"),
                rolled("FREQ=MONTHLY;BYDAY=FR;BYMONTHDAY=13", "2024-09-13", "2024-09-14"),
            ),
        )
    }

    // ---- the week start, moved back ----

    @Test
    fun `weekdays moved back keep the week start while none leaves its week, and turn it where one does`() {
        assertEquals(
            "THE POINT: Wednesday and Thursday a day back in one week still; Monday a day back out of it; Tuesday three days back past Sunday",
            listOf("FREQ=WEEKLY;INTERVAL=2;BYDAY=TU,WE", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU;WKST=SU", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SA;WKST=TH"),
            listOf(
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=WE,TH", "2026-01-07", "2026-01-06"),
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO", "2026-01-05", "2026-01-04"),
                rolled("FREQ=WEEKLY;INTERVAL=2;BYDAY=TU;WKST=SU", "2024-10-22", "2024-10-19"),
            ),
        )
    }

    // ---- dates a rule does not give ----

    @Test
    fun `all events of a monthly series moves the dates its rule does not give as far as its start, and drops no listed date`() {
        // Monthly from 15 January 2026, listing 3 February and 30 March,
        // moved to 16 February: each 32 days on, though carried to its month
        // 30 March would be 31 April.
        val listing = bearing("20260115", "FREQ=MONTHLY", listOf(property("RDATE", "20260203T100000,20260330T100000", "TZID", LONDON)))
        // The 15th from 15 January 2025, listing 20 February, excluding 21
        // February, which it never gave, and 15 March, and 20 May's moved to
        // 12:00, which it never gave either; moved to 16 February.
        val mixed = bearing(
            "20250115",
            "FREQ=MONTHLY;BYMONTHDAY=15",
            listOf(
                property("RDATE", "20250220T100000", "TZID", LONDON),
                property("EXDATE", "20250221T100000", "TZID", LONDON),
                property("EXDATE", "20250315T100000", "TZID", LONDON),
            ),
            replacing("20250520T100000", "20250520T120000"),
        )
        // The 15th listing 30 January, moved to 15 February; and listing
        // 23:30 on 20 February, moved to 11:00 on the 16th.
        val thirtieth = bearing("20250115", "FREQ=MONTHLY;BYMONTHDAY=15", listOf(property("RDATE", "20250130T100000", "TZID", LONDON)))
        val late = bearing("20250115", "FREQ=MONTHLY;BYMONTHDAY=15", listOf(property("RDATE", "20250220T233000", "TZID", LONDON)))
        // Monthly from 30 January listing 30 April, which it gives too, moved
        // to the 31st: April has no 31st, and the listed date stays, a day on.
        val april = bearing("20250130", "FREQ=MONTHLY", listOf(property("RDATE", "20250430T100000", "TZID", LONDON)))
        val listed = { tree: List<EventComponent>, form: EventForm ->
            components(form, tree, Scope.ALL, LONDON).let { written -> listOf(written[0].all("RDATE").flatMap { it.value.split(",") }) + outcome(written).drop(2) }
        }
        assertEquals(
            "THE POINT: as far on as the start, none dropped",
            listOf(
                listOf(listOf("20260307T100000", "20260501T100000"), emptyList<String>(), emptyList<List<String>>()),
                listOf(listOf("20250324T100000"), listOf("20250325T100000", "20250416T100000"), listOf(listOf("20250621T100000", "20250621T120000"))),
                listOf(listOf("20250302T100000"), emptyList<String>(), emptyList<List<String>>()),
                listOf(listOf("20250325T003000"), emptyList<String>(), emptyList<List<String>>()),
                listOf(listOf("20250501T100000"), emptyList<String>(), emptyList<List<String>>()),
            ),
            listOf(
                listed(listing, advanced(draft(listing[0], LONDON), 32)),
                listed(mixed, advanced(draft(mixed[0], LONDON), 32)),
                listed(thirtieth, advanced(draft(thirtieth[0], LONDON), 31)),
                listed(late, shifted(advanced(draft(late[0], LONDON), 32), 3_600).copy(reading = Reading())),
                listed(april, advanced(draft(april[0], LONDON), 1)),
            ),
        )
    }

    // ---- a rule more often than daily, every so many steps ----

    @Test
    fun `a rule more often than daily every so many steps refuses a move that carries some of its times onto another step`() {
        // Every other hour at :15 and :50 from 09:15, moved twenty minutes:
        // the :50s carry into hours the rule does not give. Every other hour
        // on the hour and half hour moved 45 minutes, and every third hour at
        // :15 and :45 moved half an hour, alike. Moved a whole hour, on the
        // hour and half hour every other hour stays on its steps.
        assertEquals(
            "THE POINT: refused",
            listOf(null, null, null, "FREQ=HOURLY;INTERVAL=2;BYMINUTE=0,30"),
            listOf(
                clocks("FREQ=HOURLY;INTERVAL=2;BYMINUTE=15,50", "20240902T091500", "20240902T091500", "20240902T093500"),
                clocks("FREQ=HOURLY;INTERVAL=2;BYMINUTE=0,30", "20241021T090000", "20241021T090000", "20241021T094500"),
                clocks("FREQ=HOURLY;INTERVAL=3;BYMINUTE=15,45", "20241021T091500", "20241021T091500", "20241021T094500"),
                clocks("FREQ=HOURLY;INTERVAL=2;BYMINUTE=0,30", "20241021T090000", "20241021T090000", "20241021T100000"),
            ),
        )
        org.junit.Assert.assertThrows("all events refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            whole(dated("20240902", "FREQ=HOURLY;INTERVAL=2;BYMINUTE=15,50", "091500")) { shifted(it, 1_200).copy(reading = Reading()) }
        }
    }

    // ---- the preview of a cut whose count is counted again ----

    @Test
    fun `this and following of an ordinal series whose count the cut counts again draws where the write puts it`() {
        // The 2nd Tuesday from 14 January 2025, twelve times, listing Tuesday
        // 7 October; cut at March's, the 11th, and moved to the 12th, the 2nd
        // Wednesday: the listed date lands on a day the new rule gives, so
        // the count goes up one.
        val tree = bearing("20250114", "FREQ=MONTHLY;BYDAY=2TU;COUNT=12", listOf(property("RDATE", "20251007T100000", "TZID", LONDON)))
        val occurrence = london("20250311T100000")
        val form = advanced(org.mochios.calendars.ui.editor.drafted(tree[0], occurrence, LONDON), 1)
        val series = org.mochios.calendars.ui.editor.split(tree, form, occurrence, LONDON)!!.second.first()
        assertEquals("sanity: the 2nd Wednesday, counted again", "FREQ=MONTHLY;BYDAY=2WE;COUNT=13", series.value("RRULE"))
        val lands = org.mochios.calendars.ui.editor.landings(tree[0], series, occurrence, LONDON)
        assertEquals(
            "THE POINT: October's 2nd Tuesday, the 14th, on its 2nd Wednesday, the 8th",
            LocalDate.of(2025, 10, 8).atTime(10, 0),
            lands?.invoke(LocalDate.of(2025, 10, 14).atTime(10, 0)),
        )
    }

    // ---- malformed, as the web client reads it ----

    @Test
    fun `a rule the web client reads as malformed is malformed, and one it reads is not`() {
        val malformed = listOf(
            "FREQ=DAILY;COUNT=0",
            "FREQ=MONTHLY;BYDAY=0MO",
            "FREQ=MONTHLY;BYDAY=54MO",
            "FREQ=DAILY;BYHOUR=+9",
            "FREQ=DAILY;X-PART",
            "FREQ=WEEKLY;BYDAY=MO;X",
            "FREQ=WEEKLY;=MO;BYDAY=MO",
            "FREQ=DAILY;BYHOUR=9, 17",
            "FREQ=WEEKLY;BYDAY=MO, WE",
            "FREQ=WEEKLY;INTERVAL=+2;BYDAY=MO",
            "FREQ=FOO;BYDAY=MO",
            "FREQ=WEEKLY;BYDAY=MO;COUNT=",
            "FREQ=DAILY;BYMONTH=-3",
        )
        val readable = listOf("FREQ=DAILY;BYHOUR=9,23;", "FREQ=MONTHLY;BYMONTHDAY=-1", "FREQ=MONTHLY;BYDAY=-1FR", "FREQ=YEARLY;BYDAY=53MO", "FREQ=WEEKLY;BYDAY=MO;X-NAME=1")
        assertEquals(
            "THE POINT: each read as the web client reads it",
            malformed.map { true } + readable.map { false },
            (malformed + readable).map { org.mochios.calendars.ui.editor.malformed(it) },
        )
        assertEquals(
            "a move of one refused",
            true,
            runCatching { whole(dated("20241021", "FREQ=WEEKLY;BYDAY=MO;X")) { advanced(it, 1) } }.exceptionOrNull() is org.mochios.calendars.ui.editor.Immovable,
        )
    }

    // ---- a cut at a listed date naming the minute ----

    @Test
    fun `this and following from a date listed at another minute names the minute, though the move keeps the time of day`() {
        // Daily at 09:00 from 20 October 2024, listing 09:30 on the 24th, cut
        // there with its title changed, moved a day, and moved an hour; and
        // at 17:00 and 09:00 written the other way round.
        val listing = { rule: String -> timed("20241020", rule, "090000", property("RDATE", "20241024T093000", "TZID", LONDON)) }
        assertEquals(
            "THE POINT: the minute named, the hours sorted",
            listOf("FREQ=DAILY;BYHOUR=9;BYMINUTE=0", "FREQ=DAILY;BYHOUR=9;BYMINUTE=0", "FREQ=DAILY;BYHOUR=10;BYMINUTE=0", "FREQ=DAILY;BYHOUR=9,17;BYMINUTE=0"),
            listOf(
                onward(listing("FREQ=DAILY;BYHOUR=9"), "20241024T093000", 0),
                onward(listing("FREQ=DAILY;BYHOUR=9"), "20241024T093000", 86_400),
                onward(listing("FREQ=DAILY;BYHOUR=9"), "20241024T093000", 3_600),
                onward(listing("FREQ=DAILY;BYHOUR=17,9"), "20241024T093000", 0),
            ).map { it[0].value("RRULE") },
        )
    }

    // ---- a save that does not move ----

    @Test
    fun `a save or copy that does not move a series writes a rule that does not read as it was read`() {
        val unread = dated("20241021", "FREQ=DAILY;BYHOUR=x", "090000")
        val trailing = dated("20241021", "FREQ=DAILY;BYHOUR=9,", "090000")
        assertEquals(
            "THE POINT: as read, not refused",
            listOf("FREQ=DAILY;BYHOUR=x", "FREQ=DAILY;BYHOUR=x", "FREQ=DAILY;BYHOUR=9,"),
            listOf(
                whole(unread) { it.copy(title = "Stand-up, renamed") }.value("RRULE"),
                duplicate(draft(unread[0], LONDON), Scope.ALL, unread, LONDON).recurrence.rule(LONDON),
                whole(trailing) { it.copy(title = "Stand-up, renamed") }.value("RRULE"),
            ),
        )
        org.junit.Assert.assertThrows("a move of it refused", org.mochios.calendars.ui.editor.Immovable::class.java) {
            whole(unread) { shifted(it, 3_600).copy(reading = Reading()) }
        }
    }

    // ---- a cut between a sub-daily rule's steps ----

    @Test
    fun `this and following of a rule more often than daily at a date listed between its steps is refused`() {
        // Hourly from 09:00 on 21 October 2024, listing 11:30 and excluding
        // 14:00, cut at 11:30 and moved an hour; and every other hour listing
        // 10:30. The new series' steps cannot hold both the listed date and
        // the rule's own. Cut at 12:00, one of its steps, it moves.
        val hourly = { rule: String, listed: String ->
            timed("20241021", rule, "090000", property("RDATE", listed, "TZID", LONDON), property("EXDATE", "20241021T140000", "TZID", LONDON))
        }
        val immovable = org.mochios.calendars.ui.editor.Immovable::class.java
        org.junit.Assert.assertThrows("THE POINT: refused", immovable) {
            onward(hourly("FREQ=HOURLY;UNTIL=20241022T120000Z", "20241021T113000"), "20241021T113000", 3_600)
        }
        org.junit.Assert.assertThrows("every other hour, refused", immovable) {
            onward(hourly("FREQ=HOURLY;INTERVAL=2;COUNT=20", "20241021T103000"), "20241021T103000", 3_600)
        }
        assertEquals(
            "on a step it moves",
            "20241021T130000",
            onward(hourly("FREQ=HOURLY;UNTIL=20241022T120000Z", "20241021T113000"), "20241021T120000", 3_600)[0].value("DTSTART"),
        )
    }

    // ---- exclusions a rule naming its times does not give ----

    @Test
    fun `this and following of a rule naming its times drops an exclusion at a time it never gave`() {
        // Daily at 09:00 and 17:00 from 20 October 2024, excluding 12:00 on
        // the 25th, which it never gave, and 17:00 on the 26th; cut at the
        // 23rd's 09:00 and moved an hour.
        val tree = timed(
            "20241020",
            "FREQ=DAILY;BYHOUR=9,17",
            "090000",
            property("EXDATE", "20241025T120000", "TZID", LONDON),
            property("EXDATE", "20241026T170000", "TZID", LONDON),
        )
        assertEquals(
            "THE POINT: 18:00 on the 26th alone",
            listOf("20241026T180000"),
            onward(tree, "20241023T090000", 3_600)[0].all("EXDATE").flatMap { it.value.split(",") },
        )
    }

    // ---- a series made all day, or timed ----

    @Test
    fun `all events of a series made all day writes the dates it carries as dates`() {
        // The 15th at 10:00 from 15 January 2025, ending after ten, or at the
        // end of the year, March's excluded; made all day on 16 February.
        val allday = { form: EventForm ->
            val day = LocalDate.of(2025, 2, 16).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            form.copy(allday = true, start = day, finish = day + 86_400, reading = Reading())
        }
        val excluded = listOf(property("EXDATE", "20250315T100000", "TZID", LONDON))
        assertEquals(
            "THE POINT: 16 April as a date",
            listOf(listOf(property("EXDATE", "20250416", "VALUE", "DATE")), listOf(property("EXDATE", "20250416", "VALUE", "DATE"))),
            listOf("FREQ=MONTHLY;BYMONTHDAY=15;COUNT=10", "FREQ=MONTHLY;BYMONTHDAY=15;UNTIL=20251231T235959Z").map { rule ->
                whole(bearing("20250115", rule, excluded), allday).all("EXDATE")
            },
        )
    }

    @Test
    fun `all events of an all-day series made timed lands at the time set and keeps its exclusions and overrides`() {
        // Daily from 5 January 2026, the 10th excluded and the 12th's moved
        // to the 13th; made 09:00 to 10:00 in London.
        val tree = listOf(
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Away"),
                    property("DTSTART", "20260105", "VALUE", "DATE"),
                    property("DTEND", "20260106", "VALUE", "DATE"),
                    property("RRULE", "FREQ=DAILY;COUNT=10"),
                    property("EXDATE", "20260110", "VALUE", "DATE"),
                    property("RDATE", "20260120", "VALUE", "DATE"),
                ),
            ),
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Away, moved"),
                    property("RECURRENCE-ID", "20260112", "VALUE", "DATE"),
                    property("DTSTART", "20260113", "VALUE", "DATE"),
                    property("DTEND", "20260114", "VALUE", "DATE"),
                ),
            ),
        )
        val nine = london("20260105T090000")
        val form = draft(tree[0], LONDON).copy(allday = false, start = nine, finish = nine + 3_600, reading = Reading(), zone = Zone(LONDON, LONDON))
        val saved = components(form, tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: from 09:00, the 10th's 09:00 excluded, the 20th's 09:00 listed, the override of the 12th's 09:00",
            listOf(
                property("DTSTART", "20260105T090000", "TZID", LONDON),
                listOf(property("EXDATE", "20260110T090000", "TZID", LONDON)),
                listOf(property("RDATE", "20260120T090000", "TZID", LONDON)),
                listOf(property("RECURRENCE-ID", "20260112T090000", "TZID", LONDON)),
            ),
            listOf(saved[0].property("DTSTART"), saved[0].all("EXDATE"), saved[0].all("RDATE"), saved.drop(1).map { it.property("RECURRENCE-ID") }),
        )
    }

    // ---- seconds ----

    @Test
    fun `a series at seconds past the minute moved an hour keeps the seconds of the dates it carries`() {
        // Daily at 09:00:30 from 20 October 2024, the 22nd's excluded; moved an
        // hour, for all events and for those from the 21st.
        val tree = timed("20241020", "FREQ=DAILY", "090030", property("EXDATE", "20241022T090030", "TZID", LONDON))
        assertEquals(
            "THE POINT: 10:00:30",
            listOf(listOf("20241022T100030"), listOf("20241022T100030")),
            listOf(
                whole(tree) { shifted(it, 3_600).copy(reading = Reading()) }.all("EXDATE").map { it.value },
                onward(tree, "20241021T090030", 3_600)[0].all("EXDATE").map { it.value },
            ),
        )
    }

    // ---- the weekdays the settings write ----

    @Test
    fun `weekdays the settings wrote are written in their order once a move turns them`() {
        // Saturday and Sunday, and Friday and Saturday, every other week from
        // Saturday 4 and Friday 3 January 2025, the settings touched, moved a
        // day.
        val touched = { tree: List<EventComponent> ->
            whole(tree) { advanced(it, 1).let { form -> form.copy(recurrence = form.recurrence.copy(rule = null, expressible = true)) } }.value("RRULE")
        }
        assertEquals(
            "THE POINT: Sunday first, as the settings write them",
            listOf("FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;WKST=TU", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,SA"),
            listOf(touched(dated("20250104", "FREQ=WEEKLY;INTERVAL=2;BYDAY=SA,SU")), touched(dated("20250103", "FREQ=WEEKLY;INTERVAL=2;BYDAY=FR,SA"))),
        )
    }

    // ---- the next occurrence ----

    @Test
    fun `a series' next occurrence after a time is one it gives, not excluded, within its count, at its times`() {
        // The 5th Tuesday at 10:00 from 29 October 2024, after 26 November:
        // 31 December; excluding that, 29 April 2025; counted once, none, the
        // 29th being its one; at 10:00 and 15:00, 31 December at 10:00.
        val after = LocalDate.of(2024, 11, 26).atTime(10, 0)
        val next = { tree: List<EventComponent> -> org.mochios.calendars.ui.editor.following(tree[0], after, LONDON) }
        assertEquals(
            "THE POINT: as the series gives them",
            listOf(LocalDate.of(2024, 12, 31).atTime(10, 0), LocalDate.of(2025, 4, 29).atTime(10, 0), null, LocalDate.of(2024, 12, 31).atTime(10, 0)),
            listOf(
                next(dated("20241029", "FREQ=MONTHLY;BYDAY=5TU")),
                next(bearing("20241029", "FREQ=MONTHLY;BYDAY=5TU", listOf(property("EXDATE", "20241231T100000", "TZID", LONDON)))),
                next(dated("20241029", "FREQ=MONTHLY;BYDAY=5TU;COUNT=1")),
                next(dated("20241029", "FREQ=MONTHLY;BYDAY=5TU;BYHOUR=10,15")),
            ),
        )
    }

    /** What following() gives for [tree]'s master after the London reading [after], `yyyyMMdd'T'HHmmss`. */
    private fun next(tree: List<EventComponent>, after: String) =
        org.mochios.calendars.ui.editor.following(tree[0], org.mochios.calendars.ui.editor.stated(after)!!, LONDON)

    /** The reading [text], `yyyyMMdd'T'HHmmss`. */
    private fun reading(text: String) = org.mochios.calendars.ui.editor.stated(text)!!

    @Test
    fun `a series' next occurrence counts a date it lists`() {
        // The 5th Friday at 10:00 from 30 October 2026, after 26 November: 29
        // January 2027, but 1 December where it lists that.
        assertEquals(
            "THE POINT: 1 December, the date it lists",
            listOf(reading("20270129T100000"), reading("20261201T100000")),
            listOf(
                next(dated("20261030", "FREQ=MONTHLY;BYDAY=5FR"), "20261126T100000"),
                next(bearing("20261030", "FREQ=MONTHLY;BYDAY=5FR", listOf(property("RDATE", "20261201T100000", "TZID", LONDON))), "20261126T100000"),
            ),
        )
    }

    @Test
    fun `a series' next occurrence is looked for two of its periods ahead`() {
        // Every eleventh year at 10:00 from 1 January 2020, after the 2nd.
        assertEquals("THE POINT: 1 January 2031", reading("20310101T100000"), next(dated("20200101", "FREQ=YEARLY;INTERVAL=11"), "20200102T100000"))
    }

    @Test
    fun `a series' next occurrence is at any time its rule gives`() {
        // Daily at 10:00 and 15:00 from 5 January 2026, after 11:00 on the
        // 7th; hourly from 09:00 on the 5th, after 11:30, also ten years on;
        // each minute, after 11:10:30 ten years on; at :00 and :30, after
        // 11:10; and three times, after 10:30 and 11:30.
        assertEquals(
            "THE POINT: 15:00 that day; 12:00; 12:00 ten years on; 11:11 ten years on; 11:30; 11:00, then none",
            listOf(
                reading("20260107T150000"),
                reading("20260105T120000"),
                reading("20360105T120000"),
                reading("20360105T111100"),
                reading("20260105T113000"),
                reading("20260105T110000"),
                null,
            ),
            listOf(
                next(dated("20260105", "FREQ=DAILY;BYHOUR=10,15"), "20260107T110000"),
                next(dated("20260105", "FREQ=HOURLY", "090000"), "20260105T113000"),
                next(dated("20260105", "FREQ=HOURLY", "090000"), "20360105T113000"),
                next(dated("20260105", "FREQ=MINUTELY", "090000"), "20360105T111030"),
                next(dated("20260105", "FREQ=HOURLY;BYMINUTE=0,30", "090000"), "20260105T111000"),
                next(dated("20260105", "FREQ=HOURLY;COUNT=3", "090000"), "20260105T103000"),
                next(dated("20260105", "FREQ=HOURLY;COUNT=3", "090000"), "20260105T113000"),
            ),
        )
    }

    // ---- a series' form changed, its overrides keeping theirs ----

    /** An all-day series from [day], `yyyyMMdd`, by [rule], with [extra] properties. */
    private fun away(day: String, rule: String, vararg extra: EventProperty) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Away"),
            property("DTSTART", day, "VALUE", "DATE"),
            property("DTEND", LocalDate.parse(day, java.time.format.DateTimeFormatter.BASIC_ISO_DATE).plusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE), "VALUE", "DATE"),
            property("RRULE", rule),
        ) + extra,
    )

    /** A timed series in [zone] from [start], `yyyyMMdd'T'HHmmss`, for an hour by [rule], with [extra] properties. */
    private fun series(zone: String, start: String, rule: String, vararg extra: EventProperty) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Stand-up"),
            property("DTSTART", start, "TZID", zone),
            property("DURATION", "PT1H"),
            property("RRULE", rule),
        ) + extra,
    )

    /** A timed override in [zone] of the occurrence [replaced], a date where 8 long, from [start] for an hour. */
    private fun late(zone: String, replaced: String, start: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Late"),
            if (replaced.length == 8) property("RECURRENCE-ID", replaced, "VALUE", "DATE") else property("RECURRENCE-ID", replaced, "TZID", zone),
            property("DTSTART", start, "TZID", zone),
            property("DURATION", "PT1H"),
        ),
    )

    /** An all-day override of the occurrence on [replaced] moved to the day [day], each `yyyyMMdd`. */
    private fun shunted(replaced: String, day: String) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Away, moved"),
            property("RECURRENCE-ID", replaced, "VALUE", "DATE"),
            property("DTSTART", day, "VALUE", "DATE"),
            property("DTEND", LocalDate.parse(day, java.time.format.DateTimeFormatter.BASIC_ISO_DATE).plusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE), "VALUE", "DATE"),
        ),
    )

    /** The instant [time], `yyyyMMdd'T'HHmmss`, reads on [zone]'s clock. */
    private fun stamped(zone: String, time: String) = CalendarsMapping.moment(property("DTSTART", time, "TZID", zone)) / 1000

    @Test
    fun `an all-day series moved a day keeps its timed override at its own time of day`() {
        // Away all day each Monday from 5 October 2026; the 12th's made 14:00
        // to 15:00 London on Tuesday the 13th. Moved a day for all events.
        val tree = listOf(away("20261005", "FREQ=WEEKLY"), late(LONDON, "20261012", "20261013T140000"))
        val saved = components(advanced(draft(tree[0], LONDON), 1), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: a day on at 14:00, its occurrence the 13th",
            listOf("20261013", "20261014T140000"),
            listOf(saved[1].value("RECURRENCE-ID"), saved[1].value("DTSTART")),
        )
    }

    @Test
    fun `a timed series made all day keeps its timed override as far on from its occurrence`() {
        // Daily at 09:00 New York from 5 January 2026; the 12th's made 14:00
        // on the 13th. Made all day for all events in New York: the 12th's
        // occurrence starts at its midnight, nine hours sooner, and so does
        // the override.
        val tree = listOf(series(NEW_YORK, "20260105T090000", "FREQ=DAILY;COUNT=10"), late(NEW_YORK, "20260112T090000", "20260113T140000"))
        val form = draft(tree[0], NEW_YORK).copy(allday = true, start = midnight(LocalDate.of(2026, 1, 5)), finish = midnight(LocalDate.of(2026, 1, 6)), reading = Reading())
        val saved = components(form, tree, Scope.ALL, NEW_YORK)
        assertEquals(
            "THE POINT: 05:00 New York on the 13th, its occurrence named by its date",
            listOf("20260112", "20260113T050000", listOf(NEW_YORK)),
            listOf(saved[1].value("RECURRENCE-ID"), saved[1].value("DTSTART"), saved[1].property("DTSTART")?.params?.get("TZID")),
        )
    }

    @Test
    fun `an all-day series made timed keeps its all-day override on its date`() {
        // All day daily from 5 January 2026; the 12th's moved to the 13th, all
        // day. Made 20:00 to 21:00 New York for all events.
        val tree = listOf(away("20260105", "FREQ=DAILY;COUNT=10"), shunted("20260112", "20260113"))
        val eight = stamped(NEW_YORK, "20260105T200000")
        val form = draft(tree[0], NEW_YORK).copy(allday = false, start = eight, finish = eight + 3_600, reading = Reading(), zone = Zone(NEW_YORK, NEW_YORK))
        val saved = components(form, tree, Scope.ALL, NEW_YORK)
        assertEquals(
            "THE POINT: all day on the 13th still, its occurrence named at 20:00",
            listOf("20260112T200000", "20260113", "20260114"),
            listOf(saved[1].value("RECURRENCE-ID"), saved[1].value("DTSTART"), saved[1].value("DTEND")),
        )
    }

    @Test
    fun `an all-day series made timed moves its timed override on the user's clock`() {
        // Away all day each Monday from 5 October 2026; the 12th's made 14:00
        // New York on Tuesday the 13th. Dragged an hour on by that override
        // for all events, as the calendar's drag builds the form: from 01:00
        // on the 5th, a day long. And all day daily from 5 January 2026, the
        // 12th's made 14:00 New York on the 13th, made 09:00 to 10:00 there.
        val weekly = listOf(away("20261005", "FREQ=WEEKLY"), late(NEW_YORK, "20261012", "20261013T140000"))
        val one = stamped(NEW_YORK, "20261005T010000")
        val dragged = components(draft(weekly[0], NEW_YORK).copy(allday = false, start = one, finish = one + 86_400), weekly, Scope.ALL, NEW_YORK)
        val daily = listOf(away("20260105", "FREQ=DAILY;COUNT=10"), late(NEW_YORK, "20260112", "20260113T140000"))
        val nine = stamped(NEW_YORK, "20260105T090000")
        val form = draft(daily[0], NEW_YORK).copy(allday = false, start = nine, finish = nine + 3_600, reading = Reading(), zone = Zone(NEW_YORK, NEW_YORK))
        val edited = components(form, daily, Scope.ALL, NEW_YORK)
        assertEquals(
            "THE POINT: 15:00, as dropped and drawn; 23:00 on the 13th, nine hours on as its occurrence",
            listOf("20261013T150000", "20260113T230000"),
            listOf(dragged[1].value("DTSTART"), edited[1].value("DTSTART")),
        )
    }

    @Test
    fun `an all-day series made timed at its own midnight names its override's occurrence at that time`() {
        // The same drag as above in London, where the 12th's 01:00 in summer
        // time is the instant its date names.
        val tree = listOf(away("20261005", "FREQ=WEEKLY"), late(LONDON, "20261012", "20261013T140000"))
        val one = stamped(LONDON, "20261005T010000")
        val saved = components(draft(tree[0], LONDON).copy(allday = false, start = one, finish = one + 86_400), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: named at the timed occurrence, at 15:00",
            listOf("20261012T010000", "20261013T150000"),
            listOf(saved[1].value("RECURRENCE-ID"), saved[1].value("DTSTART")),
        )
    }

    @Test
    fun `a series at midnight UTC made all day on its own day writes what it carries in its form`() {
        // Daily at 00:00 UTC from 5 January 2026, the 7th excluded and the
        // 12th's made 14:00 on the 13th; made all day from the 5th: no clock
        // reading moves, but the series is all day now.
        val tree = listOf(
            series("UTC", "20260105T000000", "FREQ=DAILY;COUNT=10", property("EXDATE", "20260107T000000", "TZID", "UTC")),
            late("UTC", "20260112T000000", "20260113T140000"),
        )
        val form = draft(tree[0], LONDON).copy(allday = true, start = midnight(LocalDate.of(2026, 1, 5)), finish = midnight(LocalDate.of(2026, 1, 6)), reading = Reading())
        val saved = components(form, tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: the exclusion and the override's occurrence as dates",
            listOf(listOf(property("EXDATE", "20260107", "VALUE", "DATE")), "20260112"),
            listOf(saved[0].all("EXDATE"), saved[1].value("RECURRENCE-ID")),
        )
    }

    @Test
    fun `an all-day series moved a day keeps a timed exclusion timed, moved on the user's clock`() {
        // Away all day each Saturday from 7 March 2026, excluding 10:00 New
        // York on the 7th, which names none of its days; moved a day, across
        // New York's change of clocks on the 8th.
        val tree = listOf(away("20260307", "FREQ=WEEKLY", property("EXDATE", "20260307T100000", "TZID", NEW_YORK)))
        val saved = components(advanced(draft(tree[0], NEW_YORK), 1), tree, Scope.ALL, NEW_YORK)
        assertEquals("THE POINT: 10:00 on the 8th, still timed", listOf(property("EXDATE", "20260308T100000", "TZID", NEW_YORK)), saved[0].all("EXDATE"))
    }

    @Test
    fun `an all-day series made timed carries a timed exclusion, which named none of its days`() {
        // Away all day each Monday and Wednesday from 12 January 2026,
        // excluding 10:00 London on Wednesday the 14th; made 10:00 London.
        val tree = listOf(away("20260112", "FREQ=WEEKLY;BYDAY=MO,WE", property("EXDATE", "20260114T100000", "TZID", LONDON)))
        val ten = stamped(LONDON, "20260112T100000")
        val form = draft(tree[0], LONDON).copy(allday = false, start = ten, finish = ten + 3_600, reading = Reading(), zone = Zone(LONDON, LONDON))
        assertEquals(
            "THE POINT: carried to 20:00, as far as the start moved",
            listOf("20260114T200000"),
            components(form, tree, Scope.ALL, LONDON)[0].all("EXDATE").map { it.value },
        )
    }

    @Test
    fun `a period a timed series lists is written as a date once the series is made all day`() {
        // Daily at 09:00 London from 5 January 2026, listing 15:00 to 17:00 on
        // the 20th as a period. Made all day for all events.
        val period = EventProperty("RDATE", mapOf("VALUE" to listOf("PERIOD"), "TZID" to listOf(LONDON)), "20260120T150000/PT2H")
        val tree = listOf(series(LONDON, "20260105T090000", "FREQ=DAILY;COUNT=10", period))
        val form = draft(tree[0], LONDON).copy(allday = true, start = midnight(LocalDate.of(2026, 1, 5)), finish = midnight(LocalDate.of(2026, 1, 6)), reading = Reading())
        assertEquals(
            "THE POINT: a date, as the web client writes it",
            listOf(property("RDATE", "20260120", "VALUE", "DATE")),
            components(form, tree, Scope.ALL, LONDON)[0].all("RDATE"),
        )
    }

    @Test
    fun `a New York series made all day from a later occurrence by a London user starts on its own day, and so does a copy`() {
        // Daily at 09:00 New York from 5 January 2026, opened on the 7th's,
        // 14:00 in London, and made all day, as the editor holds it: on the
        // 7th, the day it reads in its zone.
        val tree = listOf(series(NEW_YORK, "20260105T090000", "FREQ=DAILY"))
        val occurrence = stamped(NEW_YORK, "20260107T090000")
        val form = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
            .copy(allday = true, start = midnight(LocalDate.of(2026, 1, 7)), finish = midnight(LocalDate.of(2026, 1, 8)), reading = Reading())
        assertEquals(
            "THE POINT: from the 5th, saved and copied",
            listOf("20260105", "20260105"),
            listOf(
                components(form, tree, Scope.ALL, LONDON)[0].value("DTSTART"),
                components(duplicate(form, Scope.ALL, tree, LONDON), emptyList(), Scope.ALL, LONDON).single().value("DTSTART"),
            ),
        )
    }

    // ---- sub-daily rules ----

    @Test
    fun `this and following at a date an hourly series lists between its steps, saved as daily, is written`() {
        // Hourly at :00 from 09:00 London on 2 September 2024, listing 10:30
        // besides. Opened on 10:30, set to repeat daily and saved for this
        // and following: the rule written is daily, which steps from 10:30.
        val tree = listOf(series(LONDON, "20240902T090000", "FREQ=HOURLY;COUNT=20", property("RDATE", "20240902T103000", "TZID", LONDON)))
        val occurrence = stamped(LONDON, "20240902T103000")
        val form = draft(tree[0], LONDON, occurrence).copy(
            occurrence = occurrence,
            series = begun(tree),
            reading = Reading(),
            recurrence = Recurrence(Frequency.DAILY),
        )
        val halves = runCatching { org.mochios.calendars.ui.editor.split(tree, form, occurrence, LONDON) }
        assertEquals("THE POINT: written, not refused", null, halves.exceptionOrNull()?.javaClass?.simpleName)
        assertEquals("the new series daily from 10:30", listOf("20240902T103000", "FREQ=DAILY"), halves.getOrNull()?.second?.first()?.let { listOf(it.value("DTSTART"), it.value("RRULE")) })
    }

    @Test
    fun `a rule more often than daily naming days refuses a move within the day that would carry a time past midnight`() {
        assertEquals(
            "THE POINT: Mondays hourly an hour on, October every half hour half an hour on, the 21st hourly an hour on, refused; hourly every day, as it was",
            listOf(null, null, null, "FREQ=HOURLY"),
            listOf(
                clocks("FREQ=HOURLY;BYDAY=MO", "20250106T090000", "20250106T090000", "20250106T100000"),
                clocks("FREQ=MINUTELY;INTERVAL=30;BYMONTH=10", "20241001T090000", "20241001T090000", "20241001T093000"),
                clocks("FREQ=HOURLY;BYMONTHDAY=21", "20241021T090000", "20241021T090000", "20241021T100000"),
                clocks("FREQ=HOURLY", "20250106T090000", "20250106T090000", "20250106T100000"),
            ),
        )
    }

    // ---- monthly and yearly moves ----

    @Test
    fun `a title changed from a later occurrence of an ordinal series whose start its rule does not give is written`() {
        // The 2nd Tuesday of each month at 10:00 London, its start written on
        // Wednesday 15 January 2025, as another calendar may write it. Opened
        // on 11 February's and only renamed, for all events: nothing moves.
        val tree = dated("20250115", "FREQ=MONTHLY;BYDAY=2TU")
        val occurrence = london("20250211T100000")
        val form = org.mochios.calendars.ui.editor.drafted(tree[0], occurrence, LONDON).copy(occurrence = occurrence, series = begun(tree), title = "Renamed")
        val saved = runCatching { components(form, tree, Scope.ALL, LONDON) }
        assertEquals("THE POINT: written, not refused", null, saved.exceptionOrNull()?.javaClass?.simpleName)
        assertEquals("its start and rule as read", listOf("20250115T100000", "FREQ=MONTHLY;BYDAY=2TU"), saved.getOrNull()?.first()?.let { listOf(it.value("DTSTART"), it.value("RRULE")) })
    }

    @Test
    fun `no move by months is read from a save that moves nothing`() {
        // The 2nd Tuesday from 14 January 2025, 11 February's left where it is.
        assertEquals(
            "THE POINT: none",
            null,
            org.mochios.calendars.ui.editor.months("FREQ=MONTHLY;BYDAY=2TU", reading("20250114T100000"), reading("20250211T100000"), reading("20250211T100000")),
        )
    }

    @Test
    fun `a monthly series whose start its rule does not give moves by months from the occurrence moved`() {
        // Monthly on the 15th at 10:00 London written from Saturday 10
        // January 2026, its first occurrence the 15th; February's moved to
        // Monday 16 March: the 16th, from 16 February, where January's 15th
        // lands. The 2nd Tuesday written from Wednesday 15 January 2025, its
        // first occurrence 11 February; that one moved to Wednesday the 12th:
        // the 2nd Wednesday from there, no new one on 8 January. The 15th
        // written from 27 January 2026, its first occurrence 15 February;
        // that one moved to 17 March: the 17th from there. And from 10
        // January, February's moved to the 5th: the 5th, from 5 January, and
        // moved to 5 March: the 5th, from 5 February.
        val written = { tree: List<EventComponent>, at: String, days: Long ->
            val occurrence = london(at)
            components(advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), days), tree, Scope.ALL, LONDON)[0]
                .let { listOf(it.value("DTSTART"), it.value("RRULE")) }
        }
        assertEquals(
            "THE POINT: from 16 February; from 12 February; from 17 March; from 5 January; from 5 February",
            listOf(
                listOf("20260216T100000", "FREQ=MONTHLY;BYMONTHDAY=16"),
                listOf("20250212T100000", "FREQ=MONTHLY;BYDAY=2WE"),
                listOf("20260317T100000", "FREQ=MONTHLY;BYMONTHDAY=17"),
                listOf("20260105T100000", "FREQ=MONTHLY;BYMONTHDAY=5"),
                listOf("20260205T100000", "FREQ=MONTHLY;BYMONTHDAY=5"),
            ),
            listOf(
                written(dated("20260110", "FREQ=MONTHLY;BYMONTHDAY=15"), "20260215T100000", 29),
                runCatching { written(dated("20250115", "FREQ=MONTHLY;BYDAY=2TU"), "20250211T100000", 1) }.getOrElse { listOf(it.javaClass.simpleName) },
                written(dated("20260127", "FREQ=MONTHLY;BYMONTHDAY=15"), "20260215T100000", 30),
                runCatching { written(dated("20260110", "FREQ=MONTHLY;BYMONTHDAY=15"), "20260215T100000", -10) }.getOrElse { listOf(it.javaClass.simpleName) },
                runCatching { written(dated("20260110", "FREQ=MONTHLY;BYMONTHDAY=15"), "20260215T100000", 18) }.getOrElse { listOf(it.javaClass.simpleName) },
            ),
        )
    }

    @Test
    fun `a monthly or yearly series naming one month follows the occurrence moved into another`() {
        // The 15th of March, monthly and yearly, written from 10 January
        // 2026; 15 March moved to 15 April for all events: the 15th of April,
        // judged from the occurrence moved, the yearly rule's search not held
        // to the months it names.
        val written = { rule: String ->
            val tree = dated("20260110", rule)
            val occurrence = london("20260315T100000")
            runCatching {
                components(advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), 31), tree, Scope.ALL, LONDON)[0]
                    .let { listOf(it.value("DTSTART"), it.value("RRULE")) }
            }.getOrElse { listOf(it.javaClass.simpleName) }
        }
        assertEquals(
            "THE POINT: April",
            listOf(
                listOf("20260415T100000", "FREQ=MONTHLY;BYMONTH=4;BYMONTHDAY=15"),
                listOf("20260415T100000", "FREQ=YEARLY;BYMONTH=4;BYMONTHDAY=15"),
            ),
            listOf(written("FREQ=MONTHLY;BYMONTH=3;BYMONTHDAY=15"), written("FREQ=YEARLY;BYMONTH=3;BYMONTHDAY=15")),
        )
    }

    @Test
    fun `a date a monthly series lists on a day its rule gives but at another time moves it by days and lands where it was put`() {
        // Monthly on the 15th at 09:00 London from 15 January 2024, listing
        // 14:00 on 15 February; that date moved to 14:00 on 16 March for all
        // events: the series 30 days on, from 14 February, the date where it
        // was put, and the editor goes on there.
        val tree = timed("20240115", "FREQ=MONTHLY;BYMONTHDAY=15", "090000", property("RDATE", "20240215T140000", "TZID", LONDON))
        val occurrence = london("20240215T140000")
        val form = advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), 30)
        val written = components(form, tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: from 14 February, the date at 14:00 on 16 March, and on there",
            listOf("20240214T090000", listOf("20240316T140000"), london("20240316T140000"), null),
            listOf(
                written[0].value("DTSTART"),
                written[0].all("RDATE").flatMap { it.value.split(",") },
                org.mochios.calendars.ui.editor.placing(form, tree[0], written[0], LONDON)?.start,
                org.mochios.calendars.ui.editor.months("FREQ=MONTHLY;BYMONTHDAY=15", reading("20240115T090000"), reading("20240215T140000"), reading("20240316T140000")),
            ),
        )
    }

    @Test
    fun `all events of a monthly series naming its month moved onto a day its start's month lacks starts in the next such month`() {
        // The 2nd Tuesday of September from 10 September 2024, 8 September
        // 2026's moved to the 29th, the 5th: September 2024 has four, so
        // from 30 September 2025. Monthly in February from 28 February 2025,
        // 2028's moved to the 29th: from 29 February 2028.
        assertEquals(
            "THE POINT: in the months the rule names",
            listOf(
                listOf("20250930T100000", "FREQ=MONTHLY;BYMONTH=9;BYDAY=5TU", emptyList<String>(), london("20260929T100000")),
                listOf("20280229T100000", "FREQ=MONTHLY;BYMONTH=2", emptyList<String>(), london("20280229T100000")),
            ),
            listOf(
                monthly(dated("20240910", "FREQ=MONTHLY;BYMONTH=9;BYDAY=2TU"), "20260908T100000", 21),
                monthly(dated("20250228", "FREQ=MONTHLY;BYMONTH=2"), "20280228T100000", 1),
            ),
        )
    }

    @Test
    fun `a move by months whose day none of the months searched has is refused`() {
        // The 4th Monday of February from 23 February 2026; 2044's, the 22nd,
        // moved to the 29th, the 5th: none of the ten Februaries the 120
        // months from 2026 hold has a 5th Monday, so the search gives up
        // rather than go on to 2044's.
        val refused = runCatching {
            org.mochios.calendars.ui.editor.months("FREQ=MONTHLY;BYMONTH=2;BYDAY=4MO", reading("20260223T100000"), reading("20440222T100000"), reading("20440229T100000"))
        }
        assertEquals("THE POINT: refused", "Immovable", refused.exceptionOrNull()?.javaClass?.simpleName)
    }

    @Test
    fun `all events of a series on days of the month from either end moved by its last day shifts each from the occurrence`() {
        // The 15th and the last day at 10:00 from 15 January 2026, 15 and 30
        // April excluded; February's last, the 28th, moved to 30 March, the
        // day before the last: the 15th moves two days on from the start, the
        // last one day back from the end, the occurrence being the last. And
        // the 10th and the last day from 31 January 2026, February's 10th
        // moved to 12 March: the occurrence is the 10th, so the last day
        // would move two days on as well, past its month's end: refused.
        assertEquals(
            "THE POINT: the 17th and the day before the last, from 17 February, the exclusions on 17 and 30 May; the second refused",
            listOf(
                listOf("20260217T100000", "FREQ=MONTHLY;BYMONTHDAY=17,-2", listOf("20260517T100000", "20260530T100000"), london("20260330T100000")),
                listOf("Immovable"),
            ),
            listOf(
                monthly(bearing("20260115", "FREQ=MONTHLY;BYMONTHDAY=15,-1", listOf(property("EXDATE", "20260415T100000,20260430T100000", "TZID", LONDON))), "20260228T100000", 30),
                runCatching { monthly(dated("20260131", "FREQ=MONTHLY;BYMONTHDAY=10,-1"), "20260210T100000", 30) }.getOrElse { listOf(it.javaClass.simpleName) },
            ),
        )
    }

    @Test
    fun `the last day of the month stays the last when a move by months takes the 1st to another month's 1st`() {
        // The 1st and the last day at 10:00 from 1 February 2026, the last of
        // February excluded, moved whole to 1 March; and from 31 January,
        // February's 1st moved to 1 March: the last day is counted from the
        // end only where the occurrence moved is one of them.
        val excluded = bearing("20260201", "FREQ=MONTHLY;BYMONTHDAY=1,-1", listOf(property("EXDATE", "20260228T100000", "TZID", LONDON)))
        assertEquals(
            "THE POINT: the 1st and the last still, the exclusion on 31 March; from 28 February",
            listOf(
                listOf("20260301T100000", "FREQ=MONTHLY;BYMONTHDAY=1,-1", listOf("20260331T100000")),
                listOf("20260228T100000", "FREQ=MONTHLY;BYMONTHDAY=1,-1"),
            ),
            listOf(
                whole(excluded) { advanced(it, 28) }.let { listOf(it.value("DTSTART"), it.value("RRULE"), it.all("EXDATE").flatMap { date -> date.value.split(",") }) },
                monthly(dated("20260131", "FREQ=MONTHLY;BYMONTHDAY=1,-1"), "20260201T100000", 28).take(2),
            ),
        )
    }

    @Test
    fun `a series on a weekday counted in the year moves by its place in the year`() {
        // The 48th Monday at 10:00 from 25 November 2024: 1 December 2025's
        // moved to 5 January 2026, the 1st, goes from 6 January 2025; and the
        // series moved a week, to the 49th, takes 1 December 2025's
        // exclusion to 8 December 2025.
        val tree = bearing("20241125", "FREQ=YEARLY;BYDAY=48MO", listOf(property("EXDATE", "20251201T100000", "TZID", LONDON)))
        assertEquals(
            "THE POINT: from 6 January 2025; the exclusion on 8 December 2025",
            listOf(
                listOf("20250106T100000", "FREQ=YEARLY;BYDAY=1MO"),
                listOf("FREQ=YEARLY;BYDAY=49MO", listOf("20251208T100000")),
            ),
            listOf(
                monthly(dated("20241125", "FREQ=YEARLY;BYDAY=48MO"), "20251201T100000", 35).take(2),
                whole(tree) { advanced(it, 7) }.let { listOf(it.value("RRULE"), it.all("EXDATE").flatMap { date -> date.value.split(",") }) },
            ),
        )
    }

    @Test
    fun `an override of a monthly series dragged into another month moves the series as its occurrence did, and lands where dropped`() {
        // Monthly at 10:00 London from 15 January 2026; February's made the
        // 17th, dragged to 18 March for all events.
        val tree = listOf(dated("20260115", "FREQ=MONTHLY")[0], replacing("20260215T100000", "20260217T100000"))
        val opened = draft(tree[1], LONDON).copy(occurrence = london("20260215T100000"))
        val form = org.mochios.calendars.ui.editor.dropped(draft(tree[0], LONDON), opened, london("20260318T100000"), 3_600)
        assertEquals(
            "THE POINT: from 16 February, the override of 16 March on the 18th",
            listOf("20260216T100000", "FREQ=MONTHLY", emptyList<String>(), listOf(listOf("20260316T100000", "20260318T100000"))),
            outcome(components(form, tree, Scope.ALL, LONDON)),
        )
    }

    // ---- round 6 ----

    @Test
    fun `an override naming its occurrence in another form than its series is named anew at the occurrence it replaces`() {
        // Daily at 09:00 New York from 5 January 2026, the 12th's override
        // naming its occurrence by the date and running 14:00 on the 13th;
        // moved a day: the 13th's 09:00. And all day daily from 5 January for
        // a user in Tokyo, the 12th's override naming its occurrence at
        // Tokyo's midnight; moved a day: the 13th.
        val timed = listOf(series(NEW_YORK, "20260105T090000", "FREQ=DAILY;COUNT=10"), late(NEW_YORK, "20260112", "20260113T140000"))
        val tokyo = "Asia/Tokyo"
        val days = listOf(away("20260105", "FREQ=DAILY;COUNT=10"), late(tokyo, "20260112T000000", "20260112T140000"))
        assertEquals(
            "THE POINT: 20260113T090000 and 20260113",
            listOf("20260113T090000", "20260113"),
            listOf(
                components(advanced(draft(timed[0], NEW_YORK), 1), timed, Scope.ALL, NEW_YORK)[1].value("RECURRENCE-ID"),
                components(advanced(draft(days[0], tokyo), 1), days, Scope.ALL, tokyo)[1].value("RECURRENCE-ID"),
            ),
        )
    }

    @Test
    fun `a series at seconds past the minute dropped on a minute keeps its seconds`() {
        // Daily at 09:00:30 London from 21 October 2024, the 23rd excluded and
        // the 24th's made 11:00; the 21st's block dropped on 10:00 for all
        // events: an hour on, every one of them.
        val tree = listOf(
            timed("20241021", "FREQ=DAILY", "090030", property("EXDATE", "20241023T090030", "TZID", LONDON))[0],
            replacing("20241024T090030", "20241024T110000"),
        )
        val occurrence = london("20241021T090030")
        val base = draft(tree[0], LONDON)
        val form = org.mochios.calendars.ui.editor.dropped(base, org.mochios.calendars.ui.editor.drafted(tree[0], occurrence, LONDON), london("20241021T100000"), base.finish - base.start)
        assertEquals(
            "THE POINT: 10:00:30, the exclusion and the override a whole hour on",
            listOf("20241021T100030", "FREQ=DAILY", listOf("20241023T100030"), listOf(listOf("20241024T100030", "20241024T120000"))),
            outcome(components(form, tree, Scope.ALL, LONDON)),
        )
    }

    @Test
    fun `a series' next occurrence counts its start only where its rule gives it`() {
        // Monthly on the 15th at 10:00 from Friday 10 January 2025, after the
        // 9th: the 15th; once, after the 9th the 15th and after the 16th
        // none. Daily at 08:00 and 10:00 from 10:00 on 21 October 2024, after
        // 07:00 that day: 10:00, nothing before the start. Hourly at 10:00 and
        // 11:00 from 09:00 on 10 January 2025, after 08:00: 10:00.
        assertEquals(
            "THE POINT: the 15th; the 15th, then none; 10:00; 10:00",
            listOf(reading("20250115T100000"), reading("20250115T100000"), null, reading("20241021T100000"), reading("20250110T100000")),
            listOf(
                next(dated("20250110", "FREQ=MONTHLY;BYMONTHDAY=15"), "20250109T100000"),
                next(dated("20250110", "FREQ=MONTHLY;BYMONTHDAY=15;COUNT=1"), "20250109T100000"),
                next(dated("20250110", "FREQ=MONTHLY;BYMONTHDAY=15;COUNT=1"), "20250116T100000"),
                next(dated("20241021", "FREQ=DAILY;BYHOUR=8,10"), "20241021T070000"),
                next(dated("20250110", "FREQ=HOURLY;BYHOUR=10,11", "090000"), "20250110T080000"),
            ),
        )
    }

    @Test
    fun `a timed exclusion names an all-day occurrence only at its day's midnight on the user's clock`() {
        // All day each Monday and Wednesday from 7 July 2025. Excluding 00:00
        // UTC on Monday the 14th, 01:00 in London, which names none of its
        // days, made 10:00 London from Tuesday the 8th: carried, 34 hours on.
        // Excluding London's midnight on Wednesday the 16th, its day, made
        // 10:00 London on Mondays alone in the settings: it names none of the
        // new series' occurrences, and goes.
        val summer = listOf(away("20250707", "FREQ=WEEKLY;BYDAY=MO,WE", property("EXDATE", "20250714T000000Z")))
        val touched = listOf(away("20250707", "FREQ=WEEKLY;BYDAY=MO,WE", property("EXDATE", "20250716T000000", "TZID", LONDON)))
        val ten = { day: String -> { form: EventForm ->
            val start = london("${day}T100000")
            form.copy(allday = false, start = start, finish = start + 3_600, reading = Reading(), zone = Zone(LONDON, LONDON))
        } }
        assertEquals(
            "THE POINT: kept at 10:00 UTC on the 15th; dropped",
            listOf(listOf("20250715T100000Z"), emptyList()),
            listOf(
                whole(summer, ten("20250708")).all("EXDATE").flatMap { it.value.split(",") },
                whole(touched) { ten("20250707")(it).copy(recurrence = Recurrence(Frequency.WEEKLY, days = setOf(1))) }.all("EXDATE").flatMap { it.value.split(",") },
            ),
        )
    }

    @Test
    fun `a series made all day drops an exclusion that excluded nothing`() {
        // Daily at 09:00 London from 14 September 2026, excluding 10:00 on
        // Wednesday the 16th, which names none of its occurrences. Made all
        // day for all events, and for those from the 15th: the exclusion
        // goes rather than take the 16th away.
        val tree = timed("20260914", "FREQ=DAILY", "090000", property("EXDATE", "20260916T100000", "TZID", LONDON))
        val allday = { day: LocalDate -> { form: EventForm -> form.copy(allday = true, start = midnight(day), finish = midnight(day.plusDays(1)), reading = Reading()) } }
        val occurrence = london("20260915T090000")
        val opened = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val following = org.mochios.calendars.ui.editor.split(tree, allday(LocalDate.of(2026, 9, 15))(opened), occurrence, LONDON)!!.second[0]
        assertEquals(
            "THE POINT: no exclusion",
            listOf(emptyList<EventProperty>(), emptyList()),
            listOf(whole(tree, allday(LocalDate.of(2026, 9, 14))).all("EXDATE"), following.all("EXDATE")),
        )
    }

    @Test
    fun `a copy of a series moved by months turns its rule as the occurrence moved`() {
        // The 5th and fifth from the last at 10:00 from 5 January 2025, 24
        // February's moved to 28 March, and the 15th and the last from 15
        // January, 28 February's moved to 30 March, each copied for all
        // events: as a save of the series turns them.
        val copied = { tree: List<EventComponent>, at: String, days: Long ->
            val occurrence = london(at)
            val form = advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), days)
            runCatching { duplicate(form, Scope.ALL, tree, LONDON).recurrence.rule(LONDON) }.getOrElse { it.javaClass.simpleName }
        }
        assertEquals(
            "THE POINT: the 9th and the fourth from the last; the 17th and the day before the last",
            listOf("FREQ=MONTHLY;BYMONTHDAY=9,-4", "FREQ=MONTHLY;BYMONTHDAY=17,-2"),
            listOf(
                copied(dated("20250105", "FREQ=MONTHLY;BYMONTHDAY=5,-5"), "20250224T100000", 32),
                copied(dated("20250115", "FREQ=MONTHLY;BYMONTHDAY=15,-1"), "20250228T100000", 30),
            ),
        )
    }

    // ---- round 7 ----

    @Test
    fun `an all-day override moves by the days its occurrence's day moves, read at the occurrence's own time`() {
        // Daily at 10:00 and 23:00 London from 5 October 2026, the 12th's
        // 23:00 made all day on the 12th; moved two hours: that occurrence is
        // 01:00 on the 13th, and the override goes with it.
        val tree = listOf(
            series(LONDON, "20261005T100000", "FREQ=DAILY;BYHOUR=10,23;COUNT=20"),
            EventComponent(
                name = "VEVENT",
                properties = listOf(
                    property("UID", "uid-1@mochi"),
                    property("SUMMARY", "Away"),
                    property("RECURRENCE-ID", "20261012T230000", "TZID", LONDON),
                    property("DTSTART", "20261012", "VALUE", "DATE"),
                    property("DTEND", "20261013", "VALUE", "DATE"),
                ),
            ),
        )
        val written = components(shifted(draft(tree[0], LONDON), 7_200).copy(reading = Reading()), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: its occurrence 01:00 on the 13th, and the override on the 13th",
            listOf("20261013T010000", "20261013"),
            listOf(written[1].value("RECURRENCE-ID"), written[1].value("DTSTART")),
        )
    }

    @Test
    fun `a day of the month named from both ends counts from the start`() {
        // The 28th and the last from 28 January 2025, 28 and 30 April
        // excluded; 28 February, both, moved to 27 March: 27 and the day
        // before the last, the exclusions on 27 and 30 May. The 1st and the
        // 28th from the end, 1 February moved to 3 March: 3 and -26. The 30th
        // and the day before the last from 30 January, moved to 30 April: as
        // written, nothing moving. And the 28th and the last from 31 January,
        // the last: 28 February moved to 27 March, from 27 February.
        assertEquals(
            "THE POINT: 27,-2 and its exclusions; from 27 February; 3,-26; 30,-2",
            listOf(
                listOf("FREQ=MONTHLY;BYMONTHDAY=27,-2", listOf("20250527T100000", "20250530T100000")),
                listOf("20250227T100000", "FREQ=MONTHLY;BYMONTHDAY=27,-2"),
                "FREQ=MONTHLY;BYMONTHDAY=3,-26",
                "FREQ=MONTHLY;BYMONTHDAY=30,-2",
            ),
            listOf(
                monthly(bearing("20250128", "FREQ=MONTHLY;BYMONTHDAY=28,-1", listOf(property("EXDATE", "20250428T100000,20250430T100000", "TZID", LONDON))), "20250228T100000", 27)
                    .let { listOf(it[1], it[2]) },
                monthly(dated("20250131", "FREQ=MONTHLY;BYMONTHDAY=28,-1"), "20250228T100000", 27).take(2),
                org.mochios.calendars.ui.editor.turning("FREQ=MONTHLY;BYMONTHDAY=1,-28", LocalDate.of(2025, 2, 1), LocalDate.of(2025, 3, 3))?.rule,
                org.mochios.calendars.ui.editor.turning("FREQ=MONTHLY;BYMONTHDAY=30,-2", LocalDate.of(2025, 1, 30), LocalDate.of(2025, 4, 30))?.rule,
            ),
        )
    }

    @Test
    fun `dates a move takes onto one instant are written once`() {
        // The 28th and the last at 10:00 London from 28 December 2025, 28 and
        // 31 January excluded; 28 February, both, moved to 27 March: the 28th
        // and the last of January each land on 27 February, written once.
        val tree = bearing("20251228", "FREQ=MONTHLY;BYMONTHDAY=28,-1", listOf(property("EXDATE", "20260128T100000,20260131T100000", "TZID", LONDON)))
        assertEquals(
            "THE POINT: 27 February once",
            listOf("20260127T100000", "FREQ=MONTHLY;BYMONTHDAY=27,-2", listOf("20260227T100000")),
            monthly(tree, "20260228T100000", 27).take(3),
        )
    }

    @Test
    fun `this and following at a date listed seconds past the series' minute starts there and carries its dates with it`() {
        // Monthly at 09:00 London from 15 January 2025, listing 09:00:30 on
        // 15 February, 15 April excluded; cut there, renamed: the new series
        // from 09:00:30, and the exclusion at 09:00:30, the cut being at a
        // date listed at another time, to the second.
        val tree = timed(
            "20250115",
            "FREQ=MONTHLY",
            "090000",
            property("RDATE", "20250215T090030", "TZID", LONDON),
            property("EXDATE", "20250415T090000", "TZID", LONDON),
        )
        val occurrence = london("20250215T090030")
        val form = org.mochios.calendars.ui.editor.drafted(tree[0], occurrence, LONDON).copy(occurrence = occurrence, series = begun(tree), title = "Renamed")
        val after = org.mochios.calendars.ui.editor.split(tree, form, occurrence, LONDON)!!.second[0]
        assertEquals(
            "THE POINT: from 09:00:30, the exclusion at 09:00:30",
            listOf("20250215T090030", listOf("20250415T090030")),
            listOf(after.value("DTSTART"), after.all("EXDATE").flatMap { it.value.split(",") }),
        )
    }

    @Test
    fun `a date's exclusion names a timed occurrence at the user's midnight`() {
        // Mondays at 00:00 London from 7 July 2025, in summer time, excluding
        // the date 14 July, which the server reads at London's midnight, the
        // occurrence; made all day: kept, as the 14th.
        val tree = timed("20250707", "FREQ=WEEKLY", "000000", property("EXDATE", "20250714", "VALUE", "DATE"))
        assertEquals(
            "THE POINT: the 14th excluded still",
            listOf(property("EXDATE", "20250714", "VALUE", "DATE")),
            whole(tree) { form -> form.copy(allday = true, start = midnight(LocalDate.of(2025, 7, 7)), finish = midnight(LocalDate.of(2025, 7, 8)), reading = Reading()) }.all("EXDATE"),
        )
    }

    @Test
    fun `a date a series lists that a turned ordinal has no day for is drawn as far on as the start`() {
        // The 4th Thursday at 10:00 London from 23 January 2025, listing 27
        // February, its 4th Thursday too; moved to Friday the 31st, the 5th:
        // February has no 5th Friday, and the listed date goes 8 days on, to
        // 7 March, as the write puts it.
        val tree = bearing("20250123", "FREQ=MONTHLY;BYDAY=4TH", listOf(property("RDATE", "20250227T100000", "TZID", LONDON)))
        val written = components(advanced(draft(tree[0], LONDON), 8), tree, Scope.ALL, LONDON)
        val lands = org.mochios.calendars.ui.editor.landings(tree[0], written[0], Long.MIN_VALUE, LONDON)!!
        assertEquals(
            "THE POINT: 7 March, written and drawn",
            listOf(listOf("20250307T100000"), reading("20250307T100000")),
            listOf(written[0].all("RDATE").flatMap { it.value.split(",") }, lands(reading("20250227T100000"))),
        )
    }

    @Test
    fun `an all-day series' next occurrence is compared with its exclusions at the user's midnight`() {
        // All day each Monday from 7 July 2025, after the 8th: London's
        // midnight on the 14th excluded, the 21st; 00:00 UTC that day, which
        // is 01:00 in London, excluded, the 14th; 23:00 UTC the day before,
        // London's midnight, excluded, the 21st.
        val after = reading("20250708T000000")
        val week = { excluded: EventProperty -> org.mochios.calendars.ui.editor.following(away("20250707", "FREQ=WEEKLY", excluded), after, LONDON) }
        assertEquals(
            "THE POINT: the 21st, the 14th, the 21st",
            listOf(reading("20250721T000000"), reading("20250714T000000"), reading("20250721T000000")),
            listOf(
                week(property("EXDATE", "20250714T000000", "TZID", LONDON)),
                week(property("EXDATE", "20250714T000000Z")),
                week(property("EXDATE", "20250713T230000Z")),
            ),
        )
    }

    @Test
    fun `a date listed at seconds past the rule's minute is one it gives, and lands where it was put`() {
        // Monthly at 09:00 London from 15 January 2025, listing 09:00:30 on
        // 15 February; that date moved to 16 March: the series by months, from
        // 16 February, and the date on 16 March, where it was put.
        val tree = timed("20250115", "FREQ=MONTHLY", "090000", property("RDATE", "20250215T090030", "TZID", LONDON))
        val occurrence = london("20250215T090030")
        val written = components(advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), 29), tree, Scope.ALL, LONDON)
        assertEquals(
            "THE POINT: from 16 February, the date on 16 March",
            listOf("20250216T090000", listOf("20250316T090030")),
            listOf(written[0].value("DTSTART"), written[0].all("RDATE").flatMap { it.value.split(",") }),
        )
    }

    @Test
    fun `a date listed before a series' start can be its next occurrence`() {
        // Daily three times at 10:00 London from 21 October 2024, listing
        // 08:00 that day; after noon on the 20th: 08:00 on the 21st, as the
        // server lists it.
        assertEquals(
            "THE POINT: 08:00 on the 21st",
            reading("20241021T080000"),
            next(timed("20241021", "FREQ=DAILY;COUNT=3", "100000", property("RDATE", "20241021T080000", "TZID", LONDON)), "20241020T120000"),
        )
    }

    @Test
    fun `an override of an occurrence the clocks skip moves the series by months from its reading as written`() {
        // Monthly on the 10th at 02:30 New York from 10 February 2024; 10
        // March's, which the clocks skip and the server places at 03:30, made
        // 15:00, dragged to 15:00 on 10 April: a month on, from 10 March, as
        // its RECURRENCE-ID reads, not by 31 days from the 03:30 its instant
        // reads.
        val tree = listOf(
            series(NEW_YORK, "20240210T023000", "FREQ=MONTHLY"),
            late(NEW_YORK, "20240310T023000", "20240310T150000"),
        )
        val key = stamped(NEW_YORK, "20240310T023000")
        val opened = draft(tree[1], NEW_YORK).copy(occurrence = key, slot = java.time.LocalDateTime.of(2024, 3, 10, 2, 30))
        val form = org.mochios.calendars.ui.editor.dropped(draft(tree[0], NEW_YORK), opened, stamped(NEW_YORK, "20240410T150000"), 3_600)
        val written = components(form, tree, Scope.ALL, NEW_YORK)
        assertEquals(
            "THE POINT: from 10 March, the override on 10 April",
            listOf("20240310T023000", "20240410T150000"),
            listOf(written[0].value("DTSTART"), written[1].value("DTSTART")),
        )
    }

    // ---- round 8 ----

    /** [tree] saved for all events by a user in [zone] once [change] is made to its master's form. */
    private fun saved(tree: List<EventComponent>, zone: String, change: (EventForm) -> EventForm) =
        components(change(draft(tree[0], zone)), tree, Scope.ALL, zone)

    /** [tree] opened on its occurrence at the London reading [at] and moved [days] on, for all events. */
    private fun opened(tree: List<EventComponent>, at: String, days: Long): EventForm {
        val occurrence = london(at)
        return advanced(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), days)
    }

    @Test
    fun `a series made all day takes a date it lists, and the override of it, to that date's own day`() {
        // Mondays at 09:00 UTC from 14 September 2026, listing 06:00 on
        // Wednesday the 16th, whose override runs 07:00; made all day where
        // it is: the 16th, not the 15th its 06:00 nine hours sooner reads,
        // and the override kept, naming it.
        val tree = listOf(
            series("UTC", "20260914T090000", "FREQ=WEEKLY", property("RDATE", "20260916T060000", "TZID", "UTC")),
            late("UTC", "20260916T060000", "20260916T070000"),
        )
        val written = saved(tree, LONDON) { it.copy(allday = true, start = midnight(LocalDate.of(2026, 9, 14)), finish = midnight(LocalDate.of(2026, 9, 15)), reading = Reading()) }
        assertEquals(
            "THE POINT: the 16th, listed and overridden",
            listOf(listOf(property("RDATE", "20260916", "VALUE", "DATE")), listOf("20260916")),
            listOf(written[0].all("RDATE"), written.drop(1).map { it.value("RECURRENCE-ID") }),
        )
    }

    @Test
    fun `an exclusion that named nothing goes as far as the start where the turned rule has no day for it`() {
        // Monthly at 09:00 London from 28 January 2026, excluding 09:00:30 on
        // 28 February, which names nothing; moved to the 31st: the 31st of
        // February is none, and the exclusion goes three days on, kept.
        val tree = timed("20260128", "FREQ=MONTHLY", "090000", property("EXDATE", "20260228T090030", "TZID", LONDON))
        assertEquals(
            "THE POINT: kept, on 3 March",
            listOf("20260303T090030"),
            whole(tree) { advanced(it, 3) }.all("EXDATE").flatMap { it.value.split(",") },
        )
    }

    @Test
    fun `a series made all day drops times of day that name only its start's, and refuses others`() {
        // Daily at 09:00 London: by BYHOUR=9, made all day, the rule without
        // it; by BYHOUR=9,17, refused; hourly, refused.
        val allday = { form: EventForm -> form.copy(allday = true, start = midnight(LocalDate.of(2025, 1, 6)), finish = midnight(LocalDate.of(2025, 1, 7)), reading = Reading()) }
        val made = { rule: String -> runCatching { whole(timed("20250106", rule, "090000"), allday).value("RRULE") }.getOrElse { it.javaClass.simpleName } }
        assertEquals(
            "THE POINT: FREQ=DAILY; refused; refused",
            listOf("FREQ=DAILY", "Immovable", "Immovable"),
            listOf(made("FREQ=DAILY;BYHOUR=9"), made("FREQ=DAILY;BYHOUR=9,17"), made("FREQ=HOURLY")),
        )
    }

    @Test
    fun `a move by months turns a series' times of day as the occurrence moved, not as its start`() {
        // The 15th at 09:00 and 17:00 London written from 12:00 on 15
        // January 2025, which the rule does not give, 15 February's 17:00
        // excluded; 15 February's 09:00 moved to 09:00 on 16 March: 09:00 and
        // 17:00 still, from 16 February's 17:00, the exclusion on 16 March at
        // 17:00. And copied so.
        val tree = timed("20250115", "FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=9,17", "120000", property("EXDATE", "20250215T170000", "TZID", LONDON))
        val form = opened(tree, "20250215T090000", 29)
        val written = components(form, tree, Scope.ALL, LONDON)[0]
        assertEquals(
            "THE POINT: 9,17 from 16 February's 17:00, the exclusion at 17:00 on 16 March, and the copy's rule so",
            listOf("20250216T170000", "FREQ=MONTHLY;BYMONTHDAY=16;BYHOUR=9,17", listOf("20250316T170000"), "FREQ=MONTHLY;BYMONTHDAY=16;BYHOUR=9,17"),
            listOf(
                written.value("DTSTART"),
                written.value("RRULE"),
                written.all("EXDATE").flatMap { it.value.split(",") },
                duplicate(form, Scope.ALL, tree, LONDON).recurrence.rule(LONDON),
            ),
        )
    }

    @Test
    fun `a move that takes two overrides onto one occurrence is refused`() {
        // The 28th and the last at 10:00 London from 28 November 2025, 28 and
        // 31 January overridden; 28 February, both, moved to 27 March: both
        // overrides would land on 27 February.
        val tree = listOf(
            dated("20251128", "FREQ=MONTHLY;BYMONTHDAY=28,-1")[0],
            replacing("20260128T100000", "20260128T140000"),
            replacing("20260131T100000", "20260131T150000"),
        )
        assertEquals(
            "THE POINT: refused",
            "Immovable",
            runCatching { components(opened(tree, "20260228T100000", 27), tree, Scope.ALL, LONDON) }.exceptionOrNull()?.javaClass?.simpleName,
        )
    }

    @Test
    fun `this and following dragged from a date listed at seconds past the minute keeps its seconds`() {
        // Monthly at 09:00 London from 15 January 2025, listing 09:00:30 on 15
        // February, 15 April excluded; that date dragged to 10:00 on 16 March
        // for this and following: from 10:00:30, the exclusion at 10:00:30 on
        // 16 May.
        val tree = timed(
            "20250115",
            "FREQ=MONTHLY",
            "090000",
            property("RDATE", "20250215T090030", "TZID", LONDON),
            property("EXDATE", "20250415T090000", "TZID", LONDON),
        )
        val key = london("20250215T090030")
        val placed = org.mochios.calendars.ui.editor.drafted(tree[0], key, LONDON)
        val form = org.mochios.calendars.ui.editor.dropped(placed, placed, london("20250316T100000"), 3_600)
        val after = org.mochios.calendars.ui.editor.split(tree, form, key, LONDON)!!.second[0]
        assertEquals(
            "THE POINT: 10:00:30, and the exclusion at 10:00:30",
            listOf("20250316T100030", listOf("20250516T100030")),
            listOf(after.value("DTSTART"), after.all("EXDATE").flatMap { it.value.split(",") }),
        )
    }

    @Test
    fun `periods a move brings onto one instant are written once`() {
        // The 28th and the last at 10:00 London from 28 December 2025,
        // listing two hours from 10:00 on 28 and 31 January 2027; 28 January
        // 2026 moved to 27 February: both periods land on 27 February 2027.
        val period = { day: String -> EventProperty("RDATE", mapOf("VALUE" to listOf("PERIOD"), "TZID" to listOf(LONDON)), "${day}T100000/PT2H") }
        val tree = bearing("20251228", "FREQ=MONTHLY;BYMONTHDAY=28,-1", listOf(period("20270128"), period("20270131")))
        assertEquals(
            "THE POINT: once",
            listOf("20270227T100000/PT2H"),
            components(opened(tree, "20260128T100000", 30), tree, Scope.ALL, LONDON)[0].all("RDATE").flatMap { it.value.split(",") },
        )
    }

    @Test
    fun `a date's exclusion that names an occurrence goes as that occurrence`() {
        // Daily at 05:00 London from 10 January 2025, excluding the date 15
        // January, which names its 05:00, New York's midnight, for a user
        // there; moved an hour: 06:00 on the 15th, a time, as no midnight of
        // the user's. Daily at 15:00 London from 10 January excluding the 16th,
        // which names the 15th's 15:00, Tokyo's midnight, for a user there;
        // made all day from the 11th: that occurrence's day a day on, the 16th.
        val york = listOf(series(LONDON, "20250110T050000", "FREQ=DAILY", property("EXDATE", "20250115", "VALUE", "DATE")))
        val tokyo = "Asia/Tokyo"
        val later = listOf(series(LONDON, "20250110T150000", "FREQ=DAILY", property("EXDATE", "20250116", "VALUE", "DATE")))
        assertEquals(
            "THE POINT: 06:00 on the 15th; the 16th",
            listOf(
                listOf(property("EXDATE", "20250115T060000", "TZID", LONDON)),
                listOf(property("EXDATE", "20250116", "VALUE", "DATE")),
            ),
            listOf(
                saved(york, NEW_YORK) { shifted(it, 3_600).copy(reading = Reading()) }[0].all("EXDATE"),
                saved(later, tokyo) { it.copy(allday = true, start = midnight(LocalDate.of(2025, 1, 11)), finish = midnight(LocalDate.of(2025, 1, 12)), reading = Reading()) }[0].all("EXDATE"),
            ),
        )
    }

    @Test
    fun `a date a rule does not give moves as far as the series' first occurrence did`() {
        // The 15th at 10:00 London written from 10 January 2025, listing 20
        // February; February's 15th moved to 16 March: the first occurrence,
        // 15 January, 32 days on to 16 February, and the listed date as far,
        // to 24 March, not the 37 days the written start moved.
        val tree = bearing("20250110", "FREQ=MONTHLY;BYMONTHDAY=15", listOf(property("RDATE", "20250220T100000", "TZID", LONDON)))
        assertEquals(
            "THE POINT: 24 March",
            listOf("20250216T100000", listOf("20250324T100000")),
            components(opened(tree, "20250215T100000", 29), tree, Scope.ALL, LONDON)[0].let { listOf(it.value("DTSTART"), it.all("RDATE").flatMap { date -> date.value.split(",") }) },
        )
    }

    // ---- round 9 ----

    /** [tree] opened on its occurrence at the London reading [at] and set to the reading [to], for all events. */
    private fun retimed(tree: List<EventComponent>, at: String, to: String): EventForm {
        val occurrence = london(at)
        val form = draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree))
        val start = london(to)
        return form.copy(start = start, finish = start + (form.finish - form.start), reading = Reading(reading(to), null))
    }

    /** [form] made all day on [day], one day long. */
    private fun allday(form: EventForm, day: LocalDate) =
        form.copy(allday = true, start = midnight(day), finish = midnight(day.plusDays(1)), reading = Reading())

    /** Each value the properties [name] of [component] hold. */
    private fun values(component: EventComponent, name: String) = component.all(name).flatMap { it.value.split(",") }

    @Test
    fun `a copy of a series made all day drops the times of day its rule names, as its save does`() {
        // Daily at 09:00 London by FREQ=DAILY;BYHOUR=9 from 6 January 2025,
        // made all day: saved and copied as FREQ=DAILY, not a copy at BYHOUR=0
        // beside a date; hourly, the copy refused, as the save is.
        val daily = timed("20250106", "FREQ=DAILY;BYHOUR=9", "090000")
        val hourly = timed("20250106", "FREQ=HOURLY", "090000")
        val copied = { tree: List<EventComponent> ->
            runCatching { duplicate(allday(draft(tree[0], LONDON), LocalDate.of(2025, 1, 6)), Scope.ALL, tree, LONDON).recurrence.rule(LONDON, true) }
                .getOrElse { it.javaClass.simpleName }
        }
        assertEquals(
            "THE POINT: FREQ=DAILY, saved and copied; hourly, refused",
            listOf("FREQ=DAILY", "FREQ=DAILY", "Immovable"),
            listOf(whole(daily) { allday(it, LocalDate.of(2025, 1, 6)) }.value("RRULE"), copied(daily), copied(hourly)),
        )
    }

    @Test
    fun `a series made all day and moved by months in one save carries its exclusions to their occurrences' days`() {
        // The 15th at 09:00 London by BYMONTHDAY=15;BYHOUR=9 from 15 January
        // 2025, 15 February excluded. Opened on 15 March, made all day and set
        // to 16 April for all events: the 16th from 16 February, and the
        // exclusion on 16 March, its occurrence's day, not 32 days on.
        val tree = timed("20250115", "FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=9", "090000", property("EXDATE", "20250215T090000", "TZID", LONDON))
        val occurrence = london("20250315T090000")
        val form = allday(draft(tree[0], LONDON, occurrence).copy(occurrence = occurrence, series = begun(tree)), LocalDate.of(2025, 4, 16))
        val head = components(form, tree, Scope.ALL, LONDON)[0]
        assertEquals(
            "THE POINT: the exclusion on 16 March",
            listOf("20250216", "FREQ=MONTHLY;BYMONTHDAY=16", listOf("20250316")),
            listOf(head.value("DTSTART"), head.value("RRULE"), values(head, "EXDATE")),
        )
    }

    @Test
    fun `the preview draws a date the rule does not give where the write puts it, as far as the first occurrence moved`() {
        // The 15th at 10:00 London from 10 January 2025, listing 20 February;
        // February's 15th moved to 16 March for all events: written and drawn
        // on 24 March. The second Tuesday from Wednesday 1 January, listing 20
        // February; 11 February's dragged a week on: written and drawn on 27
        // February, as far as 14 January's moved, not 12 March.
        val fifteenth = bearing("20250110", "FREQ=MONTHLY;BYMONTHDAY=15", listOf(property("RDATE", "20250220T100000", "TZID", LONDON)))
        val moved = opened(fifteenth, "20250215T100000", 29)
        val written = components(moved, fifteenth, Scope.ALL, LONDON)
        val span = org.mochios.calendars.ui.editor.landing(moved, fifteenth[0], LONDON).span
        val second = bearing("20250101", "FREQ=MONTHLY;BYDAY=2TU", listOf(property("RDATE", "20250220T100000", "TZID", LONDON)))
        val dragged = org.mochios.calendars.ui.editor.monthly(draft(second[0], LONDON), org.mochios.calendars.ui.editor.drafted(second[0], london("20250211T100000"), LONDON), 7)
        val turned = components(dragged, second, Scope.ALL, LONDON)
        val listed = java.time.LocalDateTime.of(2025, 2, 20, 10, 0)
        assertEquals(
            "THE POINT: 24 March, written and drawn; 27 February, written and drawn",
            listOf(
                listOf("20250324T100000"), java.time.LocalDateTime.of(2025, 3, 24, 10, 0),
                listOf("20250227T100000"), java.time.LocalDateTime.of(2025, 2, 27, 10, 0),
            ),
            listOf(
                values(written[0], "RDATE"), org.mochios.calendars.ui.editor.landings(fifteenth[0], written[0], Long.MIN_VALUE, LONDON, null, span)!!(listed),
                values(turned[0], "RDATE"), org.mochios.calendars.ui.editor.landings(second[0], turned[0], Long.MIN_VALUE, LONDON, null, dragged.span)!!(listed),
            ),
        )
    }

    @Test
    fun `a series whose rule does not give its start, moved by its first occurrence on its start's day, starts at that occurrence's time`() {
        // The 15th at 09:00 and 17:00 London written from 12:00 on 15 January
        // 2025; that day's 17:00 moved to 17:00 on 16 February, to 18:00 on
        // 15 February, and to 18:00 that day: from 17:00 on 16 February, 18:00
        // on 15 February and 18:00 on 15 January, the occurrence moved, not
        // 12:00 or 13:00, which the rule does not give.
        val tree = timed("20250115", "FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=9,17", "120000", property("EXDATE", "20250215T170000", "TZID", LONDON))
        val start = { to: String -> components(retimed(tree, "20250115T170000", to), tree, Scope.ALL, LONDON)[0].let { "${it.value("DTSTART")} ${it.value("RRULE")}" } }
        assertEquals(
            "THE POINT: from the occurrence moved",
            listOf(
                "20250216T170000 FREQ=MONTHLY;BYMONTHDAY=16;BYHOUR=9,17",
                "20250215T180000 FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=10,18",
                "20250115T180000 FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=10,18",
            ),
            listOf(start("20250216T170000"), start("20250215T180000"), start("20250115T180000")),
        )
    }

    @Test
    fun `this and following made all day judges the times of day its rule names against the new series' own start`() {
        // Daily at 09:00 by BYHOUR=9 written from 12:00 London on 6 January
        // 2025, cut at 8 January's 09:00 and made all day: FREQ=DAILY from the
        // 8th, its start's 09:00, not refused for the 12:00 the old start
        // reads. Daily at 09:00 from 09:00, listing 15:00 on the 8th, cut there
        // and made all day: FREQ=DAILY too, the rule's own 09:00 that day.
        val late = timed("20250106", "FREQ=DAILY;BYHOUR=9", "120000")
        val listed = timed("20250106", "FREQ=DAILY;BYHOUR=9", "090000", property("RDATE", "20250108T150000", "TZID", LONDON))
        val cut = { tree: List<EventComponent>, at: String ->
            val key = london(at)
            val form = allday(org.mochios.calendars.ui.editor.drafted(tree[0], key, LONDON).copy(occurrence = key, series = begun(tree)), LocalDate.of(2025, 1, 8))
            runCatching { org.mochios.calendars.ui.editor.split(tree, form, key, LONDON)!!.second[0].let { "${it.value("DTSTART")} ${it.value("RRULE")}" } }
                .getOrElse { it.javaClass.simpleName }
        }
        assertEquals(
            "THE POINT: FREQ=DAILY from the 8th, both",
            listOf("20250108 FREQ=DAILY", "20250108 FREQ=DAILY"),
            listOf(cut(late, "20250108T090000"), cut(listed, "20250108T150000")),
        )
    }

    @Test
    fun `a date's exclusion carried onto a reading the clocks skip is named at the series' reading`() {
        // Sundays at 00:00 London from 5 January 2025, excluding the date 30
        // March, which names that day's 00:00; moved to 01:00: the exclusion
        // at 01:00 that day, as the series names it, not the 02:00 the instant
        // reads once the clocks go forward.
        val tree = listOf(series(LONDON, "20250105T000000", "FREQ=WEEKLY;BYDAY=SU", property("EXDATE", "20250330", "VALUE", "DATE")))
        assertEquals(
            "THE POINT: 20250330T010000",
            listOf(property("EXDATE", "20250330T010000", "TZID", LONDON)),
            saved(tree, LONDON) { shifted(it, 3_600).copy(reading = Reading()) }[0].all("EXDATE"),
        )
    }

    @Test
    fun `a series made all day drops a date it lists that an exclusion cancels, with the exclusion`() {
        // Mondays at 09:00 London from 7 September 2026, Monday the 21st also
        // listed at 15:00 and that 15:00 excluded, as deleting it alone leaves
        // it; made all day where it is: neither written, so the 21st keeps its
        // day. Listed and excluded at 09:00 instead, which excludes the rule's
        // own occurrence too: the exclusion kept, the 21st still excluded.
        val listed = { at: String ->
            listOf(series(LONDON, "20260907T090000", "FREQ=WEEKLY;BYDAY=MO", property("RDATE", at, "TZID", LONDON), property("EXDATE", at, "TZID", LONDON)))
        }
        val made = { tree: List<EventComponent> ->
            saved(tree, LONDON) { allday(it, LocalDate.of(2026, 9, 7)) }[0].let { listOf(values(it, "RDATE"), values(it, "EXDATE")) }
        }
        assertEquals(
            "THE POINT: neither; the exclusion alone",
            listOf(listOf(emptyList<String>(), emptyList<String>()), listOf(emptyList<String>(), listOf("20260921"))),
            listOf(made(listed("20260921T150000")), made(listed("20260921T090000"))),
        )
    }

    @Test
    fun `a move of a series holding two copies of one override is not refused`() {
        // Mondays at 10:00 London from 7 September 2026, the 21st's override,
        // at 14:00, stored twice, as another client may leave it; moved a day
        // for all events: written, the copies on Tuesday the 22nd.
        val tree = listOf(
            series(LONDON, "20260907T100000", "FREQ=WEEKLY;BYDAY=MO"),
            late(LONDON, "20260921T100000", "20260921T140000"),
            late(LONDON, "20260921T100000", "20260921T140000"),
        )
        val written = runCatching { saved(tree, LONDON) { advanced(it, 1) } }
        assertEquals(
            "THE POINT: written, both on the 22nd",
            listOf("FREQ=WEEKLY;BYDAY=TU", listOf("20260922T100000", "20260922T100000")),
            written.getOrNull()?.let { listOf(it[0].value("RRULE"), it.drop(1).map { override -> override.value("RECURRENCE-ID") }) } ?: written.exceptionOrNull()?.javaClass?.simpleName,
        )
    }

    @Test
    fun `a move within the day of a series whose rule does not give its start keeps the rule's days`() {
        // Monthly on Mondays and Wednesdays at 09:00 London written from
        // Sunday 5 January 2025, 13 January's moved to 10:00: BYDAY=MO,WE
        // still, from the first occurrence, 6 January, at 10:00. On the first
        // and third Mondays, 6 January's moved so: kept, not refused. Friday
        // the 13th from Wednesday 1 January, 13 June's moved so: kept, from 13
        // June. At 09:00 by BYHOUR=9 from 23:00 on Sunday the 5th, 13
        // January's moved so: kept, not refused for the start's 23:00 moving
        // past midnight, nor turned to Tuesdays and Thursdays.
        val rule = { start: String, time: String, at: String, written: String ->
            val tree = timed(start, written, time)
            runCatching { components(retimed(tree, at, at.take(9) + "100000"), tree, Scope.ALL, LONDON)[0].let { "${it.value("DTSTART")} ${it.value("RRULE")}" } }
                .getOrElse { it.javaClass.simpleName }
        }
        assertEquals(
            "THE POINT: the days as written",
            listOf(
                "20250106T100000 FREQ=MONTHLY;BYDAY=MO,WE",
                "20250106T100000 FREQ=MONTHLY;BYDAY=1MO,3MO",
                "20250613T100000 FREQ=MONTHLY;BYDAY=FR;BYMONTHDAY=13",
                "20250106T100000 FREQ=MONTHLY;BYDAY=MO,WE;BYHOUR=10",
            ),
            listOf(
                rule("20250105", "090000", "20250113T090000", "FREQ=MONTHLY;BYDAY=MO,WE"),
                rule("20250105", "090000", "20250106T090000", "FREQ=MONTHLY;BYDAY=1MO,3MO"),
                rule("20250101", "090000", "20250613T090000", "FREQ=MONTHLY;BYDAY=FR;BYMONTHDAY=13"),
                rule("20250105", "230000", "20250113T090000", "FREQ=MONTHLY;BYDAY=MO,WE;BYHOUR=9"),
            ),
        )
    }

    @Test
    fun `a time move of a daily or weekly series whose rule does not give its start is judged from the occurrence moved`() {
        // Mondays at 09:00 by BYHOUR=9 written from 23:00 on Sunday 12 January
        // 2025, 13 January's moved to 10:00 for all events, in the editor and
        // by a drag: BYHOUR=10 from that Monday at 10:00, the first
        // occurrence's image, not refused for the start's 23:00 moving past
        // midnight. Daily at 09:00 written from 12:00 on 6 January, the 8th's
        // moved so: from the 7th at 10:00; written from 23:00 on 5 January,
        // the 13th's: from the 6th at 10:00, not 00:00.
        val written = { form: EventForm, series: List<EventComponent> ->
            runCatching { components(form, series, Scope.ALL, LONDON)[0].let { "${it.value("DTSTART")} ${it.value("RRULE")}" } }.getOrElse { it.javaClass.simpleName }
        }
        val weekly = timed("20250112", "FREQ=WEEKLY;BYDAY=MO;BYHOUR=9", "230000")
        val noon = timed("20250106", "FREQ=DAILY;BYHOUR=9", "120000")
        val late = timed("20250105", "FREQ=DAILY;BYHOUR=9", "230000")
        val base = draft(weekly[0], LONDON)
        val dragged = org.mochios.calendars.ui.editor.dropped(
            base,
            org.mochios.calendars.ui.editor.drafted(weekly[0], london("20250113T090000"), LONDON),
            london("20250113T100000"),
            base.finish - base.start,
        )
        assertEquals(
            "THE POINT: from the first occurrence's image, not refused",
            listOf(
                "20250113T100000 FREQ=WEEKLY;BYDAY=MO;BYHOUR=10",
                "20250113T100000 FREQ=WEEKLY;BYDAY=MO;BYHOUR=10",
                "20250107T100000 FREQ=DAILY;BYHOUR=10",
                "20250106T100000 FREQ=DAILY;BYHOUR=10",
            ),
            listOf(
                written(retimed(weekly, "20250113T090000", "20250113T100000"), weekly),
                written(dragged, weekly),
                written(retimed(noon, "20250108T090000", "20250108T100000"), noon),
                written(retimed(late, "20250113T090000", "20250113T100000"), late),
            ),
        )
    }

    @Test
    fun `a move within the day carries dates from the occurrence moved where the rule does not give the start`() {
        // The 15th at 09:00 and 17:00 London written from 12:00 on 15 January
        // 2025, 15 February's 17:00 excluded, 20 February's 09:00 listed and 15
        // March's 09:00 made 11:00; 15 April's 09:00 moved to 10:00, in the
        // editor and by a drag: the times an hour on from the occurrence, not
        // six from the start, so the exclusion, the date and the override go
        // on naming theirs.
        val tree = listOf(
            series(
                LONDON,
                "20250115T120000",
                "FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=9,17",
                property("EXDATE", "20250215T170000", "TZID", LONDON),
                property("RDATE", "20250220T090000", "TZID", LONDON),
            ),
            replacing("20250315T090000", "20250315T110000"),
        )
        val key = london("20250415T090000")
        val base = draft(tree[0], LONDON)
        val dragged = org.mochios.calendars.ui.editor.dropped(base, org.mochios.calendars.ui.editor.drafted(tree[0], key, LONDON), london("20250415T100000"), base.finish - base.start)
        val outcome = { written: List<EventComponent> ->
            listOf(
                written[0].value("RRULE"),
                values(written[0], "EXDATE"),
                values(written[0], "RDATE"),
                written.drop(1).map { "${it.value("RECURRENCE-ID")} ${it.value("DTSTART")}" },
            )
        }
        val expected = listOf(
            "FREQ=MONTHLY;BYMONTHDAY=15;BYHOUR=10,18",
            listOf("20250215T180000"),
            listOf("20250220T100000"),
            listOf("20250315T100000 20250315T120000"),
        )
        assertEquals(
            "THE POINT: an hour on, from the occurrence, both ways",
            listOf(expected, expected),
            listOf(
                outcome(components(retimed(tree, "20250415T090000", "20250415T100000"), tree, Scope.ALL, LONDON)),
                outcome(components(dragged, tree, Scope.ALL, LONDON)),
            ),
        )
    }
}
