// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.sync

import android.provider.CalendarContract.Events
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The calendar mapping in both directions: what the server sends becomes the
 * provider's rows, and what the provider holds becomes the tree the server
 * stores. The epoch values are worked out with `java.time` rather than by the
 * mapping, so a parser that drifts is caught rather than confirmed.
 */
class CalendarsMappingTest {

    private val LONDON = "Europe/London"

    /** 2026-09-22 10:00 in London, which is British Summer Time. */
    private val TEN = 1_790_067_600_000L
    private val ELEVEN = 1_790_071_200_000L

    /** 2026-09-29 10:00 in London, the week after. */
    private val NEXT = 1_790_672_400_000L

    /** 2026-09-25 and 2026-09-27, UTC midnight, as an all-day row is stored. */
    private val FRIDAY = 1_790_294_400_000L
    private val SUNDAY = 1_790_467_200_000L

    private fun timed(
        rrule: String? = null,
        alarm: Int? = null,
        extra: List<EventProperty> = emptyList(),
        description: String = "Every Tuesday",
    ) = EventComponent(
        name = "VEVENT",
        properties = listOfNotNull(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Stand-up"),
            property("LOCATION", "The kitchen"),
            property("DESCRIPTION", description),
            property("DTSTART", "20260922T100000", "TZID", LONDON),
            property("DTEND", "20260922T110000", "TZID", LONDON),
            rrule?.let { property("RRULE", it) },
        ) + extra,
        components = alarm?.let { listOf(CalendarsMapping.alarm(it, "Stand-up")) }.orEmpty(),
    )

