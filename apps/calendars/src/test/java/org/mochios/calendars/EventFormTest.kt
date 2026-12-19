// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.android.sync.CalendarsMapping
import org.mochios.android.util.Zones
import org.mochios.calendars.model.Carried
import org.mochios.calendars.model.EventDraft
import org.mochios.calendars.model.Hours
import org.mochios.calendars.model.Instants
import org.mochios.calendars.model.Repeat
import org.mochios.calendars.model.Seconds
import org.mochios.calendars.model.Zone
import org.mochios.calendars.ui.editor.EventForm
import org.mochios.calendars.ui.editor.Frequency
import org.mochios.calendars.ui.editor.Reading
import org.mochios.calendars.ui.editor.draft
import org.mochios.calendars.ui.editor.follow
import org.mochios.calendars.ui.editor.form
import org.mochios.calendars.ui.editor.kept
import org.mochios.calendars.ui.editor.lone
import org.mochios.calendars.ui.editor.moved
import org.mochios.calendars.ui.editor.picked
import org.mochios.calendars.ui.editor.recurrence
import org.mochios.calendars.ui.editor.repeat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The form as it goes to and from the server, the web's `EventDraft`: each
 * draft the server gives comes back from the form as it was, so a save that
 * changed one field changes nothing else; and the form helpers the editor
 * keeps.
 */
class EventFormTest {

    private val LONDON = "Europe/London"
    private val NEW_YORK = "America/New_York"

    /** An instant, written in UTC. */
    private fun utc(text: String) = Instant.parse(text).epochSecond

    /** 2026-09-22 10:00 in London. */
    private val TEN = 1_790_067_600L

    /** A timed draft in [zone] at each end, from [start] at [opens] to [finish] at [closes]. */
    private fun timed(
        start: String = "2026-09-22",
        opens: Int = 600,
        finish: String = start,
        closes: Int = opens + 60,
        zone: Zone = Zone(LONDON, LONDON),
    ) = EventDraft(
        title = "Stand-up",
        calendar = "c1",
        start = start,
        startTime = opens,
        finish = finish,
        finishTime = closes,
        zone = zone,
        location = "Room 1",
        colour = "#2563eb",
        url = "https://example.org",
        tentative = true,
        description = "Notes",
        original = "<p>Notes</p>",
        reminders = listOf(15.0, 60.0),
    )

    /** [draft] read into the form and sent back. */
    private fun round(draft: EventDraft, user: String = LONDON) = draft(form(draft), draft.calendar, user)

    // ---- the draft ----

    @Test
    fun `a timed draft comes back from the form as it was`() {
        val draft = timed()
        assertEquals(draft, round(draft))
        val form = form(draft)
        assertEquals(TEN, form.start)
        assertEquals(TEN + 3_600, form.finish)
        assertEquals(Reading(LocalDateTime.of(2026, 9, 22, 10, 0), LocalDateTime.of(2026, 9, 22, 11, 0)), form.reading)
    }

    @Test
    fun `a reminder of seconds another client wrote opens at the nearest minute`() {
        val read = com.google.gson.Gson().fromJson("""{"reminders": [0.5, 15]}""", EventDraft::class.java)
        assertEquals(listOf(0.5, 15.0), read.reminders)
        assertEquals(listOf(1, 15), form(timed().copy(reminders = read.reminders)).reminders)
    }

    @Test
    fun `a reminder of seconds goes back as it was held while the form still says it`() {
        val draft = timed().copy(reminders = listOf(0.5, 15.0))
        assertEquals("THE POINT: an untouched form sends the alarm as held", draft, round(draft))
        val opened = form(draft)
        assertEquals("one removed keeps the other as held", listOf(0.5), draft(opened.copy(reminders = listOf(1)), "c1", LONDON).reminders)
        assertEquals("one changed goes as the form says it", listOf(5.0, 15.0), draft(opened.copy(reminders = listOf(5, 15)), "c1", LONDON).reminders)
    }

    @Test
    fun `an end's seconds past its minute come back with it`() {
        val draft = timed().copy(seconds = Seconds(start = 30))
        assertEquals(draft, round(draft))
        assertEquals(TEN + 30, form(draft).start)
    }

    @Test
    fun `a flight's ends each come back in their own zone`() {
        // 10:00 London to 13:00 New York.
        val draft = timed(opens = 600, closes = 780, zone = Zone(LONDON, NEW_YORK))
        assertEquals(draft, round(draft))
        assertEquals("13:00 in New York, eight hours after 10:00 in London", TEN + 8 * 3_600, form(draft).finish)
    }

    @Test
    fun `an end the second time its reading comes round is held at its instant, and comes back so`() {
        // London's 01:30 on 27 October 2024 comes round twice: an hour from the
        // first, 00:30 UTC, ends at the second, 01:30 UTC.
        val draft = timed(start = "2024-10-27", opens = 90, closes = 90).copy(instants = Instants(finish = utc("2024-10-27T01:30:00Z")))
        val form = form(draft)
        assertEquals("THE POINT: the first 01:30, then the second", listOf(utc("2024-10-27T00:30:00Z"), utc("2024-10-27T01:30:00Z")), listOf(form.start, form.finish))
        assertEquals(draft, round(draft))
    }

