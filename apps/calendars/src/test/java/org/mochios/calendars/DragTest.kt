// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.Zone
import org.mochios.calendars.ui.calendar.Cut
import org.mochios.calendars.ui.calendar.Dwell
import org.mochios.calendars.ui.calendar.PAGE_HOLD
import org.mochios.calendars.ui.calendar.Preview
import org.mochios.calendars.ui.calendar.edge
import org.mochios.calendars.ui.calendar.at
import org.mochios.calendars.ui.calendar.dropped
import org.mochios.calendars.ui.calendar.lands
import org.mochios.calendars.ui.calendar.moved
import org.mochios.calendars.ui.calendar.resized
import org.mochios.calendars.ui.calendar.snap
import org.mochios.calendars.ui.calendar.stepped
import org.mochios.calendars.ui.calendar.takes
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Where a dragged block lands: on the quarter hour, inside the day, and at
 * the instants that reads as by the clock the block is placed by.
 */
class DragTest {

    private val LONDON: ZoneId = ZoneId.of("Europe/London")
    private val NEW_YORK: ZoneId = ZoneId.of("America/New_York")

    private fun clock(zone: ZoneId, year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toEpochSecond()

    private val MONDAY = LocalDate.of(2026, 9, 21)
    private val TUESDAY = LocalDate.of(2026, 9, 22)

    /** 10:00 to 11:30 London on the Monday. */
    private val meeting = Instance(
        start = clock(LONDON, 2026, 9, 21, 10),
        finish = clock(LONDON, 2026, 9, 21, 11, 30),
        zone = Zone("Europe/London", "Europe/London"),
    )

    // ---- the snap ----

    @Test
    fun `a time snaps to the nearest quarter hour`() {
        assertEquals(10f, snap(10f + 7 / 60f), 0.0001f)
        assertEquals(10.25f, snap(10f + 8 / 60f), 0.0001f)
        assertEquals(10.5f, snap(10.49f), 0.0001f)
    }

    @Test
    fun `a moved block keeps its length and lands on the grid`() {
        // Ten o'clock carried 47 minutes down: 10:45, still an hour and a half.
        assertEquals(Cut(10.75f, 12.25f), moved(Cut(10f, 11.5f), 47 / 60f))
        assertEquals(Cut(9.5f, 11f), moved(Cut(10f, 11.5f), -0.5f))
    }

    @Test
    fun `a moved block stops at the day's ends`() {
        assertEquals(Cut(22.5f, 24f), moved(Cut(10f, 11.5f), 13f))
        assertEquals(Cut(0f, 1.5f), moved(Cut(10f, 11.5f), -12f))
    }

    @Test
    fun `a resized block ends on the grid and no nearer the start than a quarter hour`() {
        assertEquals(Cut(10f, 12.25f), resized(Cut(10f, 11.5f), 12.3f))
        assertEquals(Cut(10f, 10.25f), resized(Cut(10f, 11.5f), 9f))
        assertEquals(Cut(10f, 24f), resized(Cut(10f, 11.5f), 30f))
    }

    // ---- the instants ----

    @Test
    fun `hours from midnight read by the clock in the zone`() {
        assertEquals(clock(LONDON, 2026, 9, 21, 10, 45), at(MONDAY, 10.75f, LONDON))
        assertEquals(clock(LONDON, 2026, 9, 21, 10, 20), at(MONDAY, 620 / 60f, LONDON))
        assertEquals(TUESDAY.atStartOfDay(LONDON).toEpochSecond(), at(MONDAY, 24f, LONDON))
    }

    // ---- a drop on a time the clocks skip or read twice ----
    //
    // Each is placed where the server places it, as RFC 5545 says: New
    // York's skipped 02:30 on 10 March 2024 after the gap, at 03:30 in
    // summer time, and Havana's skipped midnight that day at 01:00; London's
    // 01:30 on 27 October 2024, which comes round twice, and Amman's
    // midnight on 30 October 2020, which comes round twice, the first time,
    // in summer time.

    private val HAVANA: ZoneId = ZoneId.of("America/Havana")
    private val AMMAN: ZoneId = ZoneId.of("Asia/Amman")

    /** An instant, written in UTC. */
    private fun utc(text: String) = java.time.Instant.parse(text).epochSecond

    @Test
    fun `a drop on a time the clocks skip or read twice lands where the server places it`() {
        assertEquals(
            "THE POINT: an hour on in New York, summer time in London, the midnights as the server reads them",
            listOf(
                utc("2024-03-10T07:30:00Z"),
                utc("2024-10-27T00:30:00Z"),
                utc("2024-03-10T05:00:00Z"),
                utc("2020-10-29T21:00:00Z"),
            ),
            listOf(
                at(LocalDate.of(2024, 3, 10), 2.5f, NEW_YORK),
                at(LocalDate.of(2024, 10, 27), 1.5f, LONDON),
                at(LocalDate.of(2024, 3, 9), 24f, HAVANA),
                at(LocalDate.of(2020, 10, 29), 24f, AMMAN),
            ),
        )
    }

    @Test
    fun `an end a chip carries a day onto a time the clocks skip or read twice lands where the server places it`() {
        assertEquals(
            "THE POINT: 03:30 in New York's summer time, and London's 01:30 in summer time",
            listOf(utc("2024-03-10T07:30:00Z"), utc("2024-10-27T00:30:00Z")),
            listOf(stepped(clock(NEW_YORK, 2024, 3, 9, 2, 30), 1, NEW_YORK), stepped(clock(LONDON, 2024, 10, 26, 1, 30), 1, LONDON)),
        )
    }

    @Test
    fun `a block dropped on a time the clocks skip names the reading it was dropped on`() {
        // A 09:00 block on Saturday 9 March 2024 dropped on 02:30 on Sunday
        // the 10th, which New York's clocks skip: the instant reads 03:30.
        val nine = clock(NEW_YORK, 2024, 3, 9, 9)
        val shift = Instance(event = "e1", start = nine, finish = nine + 3_600)
        assertEquals(
            "THE POINT: 02:30 as dropped, not the 03:30 its instant reads",
            listOf(java.time.LocalDateTime.of(2024, 3, 10, 2, 30), null),
            listOf(
                lands(shift, LocalDate.of(2024, 3, 9), Cut(9f, 10f), LocalDate.of(2024, 3, 10), Cut(2.5f, 3.5f), NEW_YORK, resize = false),
                lands(shift, LocalDate.of(2024, 3, 9), Cut(9f, 10f), LocalDate.of(2024, 3, 9), Cut(9f, 11f), NEW_YORK, resize = true),
            ),
        )
    }

    @Test
    fun `a move carries the occurrence by as far as the block moved, to another day too`() {
        val (start, finish) = dropped(
            meeting, MONDAY, Cut(10f, 11.5f), TUESDAY, Cut(11.25f, 12.75f), LONDON, LONDON, resize = false,
        )
        assertEquals(clock(LONDON, 2026, 9, 22, 11, 15), start)
        assertEquals(clock(LONDON, 2026, 9, 22, 12, 45), finish)
    }

    @Test
    fun `a move of a block standing for part of an occurrence moves the whole occurrence`() {
        // Sunday 23:00 to Monday 01:00 stands on the Monday as 00:00 to 01:00.
        val late = meeting.copy(
            start = clock(LONDON, 2026, 9, 20, 23),
            finish = clock(LONDON, 2026, 9, 21, 1),
        )
        val (start, finish) = dropped(late, MONDAY, Cut(0f, 1f), MONDAY, Cut(2f, 3f), LONDON, LONDON, resize = false)
        assertEquals(clock(LONDON, 2026, 9, 21, 1), start)
        assertEquals(clock(LONDON, 2026, 9, 21, 3), finish)
    }

    @Test
    fun `a resize leaves the start alone and ends where the bottom is`() {
        val (start, finish) = dropped(meeting, MONDAY, Cut(10f, 11.5f), MONDAY, Cut(10f, 12f), LONDON, LONDON, resize = true)
        assertEquals(meeting.start, start)
        assertEquals(clock(LONDON, 2026, 9, 21, 12), finish)
    }

    @Test
    fun `a block placed by another clock moves by that clock`() {
        // 10:00 New York, drawn at 10:00 with events in their own zones,
        // carried to 11:00 on the same column: an hour later in New York.
        val abroad = meeting.copy(
            start = clock(NEW_YORK, 2026, 9, 21, 10),
            finish = clock(NEW_YORK, 2026, 9, 21, 11),
            zone = Zone("America/New_York", "America/New_York"),
        )
        val (start, _) = dropped(abroad, MONDAY, Cut(10f, 11f), MONDAY, Cut(11f, 12f), NEW_YORK, NEW_YORK, resize = false)
        assertEquals(clock(NEW_YORK, 2026, 9, 21, 11), start)
    }

    // ---- what a move takes ----

    /**
     * "This event" moved the 21st's occurrence onto the 22nd's start: a move
     * of the override takes it alone, and a move of the 22nd's own
     * occurrence leaves the override where it is.
     */
    @Test
    fun `a move of one occurrence takes it by its identity, not by its start`() {
        val own = meeting.copy(event = "e1", start = clock(LONDON, 2026, 9, 22, 10), recurring = true)
        val moved = own.copy(exception = true, replaced = clock(LONDON, 2026, 9, 21, 10))
        assertTrue(takes(moved, moved))
        assertFalse(takes(moved, own))
        assertFalse(takes(own, moved))
    }

    @Test
    fun `a move of an event that does not repeat takes its one occurrence`() {
        val single = meeting.copy(event = "e2")
        assertTrue(takes(single, single.copy(start = single.start + 3_600)))
        assertFalse(takes(single, single.copy(event = "e3")))
    }

    @Test
    fun `a move of a series takes the occurrence dragged alone, leaving the rest for the server to place`() {
        val first = meeting.copy(event = "e1", recurring = true)
        val later = first.copy(start = first.start + 86_400)
        assertTrue(takes(first, first))
        assertFalse("THE POINT: the next stays where it is listed until listed again", takes(first, later))
    }

    // ---- turning the page at the side ----

    @Test
    fun `a page turns once the finger has rested at the side for the hold, then again each hold`() {
        val dwell = Dwell()
        assertEquals(0, dwell.step(1, 1_000))
        assertEquals(0, dwell.step(1, 1_000 + PAGE_HOLD - 1))
        assertEquals(1, dwell.step(1, 1_000 + PAGE_HOLD))
        assertEquals(0, dwell.step(1, 1_000 + PAGE_HOLD + 10))
        assertEquals(1, dwell.step(1, 1_000 + 2 * PAGE_HOLD))
    }

    @Test
    fun `leaving the side or crossing to the other starts the count again`() {
        val dwell = Dwell()
        dwell.step(1, 0)
        assertEquals(0, dwell.step(0, 300))
        assertEquals(0, dwell.step(1, 400))
        assertEquals(0, dwell.step(1, 400 + PAGE_HOLD - 1))
        assertEquals(0, dwell.step(-1, 400 + PAGE_HOLD))
        assertEquals(-1, dwell.step(-1, 400 + 2 * PAGE_HOLD))
    }

    @Test
    fun `the first day's side pages back, the last day's forward, and the gutter counts as the first side`() {
        // Left to right: days run from 52 to 400.
        assertEquals(-1, edge(60f, 52f, 400f, 28f))
        assertEquals(-1, edge(20f, 52f, 400f, 28f))
        assertEquals(0, edge(200f, 52f, 400f, 28f))
        assertEquals(1, edge(390f, 52f, 400f, 28f))
        // Right to left: the first day is on the right.
        assertEquals(-1, edge(390f, 348f, 0f, 28f))
        assertEquals(1, edge(10f, 348f, 0f, 28f))
    }

    // ---- what a move draws ----

    /**
     * A listing that holds what a move of a series wrote, read before the
     * move's preview lets go, draws the occurrence dragged once: where the
     * listing has it there, under its own event or one the answer says the
     * move made, the preview draws it no second time.
     */
    @Test
    fun `a series move's preview gives way to a listing that holds the occurrence where it put it`() {
        val first = meeting.copy(event = "e1", recurring = true)
        val moved = first.copy(start = first.start + 3_600, finish = first.finish + 3_600, readonly = true, mark = "e1:moved:1")
        val preview = Preview(covers = { occurrence -> takes(first, occurrence) }, placed = moved, hides = { false }, series = true)
        // Before the write, the listing has the occurrence where it was: drawn where it was dropped instead.
        assertEquals(listOf(moved), preview.over(listOf(first)))
        // The new event's occurrence where the move put it, as a listing has it.
        val made = first.copy(event = "e3", start = moved.start, finish = moved.finish)
        assertEquals("until the save is answered", 2, preview.over(listOf(made)).size)
        preview.made = setOf("e3")
        assertEquals("THE POINT: drawn once, as the listing draws it", listOf(made), preview.over(listOf(made)))
        // The series moved whole keeps its event, at the occurrence's new place in it.
        val whole = first.copy(start = moved.start, finish = moved.finish, replaced = null)
        assertEquals(listOf(whole), preview.over(listOf(whole)))
    }

    /** One occurrence moved alone keeps its identity, so the preview stands for it whatever the listing holds. */
    @Test
    fun `a preview of one occurrence draws it where it was dropped over the listing's copy of it`() {
        val first = meeting.copy(event = "e1", recurring = true)
        val moved = first.copy(start = first.start + 3_600, finish = first.finish + 3_600, exception = true, replaced = first.start)
        val preview = Preview(covers = { occurrence -> takes(first, occurrence) }, placed = moved, hides = { false })
        assertEquals(listOf(moved), preview.over(listOf(first)))
        assertEquals(listOf(moved), preview.over(listOf(moved)))
    }

    @Test
    fun `a block at the second time an hour comes round dragged within it lands there, where it is written`() {
        // An event at London's second 01:00 on 27 October 2024, 01:00 GMT,
        // dragged half an hour on: the grid drops it at the second 01:30,
        // 01:30 GMT, on the reading 01:30.
        val held = java.time.Instant.parse("2024-10-27T01:00:00Z").epochSecond
        val instance = Instance(event = "e1", start = held, finish = held + 3_600)
        val day = LocalDate.of(2024, 10, 27)
        val (start, _) = dropped(instance, day, Cut(1f, 2f), day, Cut(1.5f, 2.5f), LONDON, LONDON, false)
        val reading = lands(instance, day, Cut(1f, 2f), day, Cut(1.5f, 2.5f), LONDON, false)
        assertEquals(
            "THE POINT: the second 01:30, read as 01:30",
            listOf<Any?>(java.time.Instant.parse("2024-10-27T01:30:00Z").epochSecond, java.time.LocalDateTime.of(2024, 10, 27, 1, 30)),
            listOf<Any?>(start, reading),
        )
    }
}
