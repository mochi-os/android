// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.Zone
import org.mochios.calendars.navigation.CalendarsApp
import org.mochios.calendars.ui.router.CalendarsSection
import org.mochios.calendars.ui.router.calendarsView
import org.mochios.calendars.ui.router.sharedView
import org.junit.Assert.assertNull

/**
 * The token the router stores and reads back, and the routes the module
 * navigates by.
 */
class CalendarsRouterTest {

    @Test
    fun `every view the app offers resolves to itself`() {
        for (view in CalendarsSection.ALL) {
            assertEquals(view, calendarsView(view))
        }
    }

    @Test
    fun `nothing stored opens on the default view`() {
        assertEquals(CalendarsSection.MONTH, CalendarsSection.DEFAULT)
        assertEquals(CalendarsSection.DEFAULT, calendarsView(""))
    }

    /**
     * A token a later release wrote, or one that never was a view, must not
     * open the app on a screen that does not exist.
     */
    @Test
    fun `an unknown token falls back rather than opening on nothing`() {
        assertEquals(CalendarsSection.DEFAULT, calendarsView("agenda"))
        assertEquals(CalendarsSection.DEFAULT, calendarsView("Month"))
        assertEquals(CalendarsSection.DEFAULT, calendarsView("__all__"))
    }

    /** The tokens are the same names the server's `view` preference uses. */
    @Test
    fun `a view chosen here is saved as the one a new device opens on`() {
        val request = sharedView(CalendarsSection.WEEK, CalendarsSection.MONTH)
        assertEquals(CalendarsSection.WEEK, request?.view)
        assertNull("nothing else is sent, so no other preference changes", request?.calendar)
        assertNull(request?.hours)
    }

    @Test
    fun `the view already saved, or no view at all, is not sent`() {
        assertNull(sharedView(CalendarsSection.MONTH, CalendarsSection.MONTH))
        assertNull(sharedView("agenda", CalendarsSection.MONTH))
    }

    @Test
    fun `the view tokens are the server's own`() {
        assertEquals(
            listOf("day", "week", "multiweek", "month", "list"),
            CalendarsSection.ALL,
        )
    }

    @Test
    fun `every route is under the module's own prefix, so nothing collides in the host`() {
        val routes = listOf(
            CalendarsApp.HOME,
            CalendarsApp.CREATE,
            CalendarsApp.SUBSCRIBE,
            CalendarsApp.DEVICES,
            CalendarsApp.EVENT_NEW,
            CalendarsApp.EVENT_EDIT,
            CalendarsApp.newEvent(0),
            CalendarsApp.event("event-1", 1_790_067_600)!!,
            CalendarsApp.settings("calendar-1")!!,
            CalendarsApp.copyOccurrence(Instance(summary = "Tea")),
        )
        for (route in routes) {
            assertTrue(route, route.startsWith("calendars/"))
        }
    }

    @Test
    fun `an event route carries its id and the occurrence it was opened at`() {
        assertEquals("calendars/events/edit/event-1?occurrence=0", CalendarsApp.event("event-1"))
        assertEquals(
            "calendars/events/edit/event-1?occurrence=1790067600",
            CalendarsApp.event("event-1", 1_790_067_600),
        )
        assertEquals("calendars/events/new?start=0", CalendarsApp.newEvent())
    }

    /** An id is one path segment, escaped, and one no segment can carry opens nothing. */
    @Test
    fun `an id is escaped as one segment of the editor's and the settings' routes`() {
        assertEquals("calendars/events/edit/a%2Fb%3Fc%23d?occurrence=0", CalendarsApp.event("a/b?c#d"))
        assertEquals("calendars/calendar/a%2Fb%3Fc%23d/settings", CalendarsApp.settings("a/b?c#d"))
        for (id in listOf("", ".", "..")) {
            assertNull(id, CalendarsApp.event(id))
            assertNull(id, CalendarsApp.settings(id))
            assertNull(id, CalendarsApp.event(Instance(event = id, start = 5)))
        }
    }

    /** A moved occurrence opens at the occurrence its override replaces, which the listing names. */
    @Test
    fun `an occurrence opens at the one its override replaces`() {
        val moved = Instance(event = "event-1", start = 1_790_172_000, recurring = true, exception = true, replaced = 1_790_067_600)
        assertEquals("calendars/events/edit/event-1?occurrence=1790067600", CalendarsApp.event(moved))
        assertEquals(
            "calendars/events/edit/event-1?occurrence=1790067600",
            CalendarsApp.event(Instance(event = "event-1", start = 1_790_067_600, recurring = true)),
        )
        assertEquals("calendars/events/edit/event-1?occurrence=0", CalendarsApp.event(Instance(event = "event-1", start = 5)))
    }