    private fun allday() = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-2@mochi"),
            property("SUMMARY", "Conference"),
            property("DTSTART", "20260925", "VALUE", "DATE"),
            property("DTEND", "20260927", "VALUE", "DATE"),
        ),
    )

    private fun event(vararg components: EventComponent) =
        SyncedEvent("event-1", "calendar-1", "etag-1", components.toList(), "slug-1")

    // ---- components -> provider ----

    @Test
    fun `a timed event keeps its zone and its ends`() {
        val row = CalendarsMapping.rows(event(timed()), 7).single()
        assertEquals(7L, row.values[Events.CALENDAR_ID])
        assertEquals("event-1", row.values[Events._SYNC_ID])
        assertEquals("etag-1", row.values[Events.SYNC_DATA1])
        assertEquals("event-1", row.values[Events.SYNC_DATA2])
        assertEquals("slug-1", row.values[Events.SYNC_DATA3])
        assertEquals("Stand-up", row.values[Events.TITLE])
        assertEquals("The kitchen", row.values[Events.EVENT_LOCATION])
        assertEquals("Every Tuesday", row.values[Events.DESCRIPTION])
        assertEquals(0, row.values[Events.ALL_DAY])
        assertEquals(LONDON, row.values[Events.EVENT_TIMEZONE])
        assertEquals(TEN, row.values[Events.DTSTART])
        assertEquals(ELEVEN, row.values[Events.DTEND])
        assertNull(row.values[Events.DURATION])
        assertNull(row.values[Events.ORIGINAL_SYNC_ID])
    }

    @Test
    fun `an all-day event is stored at UTC midnight`() {
        val row = CalendarsMapping.rows(event(allday()), 7).single()
        assertEquals(1, row.values[Events.ALL_DAY])
        assertEquals(CalendarsMapping.UTC, row.values[Events.EVENT_TIMEZONE])
        assertEquals(FRIDAY, row.values[Events.DTSTART])
        assertEquals(SUNDAY, row.values[Events.DTEND])
    }

    @Test
    fun `a recurring event travels as a duration, which the provider insists on`() {
        val row = CalendarsMapping.rows(event(timed(rrule = "FREQ=WEEKLY;BYDAY=TU")), 7).single()
        assertEquals("FREQ=WEEKLY;BYDAY=TU", row.values[Events.RRULE])
        assertNull(row.values[Events.DTEND])
        assertEquals("PT3600S", row.values[Events.DURATION])
    }

    @Test
    fun `an override becomes its own row pointing at the occurrence it replaces`() {
        val override = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up, moved"),
                property("RECURRENCE-ID", "20260929T100000", "TZID", LONDON),
                property("DTSTART", "20260929T140000", "TZID", LONDON),
                property("DTEND", "20260929T150000", "TZID", LONDON),
            ),
        )
        val rows = CalendarsMapping.rows(event(timed(rrule = "FREQ=WEEKLY"), override), 7)
        assertEquals(2, rows.size)
        val second = rows[1]
        assertEquals("event-1", second.values[Events.ORIGINAL_SYNC_ID])
        assertEquals(NEXT, second.values[Events.ORIGINAL_INSTANCE_TIME])
        assertEquals(CalendarsMapping.name("event-1", NEXT), second.values[Events._SYNC_ID])
        assertEquals("Stand-up, moved", second.values[Events.TITLE])
        assertEquals(0, second.values[Events.ORIGINAL_ALL_DAY])
    }

    @Test
    fun `a VALARM becomes the minutes the provider counts back`() {
        val row = CalendarsMapping.rows(event(timed(alarm = 15)), 7).single()
        assertEquals(listOf(15), row.reminders)
    }

    @Test
    fun `an alarm after the start is a negative count, and one at the time is zero`() {
        assertEquals("-PT15M", CalendarsMapping.trigger(15))
        assertEquals("PT0S", CalendarsMapping.trigger(0))
        assertEquals("PT10M", CalendarsMapping.trigger(-10))
    }

    @Test
    fun `exclusions travel as a list the provider parses`() {
        val component = timed(rrule = "FREQ=WEEKLY").let {
            it.copy(properties = it.properties + property("EXDATE", "20260929T100000", "TZID", LONDON))
        }
        val row = CalendarsMapping.rows(event(component), 7).single()
        assertEquals("20260929T090000Z", row.values[Events.EXDATE])
    }

    // ---- provider -> components ----

    @Test
    fun `a timed row comes back as the properties it came from`() {
        val row = CalendarsMapping.rows(event(timed(alarm = 15)), 7).single()
        val back = CalendarsMapping.components(listOf(row), listOf(timed(alarm = 15))).single()
        assertEquals("Stand-up", back.value("SUMMARY"))
        assertEquals("The kitchen", back.value("LOCATION"))
        assertEquals("Every Tuesday", back.value("DESCRIPTION"))
        assertEquals(TEN, CalendarsMapping.moment(back.property("DTSTART")!!))
        assertEquals(ELEVEN, CalendarsMapping.moment(back.property("DTEND")!!))
        assertEquals(LONDON, back.property("DTSTART")!!.parameter("TZID"))
        val alarm = back.components.single { it.name == "VALARM" }
        assertEquals("-PT15M", alarm.value("TRIGGER"))
    }

    @Test
    fun `an all-day row comes back as dates, not date-times`() {
        val row = CalendarsMapping.rows(event(allday()), 7).single()
        val back = CalendarsMapping.components(listOf(row), listOf(allday())).single()
        val start = back.property("DTSTART")!!
        assertTrue(CalendarsMapping.date(start))
        assertEquals("20260925", start.value)
        assertEquals("20260927", back.property("DTEND")!!.value)
    }

    /** A flight booking's description as a Google calendar writes it. */
    private val BOOKING = "Class: Economy<br>PNR: <span class=\"locator\">IQSZXC</span>"

    @Test
    fun `a description written as HTML reaches the phone as its text`() {
        val row = CalendarsMapping.rows(event(timed(description = BOOKING)), 7).single()
        assertEquals("Class: Economy\nPNR: IQSZXC", row.values[Events.DESCRIPTION])
    }

    @Test
    fun `an HTML description the phone left alone goes back as the HTML`() {
        val carried = timed(description = BOOKING)
        val row = CalendarsMapping.rows(event(carried), 7).single()
        // The phone moved the event an hour and kept the description.
        val moved = EventRow(row.values + (Events.DTSTART to NEXT), row.reminders)
        val back = CalendarsMapping.components(listOf(moved), listOf(carried)).single()
        assertEquals(BOOKING, back.value("DESCRIPTION"))
    }

    @Test
    fun `a description edited on the phone goes back as the text typed`() {
        val carried = timed(description = BOOKING)
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val edited = EventRow(row.values + (Events.DESCRIPTION to "Class: Business"), row.reminders)
        val back = CalendarsMapping.components(listOf(edited), listOf(carried)).single()
        assertEquals("Class: Business", back.value("DESCRIPTION"))
    }

    private fun enriched() = timed(
        description = "Gate 12",
        extra = listOf(property(CalendarsMapping.ALTERNATIVE, "<p>Gate <b>12</b></p>", "FMTTYPE", "text/html")),
    )

    @Test
    fun `another client's rich copy of the description stays while the phone leaves the description alone`() {
        val carried = enriched()
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val moved = EventRow(row.values + (Events.DTSTART to NEXT), row.reminders)
        val back = CalendarsMapping.components(listOf(moved), listOf(carried)).single()
        assertEquals("<p>Gate <b>12</b></p>", back.value(CalendarsMapping.ALTERNATIVE))
    }

    @Test
    fun `another client's rich copy goes once the description is edited on the phone`() {
        val carried = enriched()
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val edited = EventRow(row.values + (Events.DESCRIPTION to "Gate 14"), row.reminders)
        val back = CalendarsMapping.components(listOf(edited), listOf(carried)).single()
        assertEquals("Gate 14", back.value("DESCRIPTION"))
        assertNull(back.property(CalendarsMapping.ALTERNATIVE))
    }

    @Test
    fun `properties the phone has no column for survive an upload`() {
        val carried = timed(extra = listOf(property("ORGANIZER", "mailto:a@b.c"), property("CLASS", "PRIVATE")))
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val back = CalendarsMapping.components(listOf(row), listOf(carried)).single()
        assertEquals("mailto:a@b.c", back.value("ORGANIZER"))
        assertEquals("PRIVATE", back.value("CLASS"))
        assertEquals("uid-1@mochi", back.value("UID"))
    }

    @Test
    fun `an override comes back beside its master, with its recurrence id`() {
        val master = timed(rrule = "FREQ=WEEKLY")
        val override = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("SUMMARY", "Stand-up, moved"),
                property("RECURRENCE-ID", "20260929T100000", "TZID", LONDON),
                property("DTSTART", "20260929T140000", "TZID", LONDON),
                property("DTEND", "20260929T150000", "TZID", LONDON),
            ),
        )
        val rows = CalendarsMapping.rows(event(master, override), 7)
        val back = CalendarsMapping.components(rows, listOf(master, override))
        assertEquals(2, back.size)
        assertEquals("FREQ=WEEKLY", back[0].value("RRULE"))
        assertNotNull(back[1].property("RECURRENCE-ID"))
        assertEquals(NEXT, CalendarsMapping.moment(back[1].property("RECURRENCE-ID")!!))
    }

    @Test
    fun `an occurrence the phone cancelled becomes an exclusion on the master`() {
        val master = timed(rrule = "FREQ=WEEKLY")
        val override = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("SUMMARY", "Stand-up"),
                property("RECURRENCE-ID", "20260929T100000", "TZID", LONDON),
                property("DTSTART", "20260929T100000", "TZID", LONDON),
            ),
        )
        val rows = CalendarsMapping.rows(event(master, override), 7)
        val cancelled = listOf(rows[0], EventRow(rows[1].values, rows[1].reminders, deleted = true))
        val back = CalendarsMapping.components(cancelled, listOf(master, override))
        assertEquals(1, back.size)
        // Written in the master's own zone, which is what the rest of the
        // event is in; the moment is what has to match the occurrence.
        assertEquals(NEXT, CalendarsMapping.moment(back[0].all("EXDATE").single()))
    }

    @Test
    fun `a duration a phone app wrote without its T goes up in the form the server reads`() {
        val row = CalendarsMapping.rows(event(timed(rrule = "FREQ=WEEKLY;BYDAY=TU")), 7).single()
        fun up(duration: String) = CalendarsMapping.components(
            listOf(EventRow(row.values + (Events.DURATION to duration))),
        ).single().value("DURATION")
        assertEquals("PT3600S", up("P3600S"))
        assertEquals("PT90M", up("P90M"))
        assertEquals("PT2H", up("p2h"))
        assertEquals("P1DT3600S", up("P1D3600S"))
        assertEquals("-PT900S", up("-P900S"))
        // Already in form, or days and weeks alone: sent as they are.
        assertEquals("PT1H", up("PT1H"))
        assertEquals("P1DT2H", up("P1DT2H"))
        assertEquals("P1D", up("P1D"))
        assertEquals("P2W", up("P2W"))
    }

    @Test
    fun `a row with no status goes up with none, and a status the phone set goes up as itself`() {
        val row = CalendarsMapping.rows(event(timed()), 7).single()
        fun up(status: Long?) = CalendarsMapping.components(
            listOf(EventRow(row.values + (Events.STATUS to status))),
        ).single().property("STATUS")?.value
        // A phone app that sets no status leaves the column empty, which is
        // not STATUS_TENTATIVE, though it would read as 0.
        assertNull(up(null))
        assertEquals("TENTATIVE", up(Events.STATUS_TENTATIVE.toLong()))
        assertEquals("CONFIRMED", up(Events.STATUS_CONFIRMED.toLong()))
        assertEquals("CANCELLED", up(Events.STATUS_CANCELED.toLong()))
    }

    @Test
    fun `a duration reads as the seconds it names`() {
        assertEquals(3_600L, CalendarsMapping.seconds("PT1H"))
        assertEquals(900L, CalendarsMapping.seconds("PT15M"))
        assertEquals(86_400L, CalendarsMapping.seconds("P1D"))
        assertEquals(604_800L, CalendarsMapping.seconds("P1W"))
        assertEquals(0L, CalendarsMapping.seconds("nonsense"))
    }

    // ---- alarms ----

    private fun alarm(trigger: String, action: String = "DISPLAY", parameter: String? = null, argument: String? = null) =
        EventComponent(
            "VALARM",
            listOf(
                property("ACTION", action),
                property("DESCRIPTION", "Leave now"),
                property("TRIGGER", trigger, parameter, argument),
                property("ACKNOWLEDGED", "20260921T090000Z"),
            ),
        )

    private fun alarms(component: EventComponent) = component.components.filter { it.name == "VALARM" }

    @Test
    fun `an alarm the phone cannot hold gets no reminder and survives an upload`() {
        val held = listOf(
            alarm("-PT15M", parameter = "RELATED", argument = "END"),
            alarm("20260922T080000Z", parameter = "VALUE", argument = "DATE-TIME"),
            alarm("PT10M"),
        )
        val carried = timed().copy(components = held)
        val row = CalendarsMapping.rows(event(carried), 7).single()
        assertEquals(emptyList<Int>(), row.reminders)
        val renamed = EventRow(row.values + (Events.TITLE to "Renamed"), row.reminders)
        assertEquals(held, alarms(CalendarsMapping.components(listOf(renamed), listOf(carried)).single()))
    }

    @Test
    fun `an alarm whose reminder the phone kept goes back as the server holds it`() {
        val carried = timed().copy(components = listOf(alarm("-PT15M", "EMAIL"), alarm("-PT15M"), alarm("-PT30M", "AUDIO")))
        val row = CalendarsMapping.rows(event(carried), 7).single()
        assertEquals(listOf(15, 15, 30), row.reminders)
        // The phone drops the half-hour reminder and adds one an hour before.
        val back = CalendarsMapping.components(listOf(EventRow(row.values, listOf(15, 15, 60))), listOf(carried)).single()
        val sent = alarms(back)
        assertEquals(listOf(alarm("-PT15M", "EMAIL"), alarm("-PT15M")), sent.take(2))
        assertEquals(listOf("-PT60M"), sent.drop(2).map { it.value("TRIGGER") })
        assertEquals("DISPLAY", sent[2].value("ACTION"))
        // One of the two at the same time dropped leaves the first.
        val one = CalendarsMapping.components(listOf(EventRow(row.values, listOf(15))), listOf(carried)).single()
        assertEquals(listOf(alarm("-PT15M", "EMAIL")), alarms(one))
    }

    // ---- floating times ----

    private val YORK = "America/New_York"

    private fun floating() = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-3@mochi"),
            property("SUMMARY", "Yoga"),
            property("DTSTART", "20260922T100000"),
            property("DTEND", "20260922T110000"),
        ),
    )

    @Test
    fun `a floating event is read in the phone's zone and goes back floating`() {
        val row = CalendarsMapping.rows(event(floating()), 7, YORK).single()
        assertEquals(YORK, row.values[Events.EVENT_TIMEZONE])
        // 10:00 in New York is 14:00 UTC, five hours after 10:00 in London.
        assertEquals(TEN + 5 * 3_600_000L, row.values[Events.DTSTART])
        val back = CalendarsMapping.components(listOf(row), listOf(floating()), YORK).single()
        assertEquals(property("DTSTART", "20260922T100000"), back.property("DTSTART"))
        assertEquals(property("DTEND", "20260922T110000"), back.property("DTEND"))
        // A zone picked on the phone pins it there.
        val moved = EventRow(row.values + (Events.EVENT_TIMEZONE to LONDON) + (Events.EVENT_END_TIMEZONE to LONDON))
        val pinned = CalendarsMapping.components(listOf(moved), listOf(floating()), YORK).single()
        assertEquals(LONDON, pinned.property("DTSTART")!!.parameter("TZID"))
    }

    @Test
    fun `a floating series' override names its occurrence floating`() {
        val master = floating().let { it.copy(properties = it.properties + property("RRULE", "FREQ=WEEKLY")) }
        val override = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("SUMMARY", "Yoga, late"),
                property("RECURRENCE-ID", "20260929T100000"),
                property("DTSTART", "20260929T140000"),
                property("DTEND", "20260929T150000"),
            ),
        )
        val rows = CalendarsMapping.rows(event(master, override), 7, YORK)
        assertEquals(NEXT + 5 * 3_600_000L, rows[1].values[Events.ORIGINAL_INSTANCE_TIME])
        val back = CalendarsMapping.components(rows, listOf(master, override), YORK)
        assertEquals(property("RECURRENCE-ID", "20260929T100000"), back[1].property("RECURRENCE-ID"))
        assertEquals(property("DTSTART", "20260929T140000"), back[1].property("DTSTART"))
    }

    @Test
    fun `a floating event read in one zone goes back floating after the phone has moved to another`() {
        val row = CalendarsMapping.rows(event(floating()), 7, YORK).single()
        assertEquals("the row keeps the zone it was read in", YORK, row.values[CalendarsMapping.FLOATING])
        // Edited on the phone, now in London, its row still in New York's zone.
        val edited = EventRow(row.values + (Events.TITLE to "Yoga, moved"))
        val back = CalendarsMapping.components(listOf(edited), listOf(floating()), LONDON).single()
        assertEquals("THE POINT: no zone is pinned on it", property("DTSTART", "20260922T100000"), back.property("DTSTART"))
        assertEquals(property("DTEND", "20260922T110000"), back.property("DTEND"))
        // A zone picked on the phone still pins it there.
        val moved = EventRow(row.values + (Events.EVENT_TIMEZONE to LONDON) + (Events.EVENT_END_TIMEZONE to LONDON))
        val pinned = CalendarsMapping.components(listOf(moved), listOf(floating()), LONDON).single()
        assertEquals(LONDON, pinned.property("DTSTART")!!.parameter("TZID"))
    }

    @Test
    fun `a floating series' override still names its occurrence after the phone has moved`() {
        val master = floating().let { it.copy(properties = it.properties + property("RRULE", "FREQ=WEEKLY")) }
        val override = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("SUMMARY", "Yoga, late"),
                property("RECURRENCE-ID", "20260929T100000"),
                property("DTSTART", "20260929T140000"),
                property("DTEND", "20260929T150000"),
                property("X-KEPT", "carried"),
            ),
        )
        val rows = CalendarsMapping.rows(event(master, override), 7, YORK)
        assertEquals(YORK, rows[1].values[CalendarsMapping.FLOATING])
        val back = CalendarsMapping.components(rows, listOf(master, override), LONDON)
        assertEquals("THE POINT: the occurrence it replaces", property("RECURRENCE-ID", "20260929T100000"), back[1].property("RECURRENCE-ID"))
        assertEquals(property("DTSTART", "20260929T140000"), back[1].property("DTSTART"))
        assertEquals("the override is found, and what the phone cannot hold kept", "carried", back[1].value("X-KEPT"))
    }

    @Test
    fun `a timed event keeps no zone it was read in, as it has no floating times`() {
        assertNull(CalendarsMapping.rows(event(timed()), 7, YORK).single().values[CalendarsMapping.FLOATING])
    }

    @Test
    fun `a UTC date-time needs no zone and reads back the same`() {
        val stamped = CalendarsMapping.stamp("DTSTART", TEN, CalendarsMapping.UTC, allday = false)
        assertEquals("20260922T090000Z", stamped.value)
        assertEquals(TEN, CalendarsMapping.moment(stamped))
    }

    @Test
    fun `a time the clocks read twice or skip reads where the server places it`() {
        // The server's own readings: London's 01:30 on 27 October 2024,
        // which comes round twice, the first time, in summer time; its 01:30
        // on 30 March 2025, which the clocks skip, an hour on; New York's
        // 01:30 on 3 November 2024 in summer time, and its skipped 02:30 on
        // 10 March 2024 an hour on, at 03:30 in summer time. A floating time
        // is read the same way in the zone it is read in.
        val read = listOf(
            property("DTSTART", "20241027T013000", "TZID", LONDON),
            property("DTSTART", "20250330T013000", "TZID", LONDON),
            property("DTSTART", "20241103T013000", "TZID", "America/New_York"),
            property("DTSTART", "20240310T023000", "TZID", "America/New_York"),
        ).map { CalendarsMapping.moment(it) } + CalendarsMapping.moment(property("DTSTART", "20241027T013000"), LONDON)
        assertEquals(
            "THE POINT: London's repeated hour in summer time and New York's skipped hour an hour on",
            listOf(1_729_989_000_000L, 1_743_298_200_000L, 1_730_611_800_000L, 1_710_055_800_000L, 1_729_989_000_000L),
            read,
        )
    }

    private fun utc(text: String): Long = java.time.Instant.parse(text).epochSecond

    private fun placed(text: String, zone: String): Long =
        CalendarsMapping.placed(java.time.LocalDateTime.parse(text), java.time.ZoneId.of(zone))

    @Test
    fun `a reading the clocks skip is placed after the gap, at the offset before it`() {
        // RFC 5545 3.3.5, as the server and other calendars read it: New
        // York's 02:30 and 02:00 on 10 March 2024 are 03:30 and 03:00 in
        // summer time, not 01:30 and 01:00 in winter time.
        assertEquals("THE POINT: 07:30 UTC, not 06:30", utc("2024-03-10T07:30:00Z"), placed("2024-03-10T02:30", YORK))
        assertEquals("THE POINT: 07:00 UTC, not 06:00", utc("2024-03-10T07:00:00Z"), placed("2024-03-10T02:00", YORK))
    }

    @Test
    fun `a midnight the clocks skip is placed after the gap, later that same day`() {
        // Havana's clocks went from midnight to 01:00 on 10 March 2024: its
        // midnight is 01:00 in summer time that day, not 23:00 the day before.
        assertEquals("THE POINT: 05:00 UTC, not 04:00", utc("2024-03-10T05:00:00Z"), placed("2024-03-10T00:00", "America/Havana"))
    }

    @Test
    fun `a reading the clocks read twice is placed at the first of the two, east and west of UTC`() {
        // RFC 5545 3.3.5. Go's time.Date gives the first west of UTC and the
        // second east of it.
        assertEquals(
            "THE POINT: London's, Berlin's and Sydney's the first time round, in summer time, as New York's and São Paulo's",
            listOf(
                utc("2024-10-27T00:30:00Z"),
                utc("2024-10-27T00:30:00Z"),
                utc("2024-04-06T15:30:00Z"),
                utc("2024-11-03T05:30:00Z"),
                utc("2018-02-18T01:30:00Z"),
            ),
            listOf(
                placed("2024-10-27T01:30", LONDON),
                placed("2024-10-27T02:30", "Europe/Berlin"),
                placed("2024-04-07T02:30", "Australia/Sydney"),
                placed("2024-11-03T01:30", YORK),
                placed("2018-02-17T23:30", "America/Sao_Paulo"),
            ),
        )
    }

    @Test
    fun `a reading the clocks read twice is placed at the first however far they went back`() {
        // Kwajalein's clocks went from +11 to -12 on 30 September 1969, so
        // that day's 13:00 came round twice, 23 hours apart.
        assertEquals(
            "THE POINT: the first, 02:00 UTC, not the second, 01:00 UTC the next day",
            utc("1969-09-30T02:00:00Z"),
            placed("1969-09-30T13:00", "Pacific/Kwajalein"),
        )
        // London's 01:00 on 27 October 2024, whose second time round is the
        // very instant its clocks went back.
        assertEquals("the first, 00:00 UTC", utc("2024-10-27T00:00:00Z"), placed("2024-10-27T01:00", LONDON))
    }

    @Test
    fun `an ordinary reading is placed as it reads`() {
        assertEquals(utc("2024-03-11T06:30:00Z"), placed("2024-03-11T02:30", YORK))
        assertEquals(utc("2024-07-01T13:00:00Z"), placed("2024-07-01T14:00", LONDON))
        // Either side of London's repeated hour on 27 October 2024.
        assertEquals(utc("2024-10-27T02:30:00Z"), placed("2024-10-27T02:30", LONDON))
        assertEquals(utc("2024-10-26T23:30:00Z"), placed("2024-10-27T00:30", LONDON))
    }

    /** A weekly series with an extra two hours on 6 October 2026 written as a period, [period]. */
    private fun periodic(period: String) =
        timed(rrule = "FREQ=WEEKLY", extra = listOf(property("RDATE", period, "VALUE", "PERIOD")))

    @Test
    fun `a period the series lists goes to the phone at its start`() {
        val row = CalendarsMapping.rows(event(periodic("20261006T090000Z/PT2H")), 7).single()
        assertEquals("THE POINT: its start, not 1970", "20261006T090000Z", row.values[Events.RDATE])
    }

    @Test
    fun `a period the phone left alone goes back as the server holds it, its length kept`() {
        val carried = periodic("20261006T090000Z/20261006T110000Z")
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val renamed = EventRow(row.values + (Events.TITLE to "Stand-up, renamed"), row.reminders)
        val back = CalendarsMapping.components(listOf(renamed), listOf(carried)).single()
        assertEquals("Stand-up, renamed", back.value("SUMMARY"))
        assertEquals(
            "THE POINT: the period as it was",
            listOf(property("RDATE", "20261006T090000Z/20261006T110000Z", "VALUE", "PERIOD")),
            back.all("RDATE"),
        )
    }

    @Test
    fun `dates the phone changed go back as the phone lists them`() {
        val carried = periodic("20261006T090000Z/PT2H")
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val moved = EventRow(row.values + (Events.RDATE to "20261013T090000Z"), row.reminders)
        val back = CalendarsMapping.components(listOf(moved), listOf(carried)).single()
        assertEquals(listOf("20261013T100000"), back.all("RDATE").map { it.value })
    }

    @Test
    fun `an instant the second time a reading comes round is written in UTC, and any other in its zone`() {
        // London's 01:30 on 27 October 2024 comes round twice: 01:30 on its
        // clock is the first, 00:30 UTC, so the second, 01:30 UTC, is written
        // in UTC.
        assertEquals(
            "THE POINT: the second 01:30 in UTC, the first on London's clock",
            listOf(
                property("DTEND", "20241027T013000Z"),
                property("DTEND", "20241027T013000", "TZID", LONDON),
                property("DTEND", "20241027T023000", "TZID", LONDON),
            ),
            listOf(utc("2024-10-27T01:30:00Z"), utc("2024-10-27T00:30:00Z"), utc("2024-10-27T02:30:00Z")).map {
                CalendarsMapping.exact("DTEND", it * 1000, LONDON, allday = false)
            },
        )
    }

    /**
     * An event from London's first 01:30 on 27 October 2024, which the phone
     * ends an hour later in [zone], the second time London's 01:30 and
     * Paris's 02:30 come round, as it goes back: its start, its length and
     * its end.
     */
    private fun ended(zone: String): List<EventProperty?> {
        val carried = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "20241027T013000", "TZID", LONDON),
                property("DTEND", "20241027T043000", "TZID", zone),
            ),
        )
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val ended = EventRow(row.values + (Events.DTEND to utc("2024-10-27T01:30:00Z") * 1000), row.reminders)
        val back = CalendarsMapping.components(listOf(ended), listOf(carried)).single()
        return listOf(back.property("DTSTART"), back.property("DURATION"), back.property("DTEND"))
    }

    @Test
    fun `an event the phone ends the second time a reading comes round goes back by its length, in its zone still`() {
        assertEquals(
            "THE POINT: an hour by its length, not until the first 01:30 nor in UTC",
            listOf(property("DTSTART", "20241027T013000", "TZID", LONDON), property("DURATION", "PT3600S"), null),
            ended(LONDON),
        )
    }

    @Test
    fun `an event the phone ends in another zone the second time a reading comes round goes back ending there, in UTC`() {
        assertEquals(
            "THE POINT: until 01:30 UTC, not Paris's first 02:30",
            listOf(property("DTSTART", "20241027T013000", "TZID", LONDON), null, property("DTEND", "20241027T013000Z")),
            ended("Europe/Paris"),
        )
    }

    /** A series at 01:30 from 20 October 2024, in London or floating, with the second 01:30 on the 27th listed. */
    private fun twice(zone: String?) = EventComponent(
        name = "VEVENT",
        properties = listOf(
            property("UID", "uid-1@mochi"),
            property("SUMMARY", "Night shift"),
            if (zone == null) property("DTSTART", "20241020T013000") else property("DTSTART", "20241020T013000", "TZID", zone),
            property("DURATION", "PT1H"),
            property("RRULE", "FREQ=DAILY"),
            property("RDATE", "20241027T013000Z"),
        ),
    )

    /**
     * The second 01:30 of [twice]'s series taken out on the phone, and then
     * given its own title there: what excludes it, and what its override
     * replaces.
     */
    private fun taken(zone: String?): List<EventProperty?> {
        val carried = twice(zone)
        val row = CalendarsMapping.rows(event(carried), 7, LONDON).single()
        val second = utc("2024-10-27T01:30:00Z") * 1000
        val override = row.values + mapOf(
            Events.TITLE to "Handover",
            Events.RRULE to null,
            Events.RDATE to null,
            Events.DURATION to null,
            Events.DTSTART to second,
            Events.DTEND to second + 3_600_000L,
            Events.ORIGINAL_SYNC_ID to "event-1",
            Events.ORIGINAL_INSTANCE_TIME to second,
            Events.ORIGINAL_ALL_DAY to 0,
        )
        val gone = CalendarsMapping.components(listOf(row, EventRow(override, emptyList(), deleted = true)), listOf(carried), LONDON)
        val kept = CalendarsMapping.components(listOf(row, EventRow(override, emptyList())), listOf(carried), LONDON)
        return listOf(gone.single().property("EXDATE"), kept[1].property("RECURRENCE-ID"))
    }

    @Test
    fun `an occurrence listed the second time a reading comes round goes out, or is replaced, by its instant`() {
        assertEquals(
            "THE POINT: 01:30 UTC, not the rule's first 01:30",
            listOf(property("EXDATE", "20241027T013000Z"), property("RECURRENCE-ID", "20241027T013000Z")),
            taken(LONDON),
        )
        assertEquals(
            "THE POINT: in a floating series too",
            listOf(property("EXDATE", "20241027T013000Z"), property("RECURRENCE-ID", "20241027T013000Z")),
            taken(null),
        )
    }

    @Test
    fun `a date the phone lists the second time a reading comes round goes back as its instant`() {
        val carried = twice(LONDON)
        val row = CalendarsMapping.rows(event(carried), 7).single()
        val listed = EventRow(row.values + (Events.RDATE to "20241027T013000Z,20241102T090000Z"), row.reminders)
        val back = CalendarsMapping.components(listOf(listed), listOf(carried)).single()
        assertEquals(
            "THE POINT: 01:30 UTC, not the rule's first 01:30",
            listOf(property("RDATE", "20241027T013000Z"), property("RDATE", "20241102T090000", "TZID", LONDON)),
            back.all("RDATE"),
        )
    }

    @Test
    fun `a floating event the phone ends the second time a reading comes round goes back by its length`() {
        // Floating, read in London, from its first 01:30 on 27 October 2024;
        // the phone ends it an hour later, at the second, which no floating
        // reading names.
        val carried = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "20241027T013000"),
                property("DTEND", "20241027T023000"),
            ),
        )
        val row = CalendarsMapping.rows(event(carried), 7, LONDON).single()
        val ended = EventRow(row.values + (Events.DTEND to utc("2024-10-27T01:30:00Z") * 1000), row.reminders)
        val back = CalendarsMapping.components(listOf(ended), listOf(carried), LONDON).single()
        assertEquals(
            "THE POINT: an hour by its length, floating still",
            listOf(property("DTSTART", "20241027T013000"), property("DURATION", "PT3600S"), null),
            listOf(back.property("DTSTART"), back.property("DURATION"), back.property("DTEND")),
        )
    }

    @Test
    fun `an occurrence the clocks skip taken out or replaced on the phone is named by its series' reading`() {
        // Daily at 02:30 New York from 1 March 2024; the 10th's, which the
        // server places at 03:30 in summer time, 07:30 UTC. The editor names it
        // 20240310T023000; sync writes it the same way.
        val york = "America/New_York"
        val carried = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "20240301T023000", "TZID", york),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=DAILY"),
            ),
        )
        val row = CalendarsMapping.rows(event(carried), 7, york).single()
        val skipped = utc("2024-03-10T07:30:00Z") * 1000
        val override = row.values + mapOf(
            Events.TITLE to "Handover",
            Events.RRULE to null,
            Events.RDATE to null,
            Events.DURATION to null,
            Events.DTSTART to skipped,
            Events.DTEND to skipped + 3_600_000L,
            Events.ORIGINAL_SYNC_ID to "event-1",
            Events.ORIGINAL_INSTANCE_TIME to skipped,
            Events.ORIGINAL_ALL_DAY to 0,
        )
        val gone = CalendarsMapping.components(listOf(row, EventRow(override, emptyList(), deleted = true)), listOf(carried), york)
        val kept = CalendarsMapping.components(listOf(row, EventRow(override, emptyList())), listOf(carried), york)
        assertEquals(
            "THE POINT: 02:30, the series' reading, as the editor names it, not 03:30",
            listOf(property("EXDATE", "20240310T023000", "TZID", york), property("RECURRENCE-ID", "20240310T023000", "TZID", york)),
            listOf(gone.single().property("EXDATE"), kept[1].property("RECURRENCE-ID")),
        )
    }

    @Test
    fun `a series starting at a reading the clocks skip names a later skipped occurrence by that reading`() {
        // Daily at 02:30 New York from 10 March 2024, a reading the clocks
        // skip, which the server places at 03:30, 07:30 UTC. A year on, 9
        // March 2025's 02:30 is skipped too, placed at 07:30 UTC; the phone
        // deletes it.
        val york = "America/New_York"
        val carried = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "20240310T023000", "TZID", york),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=DAILY"),
            ),
        )
        val row = CalendarsMapping.rows(event(carried), 7, york).single()
        val skipped = utc("2025-03-09T07:30:00Z") * 1000
        val deleted = row.values + mapOf(
            Events.RRULE to null,
            Events.RDATE to null,
            Events.DTSTART to skipped,
            Events.ORIGINAL_SYNC_ID to "event-1",
            Events.ORIGINAL_INSTANCE_TIME to skipped,
            Events.ORIGINAL_ALL_DAY to 0,
        )
        val tree = CalendarsMapping.components(listOf(row, EventRow(deleted, emptyList(), deleted = true)), listOf(carried), york)
        assertEquals(
            "THE POINT: the series' reading, 02:30, not the 03:30 its start's instant reads",
            property("EXDATE", "20250309T023000", "TZID", york),
            tree.single().property("EXDATE"),
        )
    }

    @Test
    fun `a series starting at a reading the clocks skip keeps that reading when the phone writes it back`() {
        // Daily at 02:30 New York from 10 March 2024, which the clocks skip
        // (placed at 03:30, 07:30 UTC), written back as any edit on the phone
        // writes it: its occurrences are named at 02:30, and so is its start.
        val york = "America/New_York"
        val carried = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Night shift"),
                property("DTSTART", "20240310T023000", "TZID", york),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=DAILY"),
            ),
        )
        val row = CalendarsMapping.rows(event(carried), 7, york).single()
        assertEquals(
            "THE POINT: 02:30, as it was read, not 03:30",
            property("DTSTART", "20240310T023000", "TZID", york),
            CalendarsMapping.components(listOf(row), listOf(carried), york).single().property("DTSTART"),
        )
        // Moved on the phone to the next day, the instant names its reading.
        val moved = row.values + mapOf(Events.DTSTART to utc("2024-03-11T06:30:00Z") * 1000)
        assertEquals(
            "one moved is written as its instant reads",
            property("DTSTART", "20240311T023000", "TZID", york),
            CalendarsMapping.components(listOf(EventRow(moved, emptyList())), listOf(carried), york).single().property("DTSTART"),
        )
    }

    @Test
    fun `an occurrence taken out on the phone at a time of its own is named by its instant`() {
        // Daily at 09:00 London, listing 15:00 on 24 October 2024, which the
        // phone deletes: the series' 09:00 names another occurrence.
        val carried = EventComponent(
            name = "VEVENT",
            properties = listOf(
                property("UID", "uid-1@mochi"),
                property("SUMMARY", "Stand-up"),
                property("DTSTART", "20241020T090000", "TZID", LONDON),
                property("DURATION", "PT1H"),
                property("RRULE", "FREQ=DAILY"),
                property("RDATE", "20241024T150000", "TZID", LONDON),
            ),
        )
        val row = CalendarsMapping.rows(event(carried), 7, LONDON).single()
        val listed = utc("2024-10-24T14:00:00Z") * 1000
        val override = row.values + mapOf(
            Events.RRULE to null,
            Events.RDATE to null,
            Events.DURATION to null,
            Events.DTSTART to listed,
            Events.DTEND to listed + 3_600_000L,
            Events.ORIGINAL_SYNC_ID to "event-1",
            Events.ORIGINAL_INSTANCE_TIME to listed,
            Events.ORIGINAL_ALL_DAY to 0,
        )
        val gone = CalendarsMapping.components(listOf(row, EventRow(override, emptyList(), deleted = true)), listOf(carried), LONDON)
        assertEquals(property("EXDATE", "20241024T150000", "TZID", LONDON), gone.single().property("EXDATE"))
    }
}
