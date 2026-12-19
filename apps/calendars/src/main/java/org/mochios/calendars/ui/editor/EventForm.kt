// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.ui.editor

import org.mochios.android.sync.CalendarsMapping
import org.mochios.android.util.Zones
import org.mochios.android.util.descriptionText
import org.mochios.calendars.model.Carried
import org.mochios.calendars.model.EventDraft
import org.mochios.calendars.model.Hours
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.Instants
import org.mochios.calendars.model.Repeat
import org.mochios.calendars.model.Seconds
import org.mochios.calendars.model.Zone
import org.mochios.calendars.model.regional
import org.mochios.calendars.storage.Memory
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * Whether a save, a move, a copy or a delete is for one occurrence, that
 * occurrence and every one after it, or the whole series. [value] is how
 * the server's actions name it.
 */
enum class Scope {
    ONE,
    FOLLOWING,
    ALL,
    ;

    val value: String get() = name.lowercase()
}

/**
 * What the editor's fields say, as the phone holds them: [start] and
 * [finish] epoch seconds, an all-day form's the UTC midnights of its first
 * day and of the day after its last, and [reminders] each reminder the editor
 * can say, in minutes before the start. [zone] is the zone each end is typed
 * in: a flight is 10:00 Europe/London to 13:00 America/New_York, though most
 * events have the same zone at both ends.
 *
 * [description] is the description as text, which the editor shows and
 * edits; [original] is the description as the event holds it, which may be
 * HTML, as a Google calendar's is.
 *
 * [floating] is the zone a floating event, one whose times name no zone, was
 * read in, and blank for any other. [reading] is each timed end as its clock
 * reads in its own zone, as it was typed or as the server gave it, which is
 * what is sent while it is still the end's own ([live]). [carried] is what
 * the server said of a monthly or yearly series' move, handed back as it is.
 *
 * The server reads and writes the form as an [EventDraft] ([draft], [form]).
 */
data class EventForm(
    val title: String = "",
    val start: Long = 0,
    val finish: Long = 0,
    val allday: Boolean = false,
    val zone: Zone = Zone(),
    val location: String = "",
    /** The event's own colour, its `COLOR`; blank draws it in its calendar's. */
    val colour: String = "",
    /** A web address the event carries, its `URL`. */
    val url: String = "",
    /** Whether the event is only tentative, its `STATUS`. */
    val tentative: Boolean = false,
    val description: String = "",
    val original: String = "",
    val recurrence: Recurrence = Recurrence(),
    val reminders: List<Int> = emptyList(),
    /**
     * Each reminder as the event holds it, in minutes, which one another
     * client wrote in seconds holds a part of: one the form still says goes
     * back as it was held, so the alarm behind it is kept.
     */
    val held: List<Double> = emptyList(),
    val floating: String = "",
    val reading: Reading = Reading(),
    val carried: Carried? = null,
)

/**
 * Each end of a timed event as its clock reads in its own zone, as the user
 * typed it or the server gave it, as the web editor holds a draft. A reading
 * the clocks skip, such as 02:30 on New York's 10 March 2024, has no instant
 * of its own: the end's instant is where the server places it, 03:30 in
 * summer time, but the reading is what is written, which RFC 5545 and the
 * server take as the time of day of a series that starts there.
 */
data class Reading(val start: LocalDateTime? = null, val finish: LocalDateTime? = null)

/**
 * [reading] when it is still the end's own: when it places at [instant] in
 * [zone] as the server places it. An end whose instant has since moved
 * without it reads as its instant does, and null is returned.
 */
fun live(reading: LocalDateTime?, instant: Long, zone: String): LocalDateTime? =
    reading?.takeIf { CalendarsMapping.placed(it, zoneOf(zone)) == instant }

/**
 * The zone a moment of the form is shown and picked in. An all-day day is
 * held as its UTC midnight and is a date, not a moment, so it reads in UTC
 * whatever the user's zone; read in a zone west of UTC it would show the
 * day before. A timed end reads in its own [zone], the device's own where
 * that names no zone it knows.
 */
fun shownIn(allday: Boolean, zone: String): ZoneId =
    if (allday) ZoneOffset.UTC else runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.systemDefault())

/**
 * The end no earlier than the start as instants: [ends] as it is when it
 * already follows [begins], else moved on by as many whole days as it takes.
 */
fun following(begins: Long, ends: Long): Long {
    if (ends >= begins) return ends
    val days = ((begins - ends + 86_399) / 86_400).coerceAtLeast(1)
    return ends + days * 86_400
}

/**
 * The pair after the start zone is set to [start]: the finish zone follows
 * while the two are one zone, under whichever names, and stops once it has
 * been set apart.
 */
fun follow(zone: Zone, start: String, registry: Zones.Registry = Zones.Platform): Zone =
    Zone(start, if (Zones.same(zone.finish, zone.start, registry)) start else zone.finish)