    /**
     * An occurrence an override for this and future occurrences governs
     * names that override and where it is listed; an override's own does not.
     */
    @Test
    fun `a governed occurrence names its override and where it is listed`() {
        val governed = Instance(
            event = "event-1", start = 1_790_175_600, recurring = true, exception = true,
            replaced = 1_790_172_000, override = 1_789_912_800,
        )
        assertEquals(
            "calendars/events/edit/event-1?occurrence=1790172000&override=1789912800&listed=1790175600",
            CalendarsApp.event(governed),
        )
        assertEquals(
            "calendars/events/edit/event-1?occurrence=1789912800",
            CalendarsApp.event(governed.copy(start = 1_789_916_400, replaced = 1_789_912_800)),
        )
        val day = Instance(
            event = "event-1", start = 1_790_118_000, allday = true, date = "2026-10-08", recurring = true,
            exception = true, replaced = 1_790_031_600, override = 1_789_772_400,
        )
        assertEquals(
            "an all-day one is placed at the UTC midnight of its date",
            "calendars/events/edit/event-1?occurrence=1790031600&override=1789772400&listed=1791417600",
            CalendarsApp.event(day),
        )
    }

    /**
     * An occurrence the listing gives the reading its zone skips opens with
     * that reading; an override's is its own start's, not its occurrence's.
     */
    @Test
    fun `an occurrence opens with the reading the listing gives it`() {
        val skipped = Instance(event = "event-1", start = 1_710_055_800, recurring = true, reading = "20240310T023000")
        assertEquals(
            "calendars/events/edit/event-1?occurrence=1710055800&reading=20240310T023000",
            CalendarsApp.event(skipped),
        )
        assertEquals(
            "calendars/events/edit/event-1?occurrence=1709965800",
            CalendarsApp.event(skipped.copy(exception = true, replaced = 1_709_965_800)),
        )
        assertTrue(CalendarsApp.EVENT_EDIT.contains("&reading={reading}"))
    }

    /**
     * An all-day occurrence opens with the date the listing gives it, which
     * its start need not read on where the clocks skip that whole day; an
     * override moved off its occurrence's date has its own date, not that
     * one's.
     */
    @Test
    fun `an all-day occurrence opens with the date the listing gives it`() {
        // Kiritimati's 31 December 1994, whose midnight is the 1st's.
        val day = Instance(event = "event-1", start = 788_868_000, allday = true, date = "1994-12-31", recurring = true)
        assertEquals("calendars/events/edit/event-1?occurrence=788868000&date=1994-12-31", CalendarsApp.event(day))
        assertEquals(
            "calendars/events/edit/event-1?occurrence=788868000",
            CalendarsApp.event(day.copy(start = 789_127_200, date = "1995-01-04", exception = true, replaced = 788_868_000)),
        )
        assertTrue(CalendarsApp.EVENT_EDIT.contains("&date={date}"))
    }

    /**
     * An occurrence with no stored event travels in the route itself, so
     * every character its text can hold has to survive the query string.
     */
    @Test
    fun `a copy of an occurrence with no stored event carries the occurrence itself, encoded`() {
        val instance = Instance(
            event = "birthday-1",
            summary = "Tea & cake",
            location = "Café",
            description = "Line one\nline two",
            start = 1,
            finish = 2,
            allday = true,
            date = "2026-09-16",
            zone = Zone("Europe/London", ""),
        )
        assertEquals(
            "calendars/events/new?source=occurrence&start=1&finish=2&allday=1&date=2026-09-16" +
                "&summary=Tea%20%26%20cake&location=Caf%C3%A9&description=Line%20one%0Aline%20two" +
                "&zones=Europe%2FLondon%2C",
            CalendarsApp.copyOccurrence(instance),
        )
        val timed = Instance(summary = "Call", start = 3, finish = 4)
        assertEquals(
            "calendars/events/new?source=occurrence&start=3&finish=4&allday=0&date=" +
                "&summary=Call&location=&description=&zones=%2C",
            CalendarsApp.copyOccurrence(timed),
        )
    }

    /** A parameter the pattern does not name would be dropped on the way to the editor. */
    @Test
    fun `every parameter a copy route carries is one the new-event pattern names`() {
        val routes = listOf(
            CalendarsApp.copyOccurrence(Instance(summary = "Tea", date = "2026-09-16", zone = Zone("a", "b"))),
        )
        for (route in routes) {
            assertEquals("calendars/events/new", route.substringBefore('?'))
            for (parameter in route.substringAfter('?').split('&').map { it.substringBefore('=') }) {
                assertTrue(
                    parameter,
                    CalendarsApp.EVENT_NEW.contains("?$parameter={$parameter}") ||
                        CalendarsApp.EVENT_NEW.contains("&$parameter={$parameter}"),
                )
            }
        }
        assertEquals("calendars/events/new?start=0", CalendarsApp.newEvent())
    }

    /**
     * The two editor routes must not both match one URL: an event whose id
     * happened to be "new" would otherwise be swallowed by the new-event
     * route, and the nav graph would be left choosing between them.
     */
    @Test
    fun `the new-event route cannot be confused with the edit route`() {
        assertTrue(CalendarsApp.newEvent().startsWith("calendars/events/new"))
        assertTrue(CalendarsApp.event("new")!!.startsWith("calendars/events/edit/"))
        assertEquals(
            "the two patterns differ before their first argument",
            "calendars/events/new",
            CalendarsApp.EVENT_NEW.substringBefore('?'),
        )
        assertEquals(
            "calendars/events/edit/{event}",
            CalendarsApp.EVENT_EDIT.substringBefore('?'),
        )
    }
}
