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
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.Repeat
import org.mochios.calendars.model.Zone
import org.mochios.calendars.ui.editor.Frequency
import org.mochios.calendars.ui.editor.copied
import org.mochios.calendars.ui.editor.draft
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * The form a copy of an occurrence with no stored event to load opens on, a
 * subscription's or a birthday, and the draft Create sends for it. A copy of
 * a stored event opens on the form the server gives ([EditorFlowTest]).
 */
class EventCopyTest {

    private val LONDON = "Europe/London"
    private val SYDNEY = "Australia/Sydney"

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0, zone: String = LONDON): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneId.of(zone)).toEpochSecond()

    private val FIRST = at(2026, 9, 16, 9)

    @Test
    fun `a read-only timed occurrence copies from the listing, in the zones it was written in`() {
        val instance = Instance(
            event = "birthday-1",
            readonly = true,
            summary = "Flight",
            location = "LHR",
            description = "BA 117",
            start = at(2026, 9, 16, 10),
            finish = at(2026, 9, 16, 15),
            zone = Zone(LONDON, "America/New_York"),
        )
        val form = copied(instance, SYDNEY, 30)
        assertEquals("Flight", form.title)
        assertEquals(at(2026, 9, 16, 10), form.start)
        assertEquals(at(2026, 9, 16, 15), form.finish)
        assertFalse(form.allday)
        assertEquals("LHR", form.location)
        assertEquals("BA 117", form.description)
        assertEquals(Zone(LONDON, "America/New_York"), form.zone)
        assertEquals(listOf(30), form.reminders)
        assertEquals(Frequency.NEVER, form.recurrence.frequency)
        // Sent as one event of its own: each end on its own clock, no repeat.
        val sent = draft(form, "c1", SYDNEY)
        assertEquals(
            listOf<Any?>("2026-09-16", 600, "2026-09-16", 10 * 60, Zone(LONDON, "America/New_York"), Repeat()),
            listOf(sent.start, sent.startTime, sent.finish, sent.finishTime, sent.zone, sent.repeat),
        )
    }

    @Test
    fun `a copy keeps an HTML description's markup, and opens on its text`() {
        val html = "Gate <b>12</b><br>Seat 2A"
        val listed = copied(Instance(summary = "Flight", description = html, start = FIRST, finish = FIRST + 3_600), SYDNEY, 15)
        assertEquals("Gate 12\nSeat 2A", listed.description)
        val sent = draft(listed, "c1", SYDNEY)
        assertEquals("Gate 12\nSeat 2A", sent.description)
        assertEquals(html, sent.original)
    }

    @Test
    fun `a read-only occurrence naming no zones reads in the user's own, the finish following the start`() {
        val bare = Instance(summary = "Call", start = FIRST, finish = FIRST + 1_800)
        assertEquals(Zone(SYDNEY, SYDNEY), copied(bare, SYDNEY, 15).zone)
        val blank = bare.copy(zone = Zone("", ""))
        assertEquals(Zone(SYDNEY, SYDNEY), copied(blank, SYDNEY, 15).zone)
        val half = bare.copy(zone = Zone(LONDON, ""))
        assertEquals(Zone(LONDON, LONDON), copied(half, SYDNEY, 15).zone)
    }

    @Test
    fun `a read-only occurrence written in UTC reads in the user's own zone, under any of UTC's names`() {
        val bare = Instance(summary = "Call", start = FIRST, finish = FIRST + 1_800)
        for (utc in listOf("UTC", "Etc/UTC")) {
            assertEquals(utc, Zone(SYDNEY, SYDNEY), copied(bare.copy(zone = Zone(utc, utc)), SYDNEY, 15).zone)
        }
        assertEquals(Zone(LONDON, SYDNEY), copied(bare.copy(zone = Zone(LONDON, "UTC")), SYDNEY, 15).zone)
    }

    @Test
    fun `a read-only all-day occurrence keeps its dates and its whole days`() {
        // Two days, the 16th and 17th, listed at the user's own midnights.
        val instance = Instance(
            summary = "Offsite",
            allday = true,
            date = "2026-09-16",
            start = at(2026, 9, 16, 0, zone = SYDNEY),
            finish = at(2026, 9, 18, 0, zone = SYDNEY),
        )
        val form = copied(instance, SYDNEY, 15)
        assertTrue(form.allday)
        val midnight = LocalDate.of(2026, 9, 16).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        assertEquals(midnight, form.start)
        assertEquals(midnight + 2 * 86_400, form.finish)
        // Sent as its first and last days, read in the user's zone.
        val sent = draft(form, "c1", SYDNEY)
        assertEquals(listOf("2026-09-16", "2026-09-17"), listOf(sent.start, sent.finish))
        assertEquals(Zone(SYDNEY, SYDNEY), sent.zone)
        assertNull(sent.instants)
    }
}