/**
 * What a blank new form starts with, from the [memory] of the last new event
 * saved on this device. The zones are the memory's, the [user]'s own where
 * it holds none or an end is blank. All-day is what the route says when it
 * says anything - [allday] set - since a tap on an hour of the time grid has
 * already chosen timed; a tap on a day cell of the month views, which names a
 * [start] without saying, and the screen's own "new event" action both take
 * the memory's, as a day says which day and not which kind.
 */
fun remembered(memory: Memory?, user: String, start: Long, allday: Boolean?): Memory = Memory(
    allday = allday ?: memory?.allday ?: false,
    zone = Zone(
        memory?.zone?.start?.ifBlank { user } ?: user,
        memory?.zone?.finish?.ifBlank { user } ?: user,
    ),
)

/**
 * The instant that reads on the clock in [to] as [instant] does in [from],
 * for a time the user typed in one zone and then moved to another: 10:00
 * London becomes 10:00 New York, five hours later. A reading the clocks skip
 * or read twice in [to] is placed where the server places it
 * ([CalendarsMapping.placed]). A zone the platform does not know is read as
 * the device's.
 */
fun moved(instant: Long, from: String, to: String): Long {
    if (from == to) return instant
    val local = Instant.ofEpochSecond(instant).atZone(zoneOf(from)).toLocalDateTime()
    return CalendarsMapping.placed(local, zoneOf(to))
}

private fun zoneOf(name: String): ZoneId =
    runCatching { ZoneId.of(name) }.getOrDefault(ZoneId.systemDefault())

/**
 * The form a copy of an occurrence with no stored event to load opens on -
 * a subscription's or a birthday - built from the occurrence as listed: one
 * event of its title, span, zones, location and description, with the
 * [reminder] a new event gets. An all-day occurrence holds its dates as the
 * editor does, from the UTC midnight of its first day, and keeps its whole
 * days; a timed one keeps its ends, each read in the zone it was written
 * in, the [user]'s own where it names UTC ([regional]) and the start's
 * where it names none. The web client builds one the same way (instanceDraft).
 */
fun copied(instance: Instance, user: String, reminder: Int): EventForm {
    val day = instance.date?.let { runCatching { LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toEpochSecond() }.getOrNull() }
    val start = if (instance.allday && day != null) day else instance.start
    val length = if (instance.allday) {
        maxOf(1L, Math.round((instance.finish - instance.start) / 86_400.0)) * 86_400
    } else {
        (instance.finish - instance.start).coerceAtLeast(0)
    }
    val begins = regional(instance.zone?.start) ?: user
    val ends = instance.zone?.finish?.takeIf { it.isNotBlank() }?.let { regional(it) ?: user } ?: begins
    return EventForm(
        title = instance.summary,
        start = start,
        finish = start + length,
        allday = instance.allday,
        zone = Zone(begins, ends),
        location = instance.location,
        description = descriptionText(instance.description),
        original = instance.description,
        reminders = defaultReminders(reminder),
    )
}

/**
 * The reading a listing gives an occurrence, `yyyyMMdd'T'HHmmss`
 * ([Instance.reading]); null for none.
 */