    @Test
    fun `an instant held at another reading than the draft's is not the end's, which its reading places`() {
        val draft = timed(start = "2024-10-27", opens = 90, closes = 150).copy(instants = Instants(finish = utc("2024-10-27T01:30:00Z")))
        assertEquals(utc("2024-10-27T02:30:00Z"), form(draft).finish)
    }

    @Test
    fun `a reading the clocks skip is placed where the server places it, and sent as it reads`() {
        // 02:30 on New York's 10 March 2024, at 03:30 in summer time.
        val draft = timed(start = "2024-03-10", opens = 150, zone = Zone(NEW_YORK, NEW_YORK))
        assertEquals(utc("2024-03-10T07:30:00Z"), form(draft).start)
        assertEquals("THE POINT: still 02:30, with no instant held", draft, round(draft))
    }

    @Test
    fun `a time moved without its reading is sent as its instant reads`() {
        val form = form(timed())
        val moved = draft(form.copy(start = form.start + 1_800, finish = form.finish + 1_800), "c1", LONDON)
        assertEquals(listOf(630, 690), listOf(moved.startTime, moved.finishTime))
        assertNull(moved.instants)
    }

    @Test
    fun `a floating event and what the server said of a series' move come back as they were`() {
        val draft = timed().copy(floating = LONDON, carried = Carried("2026-09-22", "2026-10-20"))
        assertEquals(draft, round(draft))
    }

    @Test
    fun `an all-day draft comes back as its days, read in the user's zone`() {
        val draft = timed(start = "2026-09-22", finish = "2026-09-23", opens = 0, closes = 0, zone = Zone(LONDON, LONDON)).copy(allday = true)
        val form = form(draft)
        assertTrue(form.allday)
        assertEquals(LocalDate.of(2026, 9, 24).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond(), form.finish)
        assertEquals(draft, round(draft))
        // Made all day from a flight, its days are the user's, as the web's switch makes them.
        val flight = form(timed(zone = Zone(LONDON, NEW_YORK))).copy(allday = true, start = form.start, finish = form.finish, reading = Reading())
        assertEquals(Zone("Asia/Tokyo", "Asia/Tokyo"), draft(flight, "c1", "Asia/Tokyo").zone)
    }

    @Test
    fun `a blank zone is sent as the user's`() {
        val form = EventForm(title = "Call", start = TEN, finish = TEN + 1_800)
        val sent = draft(form, "c1", NEW_YORK)
        assertEquals(Zone(NEW_YORK, NEW_YORK), sent.zone)
        assertEquals(listOf("2026-09-22", 300), listOf(sent.start, sent.startTime))
    }

    @Test
    fun `a repeat comes back as it was, a rule the settings cannot say kept and marked so`() {
        val rule = "FREQ=MONTHLY;BYDAY=2TU"
        val read = Repeat(frequency = "monthly", rule = rule)
        val recurrence = recurrence(read)
        assertEquals(Frequency.MONTHLY, recurrence.frequency)
        assertFalse(recurrence.expressible)
        assertEquals(read, repeat(recurrence))
        val weekly = Repeat(frequency = "weekly", interval = 2, weekdays = listOf(1, 3), ending = "until", until = "2026-12-31", week = "SU", rule = "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE;UNTIL=20261231;WKST=SU")
        assertTrue(recurrence(weekly).expressible)
        assertEquals(0, recurrence(weekly).week)
        assertEquals(weekly, repeat(recurrence(weekly)))
        // Changed in the settings, the rule goes, and the server builds one from them.
        assertEquals("", repeat(recurrence(weekly).copy(rule = null, interval = 3)).rule)
    }

    @Test
    fun `one occurrence copied alone has no repeat`() {
        val draft = timed().copy(repeat = Repeat(frequency = "daily", rule = "FREQ=DAILY"))
        assertEquals(Repeat(), lone(draft).repeat)
        assertEquals(draft.copy(repeat = Repeat()), lone(draft))
    }

    @Test
    fun `the form a save goes on as keeps each field typed into while it was made`() {
        val sent = timed()
        // The server moved the series' weekdays; the title was typed meanwhile.
        val next = sent.copy(repeat = Repeat(frequency = "weekly", weekdays = listOf(3), rule = "FREQ=WEEKLY;BYDAY=WE"), startTime = 660, finishTime = 720)
        val now = sent.copy(title = "Stand-up, moved")
        assertEquals(next.copy(title = "Stand-up, moved"), kept(now, sent, next))
        assertEquals(next, kept(sent, sent, next))
    }

    // ---- the form helpers ----

    @Test
    fun `the finish zone follows the start zone while the two are equal, and stops once set apart`() {
        assertEquals(Zone(NEW_YORK, NEW_YORK), follow(Zone(LONDON, LONDON), NEW_YORK))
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
    fun `a time moved to another zone keeps its clock reading, placed where the server places it`() {
        // 10:00 London on the 22nd reads 10:00 New York five hours later.
        assertEquals(TEN + 5 * 3600, moved(TEN, LONDON, NEW_YORK))
        assertEquals(TEN, moved(TEN, LONDON, LONDON))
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
    fun `days picked whose working hours the clocks skip or read twice begin where the server places them`() {
        // Working hours from 02:00 on New York's 10 March and from 01:00 on
        // London's 27 October.
        val now = LocalDateTime.of(2026, 1, 1, 12, 0)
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
}