internal fun stated(value: String?): LocalDateTime? =
    value?.takeIf { it.isNotBlank() }?.let {
        runCatching { LocalDateTime.parse(it.trim(), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")) }.getOrNull()
    }

// ---- the draft ----

/**
 * [form] as the draft the server reads, in [calendar]; a blank zone is the
 * [user]'s. An all-day draft holds its first and last days, read in the
 * user's zone, as the web editor's switch makes it (alldayDraft): the times
 * the form keeps beneath for turning all day off stay on the phone. A timed
 * one holds each end as its clock reads in its own zone, the reading the
 * form shows ([live]), and the seconds past the minute it is at; an end at
 * the second time its reading comes round, which the reading alone names the
 * first of, is held at its instant ([Instants]).
 */
fun draft(form: EventForm, calendar: String, user: String): EventDraft {
    val common = EventDraft(
        title = form.title,
        calendar = calendar,
        allday = form.allday,
        carried = form.carried,
        floating = form.floating.ifBlank { null },
        location = form.location,
        colour = form.colour,
        url = form.url,
        tentative = form.tentative,
        description = form.description,
        original = form.original,
        repeat = repeat(form.recurrence),
        reminders = restored(form.reminders, form.held),
    )
    if (form.allday) {
        val first = Instant.ofEpochSecond(form.start).atZone(ZoneOffset.UTC).toLocalDate()
        val last = Instant.ofEpochSecond(form.finish).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)
        return common.copy(start = first.toString(), finish = last.toString(), zone = Zone(user, user))
    }
    val begins = form.zone.start.ifBlank { user }
    val ends = form.zone.finish.ifBlank { user }
    val opens = shown(form.start, form.reading.start, begins)
    val closes = shown(form.finish, form.reading.finish, ends)
    val held = { at: LocalDateTime, instant: Long, zone: String -> instant.takeIf { CalendarsMapping.placed(at, zoneOf(zone)) != it } }
    val instants = Instants(held(opens, form.start, begins), held(closes, form.finish, ends))
    val seconds = Seconds(opens.second.takeIf { it != 0 }, closes.second.takeIf { it != 0 })
    return common.copy(
        start = opens.toLocalDate().toString(),
        startTime = opens.hour * 60 + opens.minute,
        finish = closes.toLocalDate().toString(),
        finishTime = closes.hour * 60 + closes.minute,
        zone = Zone(begins, ends),
        instants = instants.takeIf { it.start != null || it.finish != null },
        seconds = seconds.takeIf { it.start != null || it.finish != null },
    )
}

/**
 * The [reminders] the form says, in minutes: each that reads as one the event
 * [held] goes back as held, so an alarm another client wrote in seconds is
 * kept while the form still says it, and the rest as the form says them.
 */
private fun restored(reminders: List<Int>, held: List<Double>): List<Double> {
    val left = held.toMutableList()
    return reminders.map { minutes ->
        val at = left.indexOfFirst { it.roundToInt() == minutes }
        if (at >= 0) left.removeAt(at) else minutes.toDouble()
    }
}

/** The end at [instant] as its clock reads in [zone]: [reading] while it is still the end's own ([live]), else its instant's. */
private fun shown(instant: Long, reading: LocalDateTime?, zone: String): LocalDateTime =
    live(reading, instant, zone) ?: Instant.ofEpochSecond(instant).atZone(zoneOf(zone)).toLocalDateTime()

/**
 * The form for a [draft] the server gave, which [draft] gives back as it
 * was. A timed end is its reading in its own zone, placed where the server
 * places it ([CalendarsMapping.placed]), or at the instant the draft holds it
 * at where that still reads so; an all-day one the UTC midnight of its day.
 */
fun form(draft: EventDraft): EventForm {
    val common = EventForm(
        title = draft.title,
        allday = draft.allday,
        zone = draft.zone,
        location = draft.location,
        colour = draft.colour,
        url = draft.url,
        tentative = draft.tentative,
        description = draft.description,
        original = draft.original,
        recurrence = recurrence(draft.repeat),
        // The editor says whole minutes: a reminder of seconds reads as the
        // nearest, as the phone read alarms before the server did.
        reminders = draft.reminders.map { it.roundToInt() },
        held = draft.reminders,
        floating = draft.floating.orEmpty(),
        carried = draft.carried,
    )
    if (draft.allday) {
        val midnight = { day: LocalDate -> day.atStartOfDay(ZoneOffset.UTC).toEpochSecond() }
        return common.copy(
            start = midnight(LocalDate.parse(draft.start)),
            finish = midnight(LocalDate.parse(draft.finish).plusDays(1)),
        )
    }
    val reading = { day: String, minutes: Int, second: Int? ->
        LocalDate.parse(day).atStartOfDay().plusMinutes(minutes.toLong()).plusSeconds((second ?: 0).toLong())
    }
    val opens = reading(draft.start, draft.startTime, draft.seconds?.start)
    val closes = reading(draft.finish, draft.finishTime, draft.seconds?.finish)
    val placed = { at: LocalDateTime, held: Long?, zone: String ->
        val id = zoneOf(zone)
        held?.takeIf { LocalDateTime.ofInstant(Instant.ofEpochSecond(it), id) == at } ?: CalendarsMapping.placed(at, id)
    }
    return common.copy(
        start = placed(opens, draft.instants?.start, draft.zone.start),
        finish = placed(closes, draft.instants?.finish, draft.zone.finish),
        reading = Reading(opens, closes),
    )
}

/** A repeat as the draft says it. */
fun repeat(recurrence: Recurrence): Repeat = Repeat(
    frequency = recurrence.frequency.name.lowercase(),
    interval = recurrence.interval,
    weekdays = recurrence.days.sorted(),
    ending = recurrence.ending.name.lowercase(),
    until = recurrence.until?.toString().orEmpty(),
    count = recurrence.count,
    week = recurrence.week?.let { WEEKDAYS.getOrNull(it) },
    rule = recurrence.rule.orEmpty(),
)

/**
 * The Repeat field for a draft's [repeat]. A rule kept as read, which the
 * settings may not say all of, is marked not [Recurrence.expressible] where
 * so, as reading it from the `RRULE` would mark it ([recurrence]).
 */
fun recurrence(repeat: Repeat): Recurrence {
    val rule = repeat.rule.takeIf { it.isNotBlank() }
    return Recurrence(
        frequency = Frequency.entries.firstOrNull { it.name.equals(repeat.frequency, ignoreCase = true) } ?: Frequency.NEVER,
        interval = repeat.interval.coerceAtLeast(1),
        days = repeat.weekdays.filter { it in WEEKDAYS.indices }.toSet(),
        ending = Ending.entries.firstOrNull { it.name.equals(repeat.ending, ignoreCase = true) } ?: Ending.NEVER,
        until = repeat.until.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        count = repeat.count,
        rule = rule,
        expressible = rule?.let { recurrence(it).expressible } ?: true,
        week = repeat.week?.let { WEEKDAYS.indexOf(it.trim().uppercase()) }?.takeIf { it >= 0 },
    )
}

/** [draft] as one occurrence alone, with no repeat, as "This event" copies it. */
fun lone(draft: EventDraft): EventDraft = draft.copy(repeat = Repeat())

/**
 * [draft], the form now, with each field still as it was in [sent], the form
 * a save wrote, as [next], the form the save goes on as, has it: a field
 * typed into while the save was made keeps what was typed, as the web
 * editor goes on.
 */
fun kept(draft: EventDraft, sent: EventDraft, next: EventDraft): EventDraft {
    fun <T> pick(now: T, was: T, then: T): T = if (now == was) then else now
    return EventDraft(
        title = pick(draft.title, sent.title, next.title),
        calendar = pick(draft.calendar, sent.calendar, next.calendar),
        allday = pick(draft.allday, sent.allday, next.allday),
        start = pick(draft.start, sent.start, next.start),
        startTime = pick(draft.startTime, sent.startTime, next.startTime),
        finish = pick(draft.finish, sent.finish, next.finish),
        finishTime = pick(draft.finishTime, sent.finishTime, next.finishTime),
        zone = pick(draft.zone, sent.zone, next.zone),
        instants = pick(draft.instants, sent.instants, next.instants),
        seconds = pick(draft.seconds, sent.seconds, next.seconds),
        carried = pick(draft.carried, sent.carried, next.carried),
        floating = pick(draft.floating, sent.floating, next.floating),
        location = pick(draft.location, sent.location, next.location),
        colour = pick(draft.colour, sent.colour, next.colour),
        url = pick(draft.url, sent.url, next.url),
        tentative = pick(draft.tentative, sent.tentative, next.tentative),
        description = pick(draft.description, sent.description, next.description),
        original = pick(draft.original, sent.original, next.original),
        repeat = pick(draft.repeat, sent.repeat, next.repeat),
        reminders = pick(draft.reminders, sent.reminders, next.reminders),
    )
}

// ---- new events ----

/**
 * Where a new event with no time of its own starts on [day]: at the next
 * whole hour when [day] is [today], at the start of the working [hours] on
 * any other day, and at tomorrow's working hours once today has no whole hour
 * left. The web client starts one the same way.
 */
fun defaultStart(day: LocalDate, today: LocalDate, now: LocalTime, hours: Hours): LocalDateTime {
    val working = hours.start.coerceIn(0, 23)
    if (day != today) return day.atTime(working, 0)
    val next = now.hour + 1
    if (next > 23) return today.plusDays(1).atTime(working, 0)
    return today.atTime(next, 0)
}

/**
 * The times an all-day event starting on [day] holds beneath it, which
 * turning all day off gives it, in minutes past midnight: where a new event
 * on that day would start, and [duration] minutes later on its last day, held
 * to that day's last minute. Its days never move, so today with no whole hour
 * left starts at the working [hours]. The web client gives the same.
 */
fun beneath(day: LocalDate, today: LocalDate, now: LocalTime, hours: Hours, duration: Int): Pair<Int, Int> {
    val start = defaultStart(day, today, now, hours)
    val from = start.hour * 60 + start.minute
    return from to minOf(from + duration, 24 * 60 - 1)
}

/**
 * The span a run of days picked on the grid, [first] to [last], opens the
 * editor with, epoch seconds in [zone]: the times [beneath] the first day,
 * [now] being the user's clock, from the first day to the last. The editor
 * shows it all day across the days; the times are what turning all day off
 * gives, each placed where the server places it ([CalendarsMapping.placed]).
 * The web client picks a run of days the same way.
 */
fun picked(
    first: LocalDate,
    last: LocalDate,
    hours: Hours,
    duration: Int,
    zone: ZoneId,
    now: LocalDateTime = LocalDateTime.now(zone),
): Pair<Long, Long> {
    val (from, to) = beneath(first, now.toLocalDate(), now.toLocalTime(), hours, duration)
    return CalendarsMapping.placed(first.atTime(from / 60, from % 60), zone) to
        CalendarsMapping.placed(last.atTime(to / 60, to % 60), zone)
}
