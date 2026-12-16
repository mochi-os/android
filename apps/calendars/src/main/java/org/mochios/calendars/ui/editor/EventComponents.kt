// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.ui.editor

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.mochios.android.sync.CalendarsMapping
import org.mochios.android.sync.EventComponent
import org.mochios.android.sync.EventProperty
import org.mochios.android.sync.property
import org.mochios.android.util.Zones
import org.mochios.android.util.catching
import org.mochios.android.util.descriptionText
import org.mochios.calendars.model.Hours
import org.mochios.calendars.model.Instance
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
import java.time.temporal.ChronoUnit

/**
 * Whether an edit or a delete touches one occurrence, that occurrence and
 * every one after it, or the whole series.
 */
enum class Scope {
    ONE,
    FOLLOWING,
    ALL,
}

/**
 * What the editor's fields say, as far as building an event's tree needs it.
 * [start] and [finish] are epoch seconds and [reminders] each reminder the
 * editor can say, in minutes before the start. [zone] is the zone each end is written in: a flight is
 * 10:00 Europe/London to 13:00 America/New_York, though most events have the
 * same zone at both ends.
 *
 * [description] is the description as text, which the editor shows and
 * edits; [original] is the description as the event holds it, which may be
 * HTML, as a Google calendar's is. While [description] still reads as its
 * text, the event keeps [original] as it was, markup and all.
 *
 * [occurrence] is the occurrence the user opened, epoch seconds, 0 when the
 * event does not repeat; [series] is the master's own start. The form shows
 * the occurrence, so a change to the whole series moves the master by however
 * far the user moved that occurrence rather than onto its date.
 *
 * [floating] is the zone a floating event, one whose times name no zone, was
 * read in, and blank for any other: an end still in that zone is written
 * floating again, and one the user moved to another zone is pinned there.
 *
 * [reading] is each timed end as its clock reads in its own zone, as it was
 * typed or as the event stores it, which is what is written ([live]).
 *
 * [span] is how a monthly or yearly series' occurrences move once a move by
 * months set its start, which may be further on, in the first month after
 * that has its day: as the occurrence moved ([Span]); null where they go as
 * far as its start.
 *
 * [slot] is an override's [occurrence] as its `RECURRENCE-ID` is written,
 * which may be a reading the clocks skip, such as 02:30 on New York's 10
 * March 2024, where the instant reads 03:30; null where none is known.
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
    val occurrence: Long = 0,
    val series: Long = 0,
    val floating: String = "",
    val reading: Reading = Reading(),
    val span: Span? = null,
    val slot: LocalDateTime? = null,
)

/**
 * How the occurrence a move by months set a monthly or yearly series' start
 * from moved ([months]): from the reading [from] to [to]. The series' rule
 * turns, its times of day included, and its occurrences move, as that
 * occurrence did ([turning], [clocking]), though its start may land further
 * on, and at another time of day.
 */
data class Span(val from: LocalDateTime, val to: LocalDateTime)

/** How the occurrence at the reading [from] moved to [to] ([Span]). */
internal fun spanned(from: LocalDateTime, to: LocalDateTime): Span = Span(from, to)

/**
 * Each end of a timed event as its clock reads in its own zone, as the user
 * typed it or the event stores it, as the web editor holds a draft. A
 * reading the clocks skip, such as 02:30 on New York's 10 March 2024, has no
 * instant of its own: the end's instant is where the server places it,
 * 03:30 in summer time, but the reading is what is written, which RFC 5545
 * and the server take as the time of day of a series that starts there.
 */
data class Reading(val start: LocalDateTime? = null, val finish: LocalDateTime? = null)

/**
 * [reading] when it is still the end's own: when it places at [instant] in
 * [zone] as the server places it. An end whose instant has since moved
 * without it, as a drag or a move by seconds moves one, reads as its
 * instant does, and null is returned.
 */
fun live(reading: LocalDateTime?, instant: Long, zone: String): LocalDateTime? =
    reading?.takeIf { CalendarsMapping.placed(it, zoneOf(zone)) == instant }

/**
 * [form] with each timed end's reading the one it shows: its own while that
 * is still the end's ([live]), else its instant's, so forms that read alike
 * are alike, however each came by its readings.
 */
fun normal(form: EventForm): EventForm {
    if (form.allday) return form.copy(reading = Reading())
    fun shown(instant: Long, reading: LocalDateTime?, zone: String): LocalDateTime =
        live(reading, instant, zone) ?: Instant.ofEpochSecond(instant).atZone(zoneOf(zone)).toLocalDateTime()
    return form.copy(
        reading = Reading(shown(form.start, form.reading.start, form.zone.start), shown(form.finish, form.reading.finish, form.zone.finish)),
    )
}

/**
 * Each end of [component] as it is written, when that is the clock reading
 * of [zone], the zone the editor opens the end in: its `TZID`'s, UTC's or,
 * for a floating time, the [user]'s. An end written in another zone, such as
 * a `DTEND` in UTC beside a start with a zone, reads as its instant does.
 */
internal fun stored(component: EventComponent, zone: Zone, user: String): Reading {
    fun end(name: String, own: String): LocalDateTime? {
        val property = component.property(name) ?: return null
        return CalendarsMapping.reading(property).takeIf { CalendarsMapping.zone(property, user) == own }
    }
    return Reading(end("DTSTART", zone.start), end("DTEND", zone.finish))
}

/**
 * The zones a component was written in, which the editor opens it in:
 * `DTSTART`'s `TZID` for the start and `DTEND`'s for the finish. A start in
 * UTC keeps UTC, so a series stored in UTC goes on repeating in it unless the
 * user picks another zone; a floating or whole-day start is the [user]'s own
 * zone; and a `DTEND` without a `TZID` follows the start.
 */
fun written(component: EventComponent, user: String): Zone {
    val starts = component.property("DTSTART")
    val universal = starts != null && !CalendarsMapping.date(starts) && starts.value.trim().endsWith("Z")
    val start = starts?.parameter("TZID")?.takeIf { it.isNotBlank() }
        ?: if (universal) CalendarsMapping.UTC else user
    val finish = component.property("DTEND")?.parameter("TZID")?.takeIf { it.isNotBlank() } ?: start
    return Zone(start, finish)
}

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

/** The properties the editor owns; every other one is carried through. */
private val MANAGED = setOf(
    "SUMMARY", "LOCATION", "COLOR", "URL", "DESCRIPTION", "DTSTART", "DTEND", "DURATION",
    "RRULE", "RDATE", "EXDATE", "RECURRENCE-ID",
)

/**
 * The tree to send for an edit. [carried] is the event as the server last
 * sent it, whose properties the editor has no field for are kept. [user] is
 * the zone an override's end reads in when it names none.
 *
 * [Scope.ALL] rewrites the master and keeps every override but that of the
 * occurrence the form was opened on, which the form replaces; a series whose
 * start moved, or that now repeats in another zone, takes its overrides and
 * listed dates along by the same distance, from the clock where it repeated
 * to the one where it repeats ([shifting]), as the series' start moves by as
 * far as the clock moved the occurrence the form was opened on, and its
 * rule's days and times move as its start's ([turn]); a move its rule cannot
 * carry is refused ([Immovable]). One that no longer repeats keeps none of
 * them.
 * [Scope.ONE] keeps the master as it stands and replaces just the
 * override for the occurrence the user opened, adding one when there was
 * none; one there for this and future occurrences goes on governing those
 * after it ([reanchored]). [Scope.FOLLOWING] is two events, which [split] builds; here it reads
 * as the whole series, which is what it is on the series' first occurrence.
 * A floating time in [carried] is read in [user]'s zone. [given] is the
 * reading the listing gives the occurrence the form was opened on where its
 * zone skips it ([Instance.reading]), which the move is measured from.
 */
fun components(
    form: EventForm,
    carried: List<EventComponent>,
    scope: Scope,
    user: String = form.zone.start.ifBlank { CalendarsMapping.UTC },
    given: String? = null,
): List<EventComponent> {
    val events = carried.filter { it.name.equals("VEVENT", ignoreCase = true) }
    val master = events.firstOrNull { !it.exception() }
    val overrides = events.filter { it.exception() }

    if (scope != Scope.ONE || master == null) {
        val landed = landing(form, master, user, given)
        val start = landed.start
        val made = component(landed, master, recurrence = true, start = start)
            .let { made -> if (master != null && landed.allday && master.property("DTSTART")?.let { CalendarsMapping.date(it) } == false) unclocked(made, opens(master, user)) else made }
        val first = master?.let { begins(it, user) } ?: 0L
        // A series that no longer repeats has no occurrences left to replace.
        val kept = if (master != null && recurs(master) && !recurs(made)) emptyList() else unopened(overrides, form, user)
        if (master == null || first == 0L) return listOf(made) + kept
        val source = repeats(master, user)
        val target = repeats(form, user)
        // Measured between the starts as they are written, so a start
        // written at a time the clocks skip moves from its reading. The
        // rule's weekdays move as the start's does ([turn]).
        val clock = { seconds: Long, zone: ZoneId -> LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), zone) }
        val before = reading(master.property("DTSTART"), first, source, user) ?: clock(first, source)
        val after = reading(made.property("DTSTART"), start, target, user) ?: clock(start, target)
        val turned = turn(made, master, before, after, user, landed.recurrence.rule == null, landed.span)
        val head = turned.head
        val allday = (master.property("DTSTART")?.let { CalendarsMapping.date(it) } ?: false) to landed.allday
        // A move by months sets the start on its first occurrence's image
        // ([months]): what the series carries moves as far as that occurrence
        // did, the start's further jump only putting it on an occurrence.
        val origin = landed.span?.let { master.value("RRULE").takeIf { rule -> rule.isNotBlank() } }
            ?.let { rule -> occurrences(rule, before, before.plusYears(10))?.firstOrNull() } ?: before
        val shift = shifting(first, start, source, target, user, origin, after, turned.ruled, allday)
        if (shift.still) return listOf(head) + kept
        // An exclusion or override that named an occurrence and names none
        // of the series moved goes; one that named none stays as it was, but
        // where the series is made all day, which would take it to exclude
        // its day ([voided]).
        val whole = !allday.first && allday.second
        val listing = if (whole) voided(master, user) else master
        val stale = if (whole) emptySet() else void(master, user).map { shift(CalendarsMapping.moment(it, user) / 1000, it) }.toSet()
        val series = ended(pruned(relisted(head, listing, Long.MIN_VALUE, shift, user), user, stale), master, shift, user, landed.recurrence.rule == null)
        return listOf(series) +
            carried(kept, head, Long.MIN_VALUE, shift, user, keep = { was, now -> !names(master, was, user) || names(series, now, user) })
    }
    val own = overrides.firstOrNull { matches(it, form.occurrence, user) }
    // A new override's reminders are the ones the form showed, the series'.
    val replaced = component(
        form,
        own,
        recurrence = false,
        start = form.start,
        identifier = if (form.occurrence > 0) naming("RECURRENCE-ID", master, form.occurrence, user, given) else null,
        alarmed = own ?: master,
    )
    // An override for this and future occurrences found there goes on
    // governing those after this one ([reanchored]); the edit is this one's alone.
    val anchored = own?.takeIf { form.occurrence > 0 && ranged(it) }?.let { reanchored(it, master, form.occurrence, user, overrides) }
    return listOf(master) + overrides.filterNot { matches(it, form.occurrence, user) } + listOfNotNull(anchored) + replaced
}

/**
 * The editor's form for a stored `VEVENT`, read in the [user]'s zone where
 * it names none. With [occurrence] set, the form is moved onto that
 * occurrence of the series: the master's own form, shifted by the distance
 * from the series' start, which is what a change to this occurrence and the
 * ones after it starts from. An event with neither `DTEND` nor `DURATION`
 * ends where it starts, as the server reads it.
 */
fun draft(component: EventComponent, user: String, occurrence: Long = 0): EventForm {
    val starts = component.property("DTSTART")
    val allday = starts != null && CalendarsMapping.date(starts)
    val start = starts?.let { CalendarsMapping.moment(it, user) / 1000 } ?: 0L
    val length = component.property("DTEND")?.let { CalendarsMapping.moment(it, user) / 1000 - start }
        ?: component.value("DURATION").takeIf { it.isNotBlank() }?.let { CalendarsMapping.seconds(it) }
        ?: if (allday) 86_400L else 0L
    val zone = written(component, user)
    val form = EventForm(
        title = component.value("SUMMARY"),
        start = start,
        finish = start + length,
        allday = allday,
        zone = zone,
        location = component.value("LOCATION"),
        colour = component.value("COLOR"),
        url = component.value("URL"),
        tentative = tentative(component),
        description = descriptionText(component.value("DESCRIPTION")),
        original = component.value("DESCRIPTION"),
        recurrence = recurrence(component.value("RRULE"), zone.start, if (allday) 0L else start),
        reminders = alarms(component).mapNotNull(::alarmMinutes).distinct(),
        floating = if (CalendarsMapping.floating(starts)) user else "",
        reading = if (allday) Reading() else stored(component, zone, user),
    )
    return if (occurrence > 0 && start != 0L) shifted(form, occurrence - start) else form
}

/** Whether a `VEVENT` is only tentative. */
fun tentative(component: EventComponent): Boolean =
    component.value("STATUS").equals("TENTATIVE", ignoreCase = true)

/** The form with both ends moved by [seconds], its length and zones kept. */
fun shifted(form: EventForm, seconds: Long): EventForm =
    if (seconds == 0L) form else form.copy(start = form.start + seconds, finish = form.finish + seconds)

/**
 * The form moved by whole [days], its start keeping its clock reading in its
 * own zone across a clock change, as the web editor moves a draft's days: a
 * reading the clocks skip or read twice is written as it reads and placed
 * where the server places it ([CalendarsMapping.placed]). Its end follows by
 * the form's length in elapsed time, which may land it the second time a
 * reading comes round, where it is held ([CalendarsMapping.held]): an hour
 * from London's first 01:30 on 27 October 2024 to its second, moved a day,
 * runs from 01:30 to 02:30. An all-day form moves by its dates. With [user],
 * as one occurrence alone moves, a start written in UTC moves by that zone's
 * clock instead, the user's, keeping the time of day it is drawn at there
 * across a clock change ([regional]), and stays written in UTC; the web
 * client moves a draft so (clockedDraft).
 */
fun advanced(form: EventForm, days: Long, user: String? = null): EventForm {
    if (days == 0L) return form
    if (form.allday) return shifted(form, days * 86_400)
    val zone = form.zone.start
    val opens = if (user != null && zone.isNotBlank() && regional(zone) == null) {
        val home = zoneOf(user)
        val moved = CalendarsMapping.placed(Instant.ofEpochSecond(form.start).atZone(home).toLocalDateTime().plusDays(days), home)
        Instant.ofEpochSecond(moved).atZone(zoneOf(zone)).toLocalDateTime()
    } else {
        (live(form.reading.start, form.start, zone) ?: Instant.ofEpochSecond(form.start).atZone(zoneOf(zone)).toLocalDateTime()).plusDays(days)
    }
    val start = CalendarsMapping.placed(opens, zoneOf(zone))
    return form.copy(start = start, finish = start + (form.finish - form.start), reading = Reading(opens, null))
}

/**
 * The instant the form starts. A timed form's start is one already; an
 * all-day form holds the UTC midnight of its first day, which begins for the
 * [user] at their own midnight, placed where the server places it when the
 * clocks skip or read it twice ([CalendarsMapping.placed]).
 */
fun instant(form: EventForm, user: String): Long {
    if (!form.allday) return form.start
    val day = Instant.ofEpochSecond(form.start).atZone(ZoneOffset.UTC).toLocalDate()
    return CalendarsMapping.placed(day.atStartOfDay(), zoneOf(user))
}

/**
 * The form a copy of a stored event opens on, as a new event of its own.
 * With [Scope.ONE] it is the occurrence at [occurrence] alone: its own
 * override, reminders and all, or the master moved onto it at its reading in
 * the series ([opening]), with the repeat cleared. With any other scope it is
 * the master, its repeat kept as written. Null when the event has no master
 * to copy.
 */
fun copied(carried: List<EventComponent>, occurrence: Long, scope: Scope, user: String, given: String? = null): EventForm? {
    val events = carried.filter { it.name.equals("VEVENT", ignoreCase = true) }
    val master = events.firstOrNull { !it.exception() } ?: return null
    val whole = draft(master, user)
    if (scope != Scope.ONE || occurrence == 0L) return whole
    val override = events.firstOrNull { it.exception() && matches(it, occurrence, user) }
    val own = override?.let { draft(it, user) } ?: drafted(master, occurrence, user, given)
    return own.copy(recurrence = Recurrence())
}

/**
 * The form a copy opens on when the form it is copied from holds edits, as
 * the web editor builds it: [Scope.ONE] is the form as it stands without its
 * repeat, the whole series is the form moved back onto the series' own start,
 * as saving it to the series would ([landing]), its length kept and its
 * rule's weekdays moved as that save moves them ([rolled]). Either is a
 * new event, of no occurrence. [carried] is the event as the server last sent
 * it, whose master says where the series repeats, and a floating time in it
 * is read in [user]'s zone.
 */
fun duplicate(
    form: EventForm,
    scope: Scope,
    carried: List<EventComponent>,
    user: String = form.zone.start.ifBlank { CalendarsMapping.UTC },
    given: String? = null,
): EventForm {
    val master = carried.firstOrNull { it.name.equals("VEVENT", ignoreCase = true) && !it.exception() }
    val moved = if (scope == Scope.ONE) form else landing(form, master, user, given)
    val recurrence = when {
        scope == Scope.ONE -> Recurrence()
        master == null -> form.recurrence
        else -> rolled(form.recurrence, moved, master, user)
    }
    return moved.copy(recurrence = recurrence, occurrence = 0, series = 0)
}

/**
 * The form a copy of an occurrence with no stored event to load opens on -
 * a subscription's or a birthday - built from the occurrence as listed: one
 * event of its title, span, zones, location and description, with the
 * [reminder] a new event gets. An all-day occurrence holds its dates as the
 * editor does, from the UTC midnight of its first day, and keeps its whole
 * days; a timed one keeps its ends, each read in the zone it was written
 * in, the [user]'s own where it names UTC ([regional]) and the start's
 * where it names none.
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
 * The series cut to end just before the occurrence at [occurrence]: the
 * master's rule gains an `UNTIL` there and loses any `COUNT`, and the
 * overrides and listed dates from that occurrence on are dropped. A series
 * that repeats by its listed dates alone, with no rule, loses those from the
 * occurrence on. Null when the occurrence is the series' first, since nothing
 * would be left, or when the event is no series. A floating time is read in
 * the [user]'s zone. [given] is the reading the listing gives the occurrence
 * where its zone skips it ([Instance.reading]), which a floating series is
 * cut before ([floatingBefore]).
 */
fun truncated(carried: List<EventComponent>, occurrence: Long, user: String = CalendarsMapping.UTC, given: String? = null): List<EventComponent>? {
    val events = carried.filter { it.name.equals("VEVENT", ignoreCase = true) }
    val master = events.firstOrNull { !it.exception() } ?: return null
    val starts = master.property("DTSTART") ?: return null
    val rule = master.value("RRULE")
    val first = begins(master, user)
    if ((rule.isBlank() && master.property("RDATE") == null) || first == 0L || occurrence <= first) return null
    // UNTIL is inclusive, and takes the form of DTSTART: the day before for
    // a whole-day series, otherwise the second before, in UTC, or as the
    // clock reads for a floating one, which UNTIL must be as well.
    val allday = CalendarsMapping.date(starts)
    val loose = CalendarsMapping.floating(starts)
    val until = if (loose && !allday) {
        floatingBefore(master, occurrence, user, given)
    } else {
        CalendarsMapping.stamp(
            "UNTIL",
            (occurrence - if (allday) 86_400L else 1L) * 1000,
            if (loose) user else CalendarsMapping.UTC,
            allday,
            loose,
        ).value
    }
    val parts = rule.split(";").filterNot {
        it.uppercase().startsWith("UNTIL=") || it.uppercase().startsWith("COUNT=")
    } + "UNTIL=$until"
    val (before, _) = dates(master.properties, occurrence, Shift(0, ZoneOffset.UTC, ZoneOffset.UTC, user), user)
    val properties = master.properties.filterNot { listed(it) }.map {
        if (it.name.equals("RRULE", ignoreCase = true)) it.copy(value = parts.joinToString(";")) else it
    } + before
    val kept = events.filter { it.exception() && key(it, user).let { at -> at == 0L || at < occurrence } }
    return listOf(master.copy(properties = properties)) + kept
}

/**
 * The floating `UNTIL` that cuts [master]'s floating series just before the
 * occurrence at [occurrence], as the [user]'s clock reads. The server bounds
 * a floating `UNTIL` by the readings the rule builds at, not by the instants
 * they resolve to, so it is the second before the reading the occurrence is
 * written at ([occurred], from [given] where the listing gives it): an
 * occurrence at 02:30 on New York's 10 March 2024, which the clocks skip and
 * the server places at 03:30, is cut at 02:29:59, where the reading of the
 * second before, 03:29:59, would let it in. Where no reading names it, the
 * second time a reading the clocks read twice comes round, it is the last
 * reading that names an instant before it: London's second 01:30 on 27
 * October 2024 is cut at 01:59:59, the end of the first hour, keeping the
 * first 01:30, where the reading of the second before, 01:29:59, would cut
 * it off. The web client cuts a floating series the same way.
 */
private fun floatingBefore(master: EventComponent, occurrence: Long, user: String, given: String? = null): String {
    val zone = zoneOf(user)
    occurred(master, occurrence, zone, user, given)?.let { reading ->
        return CalendarsMapping.stamp("UNTIL", reading.minusSeconds(1), "", true).value
    }
    val named = { clock: LocalDateTime -> CalendarsMapping.placed(clock, zone) < occurrence }
    var last = LocalDateTime.ofInstant(Instant.ofEpochSecond(occurrence - 1), zone)
    // By as long as the clocks went back, every reading names the
    // occurrence or later.
    var beyond = last.plusSeconds(occurrence - CalendarsMapping.placed(last, zone))
    while (ChronoUnit.SECONDS.between(last, beyond) > 1) {
        val middle = last.plusSeconds(ChronoUnit.SECONDS.between(last, beyond) / 2)
        if (named(middle)) last = middle else beyond = middle
    }
    return CalendarsMapping.stamp("UNTIL", last, "", true).value
}

/**
 * An edit of the occurrence at [occurrence] and every one after it: the
 * series is cut in two. The first of the pair is the old event, ending just
 * before the occurrence; the second is a new event whose master is [form],
 * the series as it now goes on from there, so the form's dates are where
 * this occurrence lands. The old overrides and listed dates from the cut
 * onwards move to the new event, shifted as the form shifted the occurrence,
 * from the clock where the series repeated to the one where it now repeats
 * ([shifting]), except the override of the occurrence the form was opened on,
 * which the form replaces, and one that then names none of its occurrences;
 * a new event that does not repeat takes none of them. The new rule's
 * weekdays move as its start did ([turn]), and it keeps the old one's end,
 * moved with it ([ended]); a `COUNT` is left for the
 * server to shorten by the occurrences the old event keeps ([counted]). Null
 * when the occurrence is the series' first, which makes the edit one of the
 * whole series. [given] is the reading the listing gives the occurrence where its
 * zone skips it ([occurred]). [listed] is where the listing placed an
 * occurrence an override for this and future occurrences governs, which the
 * form opened on ([governing]): the form starts there, at the override's
 * offset from the series' time, so the overrides carried name the new
 * series' occurrences as far on as its start, offset included, while their
 * own times move only as far as the form moved from where it opened. A move
 * its rule cannot carry is refused ([Immovable]).
 */
fun split(
    carried: List<EventComponent>,
    form: EventForm,
    occurrence: Long,
    user: String,
    given: String? = null,
    listed: Long? = null,
): Pair<List<EventComponent>, List<EventComponent>>? {
    val before = truncated(carried, occurrence, user, given) ?: return null
    val events = carried.filter { it.name.equals("VEVENT", ignoreCase = true) }
    val master = events.first { !it.exception() }
    val source = repeats(master, user)
    val target = repeats(form, user)
    // Measured from the occurrence's reading in the series to the new
    // series' start as it is written, as a move of the whole series is. The
    // dates the series carries and its overrides move as its own time of day
    // does, from the one the rule gives that day: from a date it lists at
    // another time of day, 15:00 in a series at 09:00, they move as far as
    // the series' time of day moves, so an exclusion goes on naming the
    // occurrence it excludes. The date cut at moves as the occurrence does.
    val clock = { seconds: Long, zone: ZoneId -> LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), zone) }
    val cut = occurred(master, occurrence, source, user, given) ?: clock(occurrence, source)
    // Made all day, the new series' rule drops the times of day that name
    // only its own start's ([unclocked]): the occurrence cut at where the
    // rule gives it, else the rule's own time of day that day, as at a date
    // it lists at another.
    val made = component(form, master, recurrence = true, start = form.start).let { made ->
        if (!form.allday || master.property("DTSTART")?.let { CalendarsMapping.date(it) } != false) return@let made
        val times = made.value("RRULE").takeIf { it.isNotBlank() }?.let { times(it, opens(master, user)) }
        val own = if (times == null || cut.toLocalTime() in times) cut else times.singleOrNull()?.let { cut.toLocalDate().atTime(it) } ?: cut
        unclocked(made, own)
    }
    if (!recurs(made)) return before to listOf(made)
    // A rule more often than daily steps from its start: cut at a date
    // listed between its steps, the new series cannot step from both, while
    // the rule written means the master's ([same]); one the settings wrote
    // anew steps from the cut.
    if (same(made.value("RRULE"), master.value("RRULE")) && !stepping(master.value("RRULE"), opens(master, user), cut)) throw Immovable()
    val to = reading(made.property("DTSTART"), form.start, target, user) ?: clock(form.start, target)
    val day = clocked(master, user)?.let { cut.toLocalDate().atTime(it.toLocalTime()) } ?: cut
    val allday = (master.property("DTSTART")?.let { CalendarsMapping.date(it) } ?: false) to form.allday
    val opened = shifting(occurrence, form.start, source, target, user, cut, to, allday = allday)
    val turned = turn(made, master, day, to, user, form.recurrence.rule == null)
    val head = turned.head
    val shift = shifting(occurrence, form.start, source, target, user, day, to, turned.ruled, allday)
    val second = !form.allday && CalendarsMapping.held(form.start, form.zone.start.ifBlank { CalendarsMapping.UTC })
    // A series made all day drops the exclusions that excluded nothing ([voided]).
    val listing = if (!allday.first && allday.second) voided(master, user) else master
    val series = relisted(head, listing, occurrence, shift, user, opened)
        .let { if (second) seconded(it, form.start, user) else it }
        .let { pruned(it, user) }
        .let { ended(it, master, shift, user, form.recurrence.rule == null) }
    // Opened where a governing override drew the occurrence, the overrides'
    // own times move only as far as the form moved from there: short of
    // their occurrences by that override's offset from the series' time.
    val offset = listed?.let { at -> ChronoUnit.SECONDS.between(cut, clock(at, source)) } ?: 0L
    // An override whose occurrence the new series no longer has goes.
    val kept = carried(unopened(events.filter { it.exception() }, form, user), head, occurrence, shift, user, opened, less = offset)
        .filter { override -> override.property("RECURRENCE-ID")?.let { names(series, it, user) } == true }
    return before to listOf(counted(series, master, occurrence, second, user)) + kept
}

/**
 * Whether the reading [at] is on the steps of [rule], one repeating more
 * often than daily from the reading [start]: at a time of day it gives, each
 * finer part it names none of its start's, and a whole number of its
 * intervals on. Any reading is, for a rule repeating daily or less often. The
 * web client reads a rule's steps the same way (gives).
 */
private fun stepping(rule: String, start: LocalDateTime, at: LocalDateTime): Boolean {
    val parts = rule.split(";").filter { it.contains('=') }.associate { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim() }
    val unit = when (parts["FREQ"]?.uppercase()) {
        "HOURLY" -> 3_600L
        "MINUTELY" -> 60L
        "SECONDLY" -> 1L
        else -> return true
    }
    val interval = (parts["INTERVAL"]?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
    val sizes = listOf(3_600L, 60L, 1L)
    val own = listOf(start.hour, start.minute, start.second)
    val read = listOf(at.hour, at.minute, at.second)
    for ((index, name) in listOf("BYHOUR", "BYMINUTE", "BYSECOND").withIndex()) {
        val named = parts[name]?.split(",")?.map { it.trim().toIntOrNull() ?: return true }
        if (named != null) {
            if (read[index] !in named) return false
        } else if (sizes[index] < unit && read[index] != own[index]) {
            return false
        }
    }
    val taken = Math.floorDiv(at.toEpochSecond(ZoneOffset.UTC), unit) - Math.floorDiv(start.toEpochSecond(ZoneOffset.UTC), unit)
    return taken >= 0 && taken % interval == 0L
}

/**
 * The reading [master]'s series starts at, on the clock it repeats on, where
 * its rule gives every occurrence at that time of day: daily, weekly,
 * monthly or yearly, naming no hours, minutes or seconds. Null for any other,
 * and for a series of whole days.
 */
private fun clocked(master: EventComponent, user: String): LocalDateTime? {
    val starts = master.property("DTSTART") ?: return null
    if (CalendarsMapping.date(starts)) return null
    val parts = master.value("RRULE").split(";").map { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim().uppercase() }
    if (parts.none { it.first == "FREQ" && it.second in listOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY") }) return null
    if (parts.any { it.first in listOf("BYHOUR", "BYMINUTE", "BYSECOND") }) return null
    return opens(master, user)
}

/**
 * The reading [component] starts at on the clock it repeats on: as written
 * where that names its start, else as its start reads.
 */
private fun opens(component: EventComponent, user: String): LocalDateTime {
    val zone = repeats(component, user)
    val first = begins(component, user)
    return reading(component.property("DTSTART"), first, zone, user) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(first), zone)
}

/**
 * Whether [moment] is an occurrence of [series]: its start, a date it lists,
 * or one its rule gives, at a time of day the rule gives ([times]), its
 * start's where it names none, on a day the rule gives ([generates]). A rule
 * whose days or times are not read may give any. An all-day series'
 * occurrences are its days: a [date] names its own, and a time names one only
 * at that day's midnight on the [user]'s clock, where the server places the
 * day for them, so 00:00 UTC in a London summer names none. A [date] of a
 * timed series is read at that midnight too, as the server reads it: 14 July
 * names a London series' 00:00 that day, in summer time.
 */
private fun names(series: EventComponent, moment: Long, user: String, date: Boolean = false): Boolean {
    val starts = series.property("DTSTART")
    val whole = starts != null && CalendarsMapping.date(starts)
    val local = LocalDateTime.ofInstant(Instant.ofEpochSecond(moment), zoneOf(user))
    val dated = when {
        !whole -> null
        date -> Instant.ofEpochSecond(moment).atZone(ZoneOffset.UTC).toLocalDate()
        local.toLocalTime() == LocalTime.MIDNIGHT -> local.toLocalDate()
        else -> return false
    }
    // The day's own instant, as the series' dates are read, and a date's on
    // a timed series at the user's midnight.
    val at = when {
        dated != null -> dated.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        date -> CalendarsMapping.placed(Instant.ofEpochSecond(moment).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(), zoneOf(user))
        else -> moment
    }
    if (at == begins(series, user) || at in listings(series, user)) return true
    val rule = series.value("RRULE").takeIf { it.isNotBlank() } ?: return false
    if (at < begins(series, user)) return false
    val start = opens(series, user)
    val zone = repeats(series, user)
    val days = untimed(rule)
    if (dated != null) return generates(days, start.toLocalDate(), dated) ?: true
    val times = times(rule, start) ?: return true
    val day = LocalDateTime.ofInstant(Instant.ofEpochSecond(at), zone).toLocalDate()
    return listOf(day.minusDays(1), day, day.plusDays(1)).any { near ->
        (generates(days, start.toLocalDate(), near) ?: return true) && times.any { CalendarsMapping.placed(near.atTime(it), zone) == at }
    }
}

/** Whether the date [property] holds, one value, is an occurrence of [series] ([names]). */
private fun names(series: EventComponent, property: EventProperty, user: String): Boolean =
    names(series, CalendarsMapping.moment(property, user) / 1000, user, CalendarsMapping.date(property))

/** [series] without the exclusions that name none of its occurrences ([names]), but those at [stale], which named none before a move either. */
private fun pruned(series: EventComponent, user: String, stale: Set<Long> = emptySet()): EventComponent {
    if (series.property("EXDATE") == null) return series
    return series.copy(
        properties = series.properties.mapNotNull { property ->
            if (!property.name.equals("EXDATE", ignoreCase = true)) return@mapNotNull property
            val kept = property.value.split(",").filter { value ->
                val single = property.copy(value = value.trim())
                CalendarsMapping.moment(single, user) / 1000 in stale || names(series, single, user)
            }
            if (kept.isEmpty()) null else property.copy(value = kept.joinToString(","))
        },
    )
}

/** Each exclusion of [master]'s, one value apiece, that names none of its occurrences ([names]): it excluded nothing. */
private fun void(master: EventComponent, user: String): List<EventProperty> =
    master.all("EXDATE")
        .flatMap { property -> property.value.split(",").map { property.copy(value = it.trim().substringBefore("/")) } }
        .filter { !names(master, it, user) }

/**
 * [master] without the exclusions that excluded nothing ([void]), as a series
 * made all day drops them: each would otherwise name its whole day. A date it
 * lists that an exclusion cancels, as a delete of that occurrence alone
 * leaves one, goes first, so the exclusion goes with it unless it excludes
 * another occurrence too.
 */
private fun voided(master: EventComponent, user: String): EventComponent {
    val excluded = master.all("EXDATE").flatMap { property ->
        property.value.split(",").map { compared(property.copy(value = it.trim().substringBefore("/")), user) }
    }.filter { it != 0L }.toSet()
    val listed = master.copy(
        properties = master.properties.mapNotNull { property ->
            if (!property.name.equals("RDATE", ignoreCase = true)) return@mapNotNull property
            val kept = property.value.split(",").filter { compared(property.copy(value = it.trim().substringBefore("/")), user) !in excluded }
            if (kept.isEmpty()) null else property.copy(value = kept.joinToString(","))
        },
    )
    val dropped = void(listed, user).toSet()
    if (dropped.isEmpty()) return listed
    return listed.copy(
        properties = listed.properties.mapNotNull { property ->
            if (!property.name.equals("EXDATE", ignoreCase = true)) return@mapNotNull property
            val kept = property.value.split(",").filter { property.copy(value = it.trim().substringBefore("/")) !in dropped }
            if (kept.isEmpty()) null else property.copy(value = kept.joinToString(","))
        },
    )
}

/**
 * A series as a move writes it ([turn]): [head], with, where an ordinal
 * weekday turned, where the occurrences the old rule gives land ([ruled]).
 */
private class Turned(val head: EventComponent, val ruled: Ruled? = null)

/**
 * [head], the series written from [master]'s as its start moves from the
 * reading [from] to [to] on the clock it repeats on, with the times of day
 * its rule names moved as far as its start's ([clocking]) and its days as
 * its start's ([turning]), while its weekdays are the ones [master]'s rule
 * names, any ordinal left off ([bare]): weekdays the editor set otherwise are
 * as set. A rule that cannot carry the move, or that no move can be read from
 * ([malformed]), refuses it ([Immovable]). Weekdays the [settings] wrote are
 * written in their order, Sunday first, once turned. [span] is how its
 * occurrences move where a move by months set its start ([EventForm.span]).
 */
private fun turn(
    head: EventComponent,
    master: EventComponent,
    from: LocalDateTime,
    to: LocalDateTime,
    user: String,
    settings: Boolean = false,
    span: Span? = null,
): Turned {
    val rule = head.property("RRULE") ?: return Turned(head)
    if (from != to && malformed(rule.value)) throw Immovable()
    if (bare(rule.value) != bare(master.value("RRULE"))) return Turned(head)
    // Its times of day move as the occurrence a move by months moved, which
    // its start, taking its first occurrence's time, may not have ([Span]).
    val moving = span?.from ?: from
    val landing = span?.to ?: to
    val timed = clocking(rule.value, opens(master, user), moving, landing) ?: throw Immovable()
    val turn = turning(timed, from.toLocalDate(), to.toLocalDate(), span) ?: throw Immovable()
    // The dates the series carries land as the turned rule gives them only
    // where the rule written means the master's ([same]), less the times of
    // day it named where it is made all day ([unclocked]); under one the
    // settings wrote otherwise they move as far as the start, as the preview
    // draws them ([landings]).
    val whole = head.property("DTSTART")?.let { CalendarsMapping.date(it) } == true && master.property("DTSTART")?.let { CalendarsMapping.date(it) } == false
    val meant = master.value("RRULE").let { if (whole) untimed(it) else it }
    val ruled = turn.day?.takeIf { same(rule.value, meant) }?.let { day ->
        Ruled(master.value("RRULE"), opens(master, user), day, moving.toLocalTime(), landing.toLocalTime())
    }
    val written = if (settings) ordered(turn.rule) else turn.rule
    if (written == rule.value) return Turned(head, ruled)
    return Turned(head.copy(properties = head.properties.map { if (it === rule) it.copy(value = written) else it }), ruled)
}

/** [rule] with the plain weekdays it names in the settings' order, Sunday first ([Recurrence.rule]). */
private fun ordered(rule: String): String = rule.split(";").joinToString(";") { part ->
    val tokens = part.substringAfter("=").split(",").map { it.trim().uppercase() }
    if (!part.substringBefore("=").trim().equals("BYDAY", ignoreCase = true) || !tokens.all { it in WEEKDAYS }) part
    else part.substringBefore("=") + "=" + tokens.sortedBy { WEEKDAYS.indexOf(it) }.joinToString(",")
}

/**
 * Whether the rules [one] and [other] give the same occurrences but for how
 * they end: the same frequency, interval and `BY` parts, whatever their
 * `UNTIL` or `COUNT`, week start or order. The editor may write a rule read
 * from the server with its end in another form ([Recurrence.rule]), and the
 * settings may write the rule anew, as the same rule. The web client compares
 * them the same way.
 */
internal fun same(one: String?, other: String?): Boolean = meaning(one) == meaning(other)

/** What [rule] gives, as [same] compares it: its frequency, interval and `BY` parts, each a set of plain items. */
private fun meaning(rule: String?): Map<String, Set<String>>? {
    if (rule.isNullOrBlank()) return null
    val parts = rule.split(";").filter { it.contains('=') }
        .associate { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim().uppercase() }
    return (parts.filterKeys { it == "FREQ" || it.startsWith("BY") } + ("INTERVAL" to (parts["INTERVAL"] ?: "1")))
        .mapValues { (_, value) -> value.split(",").map { item -> item.trim().toIntOrNull()?.toString() ?: item.trim() }.toSet() }
}

/**
 * [made], a series being made all day from one starting at the reading
 * [start], without the times of day its rule names where they name only the
 * start's own, which a date cannot carry beside it. One naming other times,
 * several a day, or repeating more often than daily is refused
 * ([Immovable]), as no day can hold them.
 */
private fun unclocked(made: EventComponent, start: LocalDateTime): EventComponent {
    val rule = made.property("RRULE")?.takeIf { it.value.isNotBlank() } ?: return made
    val written = unclocked(rule.value, start)
    if (written == rule.value) return made
    return made.copy(properties = made.properties.map { if (it === rule) it.copy(value = written) else it })
}

/** [rule] as [unclocked] writes a series' rule made all day from the reading [start]. */
private fun unclocked(rule: String, start: LocalDateTime): String {
    val parts = rule.split(";")
    fun named(part: String) = part.substringBefore("=").trim().uppercase()
    fun value(part: String) = part.substringAfter("=").trim().uppercase()
    if (parts.any { named(it) == "FREQ" && value(it) in listOf("HOURLY", "MINUTELY", "SECONDLY") }) throw Immovable()
    val own = mapOf("BYHOUR" to start.hour, "BYMINUTE" to start.minute, "BYSECOND" to start.second)
    val times = parts.filter { named(it) in own }
    if (times.isEmpty()) return rule
    if (times.any { time -> value(time).split(",").map { it.trim().toIntOrNull() } != listOf(own[named(time)]) }) throw Immovable()
    return parts.filterNot { named(it) in own }.joinToString(";")
}

/** [rule] without the times of day it names, whose days [generates] reads. */
private fun untimed(rule: String): String =
    rule.split(";").filterNot { it.substringBefore("=").trim().uppercase() in listOf("BYHOUR", "BYMINUTE", "BYSECOND") }.joinToString(";")

/**
 * The times of day a daily or longer [rule] gives: each hour it names with
 * each minute and second, [start]'s, the series' own start's, where it names
 * none. Null where one will not read.
 */
private fun times(rule: String, start: LocalDateTime): Set<LocalTime>? {
    val parts = rule.split(";").associate { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim() }
    val own = listOf(start.hour, start.minute, start.second)
    val given = listOf("BYHOUR", "BYMINUTE", "BYSECOND").mapIndexed { index, name ->
        parts[name]?.split(",")?.map { it.trim().toIntOrNull() ?: return null } ?: listOf(own[index])
    }
    return given[0].flatMap { hour -> given[1].flatMap { minute -> given[2].mapNotNull { second -> runCatching { LocalTime.of(hour, minute, second) }.getOrNull() } } }.toSet()
}

/**
 * The weekdays [rule] names, any ordinal left off, as the editor's weekday
 * buttons show them: a monthly rule's second Tuesday, switched to weekly in
 * the settings with Tuesday still set, names the master's weekday still, and
 * turns with a move. Null for none.
 */
private fun bare(rule: String?): Set<String>? = weekdays(rule)?.map { it.takeLast(2) }?.toSet()

/**
 * Whether [rule] is one no move can be read from, which a move of its series
 * refuses, as the web client does: one with whitespace anywhere, a part that
 * is not a name and a value (an empty one, as after a last semicolon, names
 * nothing), a frequency that is not one of the seven, a sign or anything but
 * digits in an hour, minute, second, month, interval or count, an empty item
 * in a list, a number out of its part's range, an interval or count below 1,
 * an ordinal weekday of 0 or past 53 either way, or a weekday that is not one.
 */
internal fun malformed(rule: String): Boolean {
    if (rule.any { it.isWhitespace() }) return true
    val parts = mutableMapOf<String, String>()
    for (part in rule.split(";")) {
        if (part.isEmpty()) continue
        val at = part.indexOf('=')
        if (at <= 0) return true
        parts[part.substring(0, at).uppercase()] = part.substring(at + 1).uppercase()
    }
    if (parts["FREQ"] !in FREQUENCIES) return true
    val unsigned = Regex("\\d+")
    val signed = Regex("[+-]?\\d+")
    val ranges = listOf(
        Triple("BYSECOND", 0L..59L, false), Triple("BYMINUTE", 0L..59L, false), Triple("BYHOUR", 0L..23L, false),
        Triple("BYMONTH", 1L..12L, false), Triple("BYMONTHDAY", 1L..31L, true), Triple("BYYEARDAY", 1L..366L, true),
        Triple("BYWEEKNO", 1L..53L, true), Triple("BYSETPOS", 1L..366L, true),
    )
    for ((name, range, sign) in ranges) {
        for (item in parts[name]?.split(",") ?: continue) {
            if (!(if (sign) signed else unsigned).matches(item)) return true
            if (kotlin.math.abs(item.toLongOrNull() ?: return true) !in range) return true
        }
    }
    parts["BYDAY"]?.split(",")?.forEach { item ->
        val match = Regex("([+-]?\\d+)?(SU|MO|TU|WE|TH|FR|SA)").matchEntire(item) ?: return true
        val nth = match.groupValues[1].takeIf { it.isNotEmpty() }?.let { kotlin.math.abs(it.toLongOrNull() ?: return true) } ?: 1L
        if (nth !in 1L..53L) return true
    }
    parts["WKST"]?.let { if (it !in WEEKDAYS) return true }
    for (name in listOf("INTERVAL", "COUNT")) {
        val value = parts[name] ?: continue
        if (!unsigned.matches(value) || (value.toLongOrNull() ?: return true) < 1) return true
    }
    return false
}

/** The frequencies a rule may name (RFC 5545 3.3.10). */
private val FREQUENCIES = setOf("SECONDLY", "MINUTELY", "HOURLY", "DAILY", "WEEKLY", "MONTHLY", "YEARLY")

/**
 * [rule] for a series whose start moves from the reading [from] to [to] on
 * the clock it repeats on, with the times of day it names moved as far: each
 * time it gives, every hour it names (`BYHOUR`) with every minute
 * (`BYMINUTE`) and second (`BYSECOND`), so the series goes on giving its start
 * and the dates it carries, moved as far, go on naming its occurrences.
 * 09:00 and 17:00 daily, its 17:00 moved to 18:00, are 10:00 and 18:00. A
 * part it names none of is [start]'s, the series' own start's, but for a rule
 * repeating more often than daily, whose part it steps by and those above it
 * give every value: hourly at 09:00, 10:00 and 11:00 moved an hour is 10:00,
 * 11:00 and 12:00. Every part it names is written sorted and as plain
 * numbers, and a part it names none of is named where the moved start no
 * longer gives it, but never by a rule repeating more often than daily. The
 * rule as written where it names no time of day, where the move is of whole
 * days, or none, and the new start needs no part named (a cut at a date
 * listed at another minute does), and where its times do not read and
 * nothing moves. Null where the moved times cannot be written so: where one
 * lands on another day than the start does and the rule names anything but
 * its times, interval, end and week start, or is daily every so many days,
 * which would then give it on the wrong day, as 23:00 on Mondays moved to
 * 01:00; where the moved times are no longer each hour with each minute and
 * second; where a rule repeating more often than daily would have to name a
 * part, or, stepping every so many hours, minutes or seconds, would carry
 * some of its times onto another step than others; and where its times do
 * not read. A daily rule picking no days gives each time every day, so a
 * time moved past midnight is its next day's. The web client moves them the
 * same way.
 */
internal fun clocking(rule: String, start: LocalDateTime, from: LocalDateTime, to: LocalDateTime): String? {
    val parts = rule.split(";")
    fun named(part: String) = part.substringBefore("=").trim().uppercase()
    fun value(name: String) = parts.firstOrNull { named(it) == name }?.substringAfter("=")?.trim()?.uppercase()
    val names = listOf("BYHOUR", "BYMINUTE", "BYSECOND")
    val distance = ChronoUnit.SECONDS.between(from, to)
    // Times that do not read are written as read where nothing moves, and
    // refuse a move.
    val read = names.map { name -> value(name)?.split(",")?.map { it.trim().toIntOrNull() ?: return if (distance == 0L) rule else null }?.toSet() }
    val day = 86_400L
    val whole = Math.floorMod(distance, day) == 0L
    val frequency = value("FREQ").orEmpty()
    // The part a rule repeating more often than daily steps by, and those
    // above it, which it gives every value of where it names none; every
    // other part it names none of is its start's.
    val steps = when (frequency) {
        "HOURLY" -> 0
        "MINUTELY" -> 1
        "SECONDLY" -> 2
        else -> -1
    }
    // A move of whole days of one more often than daily leaves its times as
    // written.
    if (steps >= 0 && whole) return rule
    val sizes = listOf(24, 60, 60)
    val own = listOf(start.hour, start.minute, start.second)
    val given = read.mapIndexed { index, values -> values ?: if (index <= steps) (0 until sizes[index]).toSet() else setOf(own[index]) }
    // The times of day it gives, seconds from midnight.
    val times = given[0].flatMap { hour -> given[1].flatMap { minute -> given[2].map { second -> hour * 3_600L + minute * 60L + second } } }
    // One stepping every so many hours, minutes or seconds from its start
    // keeps each time on its steps: one carried into the next step, where
    // others are not, falls off them.
    if (steps >= 0 && (value("INTERVAL")?.toIntOrNull() ?: 1) > 1) {
        val unit = listOf(3_600L, 60L, 1L)[steps]
        val rest = Math.floorMod(distance, unit)
        if (times.map { (it % unit + rest) / unit }.toSet().size > 1) return null
    }
    val days = Math.floorDiv(from.toLocalTime().toSecondOfDay() + distance, day)
    val moved = times.map { it + distance }
    // Only a rule picking no days can carry a time past midnight: daily,
    // or more often, naming nothing but its times, its end and its week
    // start, and every day where daily.
    val allowed = setOf("FREQ", "INTERVAL", "COUNT", "UNTIL", "WKST") + names
    val plain = parts.filter { it.isNotBlank() }.all { named(it) in allowed } &&
        (steps >= 0 || (frequency == "DAILY" && (value("INTERVAL")?.toIntOrNull() ?: 1) == 1))
    // A rule naming no time of day keeps its text, but one more often than
    // daily picking days, whose times a move could carry past midnight onto a
    // day it does not give.
    if (read.all { it == null } && (steps < 0 || plain)) return rule
    if (!plain && moved.any { Math.floorDiv(it, day) != days }) return null
    val wrapped = moved.map { Math.floorMod(it, day) }.toSet()
    val after = listOf(
        wrapped.map { (it / 3_600).toInt() }.toSortedSet(),
        wrapped.map { (it % 3_600 / 60).toInt() }.toSortedSet(),
        wrapped.map { (it % 60).toInt() }.toSortedSet(),
    )
    if (after[0].size * after[1].size * after[2].size != wrapped.size) return null
    val opens = listOf(to.hour, to.minute, to.second)
    for (index in names.indices) {
        if (read[index] != null) continue
        // A part it names none of, every value still, or the moved start's.
        if (index <= steps) {
            if (after[index].size != sizes[index]) return null
        } else if (after[index] != setOf(opens[index]) && steps >= 0) {
            // More often than daily it never gains a part.
            return null
        }
    }
    // Every part it names is written moved, sorted and as plain numbers; one
    // it names none of is named where the moved start no longer gives it.
    val changes = names.indices
        .filter { index -> read[index] != null || (index > steps && after[index] != setOf(opens[index])) }
        .associate { index -> names[index] to after[index].joinToString(",") }
    // A move of whole days, or none, leaves the times as written, but for a
    // part the new start needs named, as a cut at a date listed at another
    // minute.
    if (whole && changes.keys.all { name -> read[names.indexOf(name)] != null }) return rule
    return (parts.map { part -> changes[named(part)]?.let { "${part.substringBefore("=")}=$it" } ?: part } +
        changes.filterKeys { name -> parts.none { named(it) == name } }.map { (name, value) -> "$name=$value" })
        .joinToString(";")
}

/**
 * [repeat], the repeat of a series copied from [master]'s to start where
 * [moved] does, with its times of day and days moved as a save of the whole
 * series moves them ([turn]), and its end ([ended]), while its weekdays are the ones [master]'s rule
 * names; one its rule cannot carry is refused ([Immovable]). Made all day, it
 * drops the times of day its rule names as the save does ([unclocked]).
 */
private fun rolled(repeat: Recurrence, moved: EventForm, master: EventComponent, user: String): Recurrence {
    val zone = moved.zone.start.ifBlank { CalendarsMapping.UTC }
    val loose = floats(moved)
    val written = repeat.rule(zone, moved.allday, loose) ?: return repeat
    val target = repeats(moved, user)
    val to = live(moved.reading.start, moved.start, target.id) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(moved.start), target)
    val start = opens(master, user)
    if (start != to && malformed(written)) throw Immovable()
    val rule = if (moved.allday && master.property("DTSTART")?.let { CalendarsMapping.date(it) } == false) unclocked(written, start) else written
    // As the occurrence moved where a move by months set the start, as the
    // save turns it ([EventForm.span]).
    val turned = if (bare(rule) != bare(master.value("RRULE"))) {
        rule
    } else {
        turning(clocking(rule, start, moved.span?.from ?: start, moved.span?.to ?: to) ?: throw Immovable(), start.toLocalDate(), to.toLocalDate(), moved.span)?.rule ?: throw Immovable()
    }
    // Its end moves with it, as the save moves it ([ended]), where the
    // settings did not write it.
    val allday = (master.property("DTSTART")?.let { CalendarsMapping.date(it) } ?: false) to moved.allday
    val now = if (repeat.rule == null) {
        turned
    } else {
        val shift = shifting(begins(master, user), moved.start, repeats(master, user), target, user, start, to, allday = allday)
        ended(turned, master.value("RRULE"), CalendarsMapping.stamp("DTSTART", moved.start * 1000, zone, moved.allday, loose), shift, user)
    }
    if (now == written) return repeat
    // The settings take the weekdays and week start the move gave them while
    // they can say the rule.
    val read = recurrence(now, zone, if (moved.allday) 0L else moved.start)
    return if (repeat.rule != null || !read.expressible) read else repeat.copy(days = read.days, week = read.week)
}

/**
 * Where the write puts each occurrence of [master]'s series from [from] on,
 * [Long.MIN_VALUE] for the whole series, once the series is written as
 * [series], where that is not as far on as the occurrence moved: from the
 * reading each is at on the clock the series repeated on to the one it lands
 * at on the clock it repeats on, as the write moves the dates the series
 * carries ([Shift]). Where its rule names another ordinal weekday
 * ([turning]), such as `3WE` for `2TU`, which no move by whole days draws, an
 * occurrence the rule gives lands on that weekday of its month, or year, as
 * far on as the start's, or on none, null, where the month has no such
 * weekday, but for a date the series lists, which goes as far on as the
 * start. Cut at a date the series lists at another time of day than its own
 * ([split]), the occurrences after it move as far as the series' time of day
 * does. [given] is the reading the listing gives the occurrence cut at
 * ([occurred]); [span], how the occurrences move where a move by months set
 * the series' start ([EventForm.span]). Null where every
 * occurrence lands as far on as the one moved, and for a rule that cannot
 * carry the move, which is not written.
 */
internal fun landings(
    master: EventComponent,
    series: EventComponent,
    from: Long,
    user: String,
    given: String? = null,
    span: Span? = null,
): ((LocalDateTime) -> LocalDateTime?)? {
    val source = repeats(master, user)
    val start = opens(master, user)
    val to = opens(series, user)
    val whole = from == Long.MIN_VALUE
    val cut = if (whole) start else occurred(master, from, source, user, given) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(from), source)
    val day = if (whole) cut else clocked(master, user)?.let { cut.toLocalDate().atTime(it.toLocalTime()) } ?: cut
    // A series made all day, whose rule the write took its times of day from
    // ([unclocked]), and whose occurrences land at their days' midnights.
    val allday = (master.property("DTSTART")?.let { CalendarsMapping.date(it) } ?: false) to (series.property("DTSTART")?.let { CalendarsMapping.date(it) } ?: false)
    val made = !allday.first && allday.second
    // Where the rule the move writes means the one it turned ([turn], [same]),
    // whatever end the write gave it, a count counted again included.
    val ruled = master.value("RRULE").takeIf { it.isNotBlank() }?.let { rule ->
        val timed = if (made) untimed(rule) else clocking(rule, start, span?.from ?: day, span?.to ?: to) ?: return null
        val turn = turning(timed, day.toLocalDate(), to.toLocalDate(), span) ?: return null
        turn.day?.takeIf { same(turn.rule, series.value("RRULE")) }?.let {
            Ruled(rule, start, it, (span?.from ?: day).toLocalTime(), (span?.to ?: to).toLocalTime())
        }
    }
    // A move by months measures what the rule does not give from the series'
    // first occurrence, which went as far as the one moved, as the write does
    // ([components]).
    val origin = master.value("RRULE").takeIf { whole && span != null && it.isNotBlank() }
        ?.let { rule -> occurrences(rule, start, start.plusYears(10))?.firstOrNull() } ?: day
    if (ruled == null && day == cut && origin == day) return null
    val shift = Shift(ChronoUnit.SECONDS.between(origin, to), source, repeats(series, user), user, ruled, allday = allday, days = ChronoUnit.DAYS.between(origin.toLocalDate(), to.toLocalDate()))
    // A date the series lists is never dropped: where the turned rule has no
    // day for it, it moves as far as the start, as the write moves it.
    val listed = listings(master, user)
    return { reading ->
        if (!whole && reading == cut) {
            to
        } else {
            shift.lands(reading, CalendarsMapping.placed(reading, source) in listed)
        }
    }
}

/**
 * [form], saved to the whole of [master]'s series, which the write made
 * [series], at the occurrence it was opened on where the write puts that
 * elsewhere than the form did ([landings]): on the day a turned ordinal
 * weekday, or a rule's moved day of the month, gives it, or, where that
 * gives it none, the series' next occurrence after it, else its start. It
 * goes on as that occurrence's form, as reading the event again would give
 * it, at the occurrence, its length kept. The web client goes on so
 * (savedDraft). Null where the write puts it where the form does.
 */
internal fun placing(form: EventForm, master: EventComponent, series: EventComponent, user: String, given: String? = null): EventForm? {
    if (form.occurrence <= 0) return null
    // As many months on as the save took them ([landing]).
    val lands = landings(master, series, Long.MIN_VALUE, user, given, landing(form, master, user, given).span) ?: return null
    val source = repeats(master, user)
    val target = repeats(series, user)
    val clock = { seconds: Long, zone: ZoneId -> LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), zone) }
    val was = occurred(master, form.occurrence, source, user, given) ?: clock(form.occurrence, source)
    val now = lands(was) ?: following(series, clock(form.occurrence, target), user) ?: opens(series, user)
    val start = CalendarsMapping.placed(now, target)
    return form.copy(
        start = start,
        finish = start + (form.finish - form.start),
        reading = if (form.allday) Reading() else Reading(now, null),
        occurrence = start,
    )
}

/**
 * The series' next real occurrence after the reading [after] on the clock it
 * repeats on: each time its rule gives from its start ([occurrences]), its
 * start only where the rule gives it, within its `COUNT`, counted from its
 * start, and before its `UNTIL`, and each date it lists, even one before its
 * start, as the server lists it, less those it excludes, an all-day
 * occurrence and a date's exclusion compared at the day's midnight on the
 * [user]'s clock; the earliest after [after], looking at least
 * ten years and two of the rule's periods past it. Null for none, and, but
 * for the dates it lists, for a rule it does not read ([generates]). The web
 * client looks for it the same way (following).
 */
internal fun following(series: EventComponent, after: LocalDateTime, user: String): LocalDateTime? {
    val start = opens(series, user)
    val zone = repeats(series, user)
    val whole = series.property("DTSTART")?.let { CalendarsMapping.date(it) } == true
    val local = zoneOf(user)
    val excluded = series.all("EXDATE").flatMap { property ->
        property.value.split(",").map { compared(property.copy(value = it.trim().substringBefore("/")), user) }
    }.toSet()
    val occurs = { at: LocalDateTime -> if (whole) CalendarsMapping.placed(at.toLocalDate().atStartOfDay(), local) else CalendarsMapping.placed(at, zone) }
    val moment = CalendarsMapping.placed(after, zone)
    val listed = series.all("RDATE").flatMap { property -> property.value.split(",").map { property.copy(value = it.trim().substringBefore("/")) } }
        .map { CalendarsMapping.moment(it, user) / 1000 to compared(it, user) }
        .filter { (at, named) -> at != 0L && at > moment && named !in excluded }
        .minOfOrNull { it.first }
        ?.let { LocalDateTime.ofInstant(Instant.ofEpochSecond(it), zone) }
    val rule = series.value("RRULE").takeIf { it.isNotBlank() } ?: return listed
    val parts = rule.split(";").filter { it.contains('=') }.associate { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim().uppercase() }
    val until = parts["UNTIL"]?.let { CalendarsMapping.moment(property("UNTIL", it), user) / 1000 }
    val count = parts["COUNT"]?.toIntOrNull()
    val interval = (parts["INTERVAL"]?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
    val period = when (parts["FREQ"]) {
        "YEARLY" -> after.plusYears(2 * interval)
        "MONTHLY" -> after.plusMonths(2 * interval)
        "WEEKLY" -> after.plusWeeks(2 * interval)
        "DAILY" -> after.plusDays(2 * interval)
        else -> after
    }
    val horizon = maxOf(after.plusYears(10), period)
    var given = 0
    // Without a COUNT, the occurrences before [after] need not be counted.
    for (at in occurrences(rule, start, horizon, if (count == null) after else null) ?: return listed) {
        // Each occurrence counts towards its COUNT, excluded or not.
        if (count != null && given >= count) break
        given += 1
        val instant = CalendarsMapping.placed(at, zone)
        if (until != null && instant > until) break
        if (at > after && occurs(at) !in excluded) return listOfNotNull(at, listed).min()
    }
    return listed
}

/**
 * The instant the listing compares the date [property] holds at, one value:
 * a day at its midnight on the [user]'s clock, where an all-day occurrence
 * and a date's exclusion are placed for them; a time as it is.
 */
private fun compared(property: EventProperty, user: String): Long {
    val moment = CalendarsMapping.moment(property, user) / 1000
    if (!CalendarsMapping.date(property)) return moment
    return CalendarsMapping.placed(Instant.ofEpochSecond(moment).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(), zoneOf(user))
}

/**
 * The readings [rule] gives a series starting at the reading [start], in
 * order, from it up to [horizon]: each time of day the rule gives ([times])
 * on each day it gives ([generates]), the start among them only where the
 * rule gives it, as the server lists them, or, for a rule more often
 * than daily, each of its steps from the start whose hour, minute and second
 * it names, or is the start's for one finer than it steps by, on a day its
 * other parts give, stepping no more than two million times. With [from],
 * those more than a day or a step before it are passed over unread. Null for
 * a rule whose days or times are not read.
 */
private fun occurrences(rule: String, start: LocalDateTime, horizon: LocalDateTime, from: LocalDateTime? = null): Sequence<LocalDateTime>? {
    val parts = rule.split(";").filter { it.contains('=') }.associate { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim().uppercase() }
    val unit = when (parts["FREQ"]) {
        "HOURLY" -> 3_600L
        "MINUTELY" -> 60L
        "SECONDLY" -> 1L
        else -> 0L
    }
    val days = untimed(rule)
    if (unit == 0L) {
        val times = times(rule, start)?.sorted() ?: return null
        if (generates(days, start.toLocalDate(), start.toLocalDate()) == null) return null
        return sequence {
            var day = maxOf(start.toLocalDate(), from?.toLocalDate()?.minusDays(1) ?: start.toLocalDate())
            while (!day.isAfter(horizon.toLocalDate())) {
                if (generates(days, start.toLocalDate(), day) == true) {
                    for (time in times) day.atTime(time).takeIf { it >= start && it <= horizon }?.let { yield(it) }
                }
                day = day.plusDays(1)
            }
        }
    }
    // The days a rule more often than daily picks, read as a daily rule's.
    val daily = (parts.filterKeys { it !in listOf("FREQ", "INTERVAL", "BYHOUR", "BYMINUTE", "BYSECOND") } + ("FREQ" to "DAILY"))
        .map { (name, value) -> "$name=$value" }.joinToString(";")
    if (generates(daily, start.toLocalDate(), start.toLocalDate()) == null) return null
    val named = listOf("BYHOUR", "BYMINUTE", "BYSECOND").map { name -> parts[name]?.split(",")?.map { it.trim().toIntOrNull() ?: return null } }
    val sizes = listOf(3_600L, 60L, 1L)
    val own = listOf(start.hour, start.minute, start.second)
    val step = unit * (parts["INTERVAL"]?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
    val skipped = from?.let { (ChronoUnit.SECONDS.between(start, it) / step - 1).coerceAtLeast(0L) } ?: 0L
    return sequence {
        var at = start.plusSeconds(skipped * step)
        // Each step, its finer parts the ones the rule names or the start's,
        // each day read once.
        var taken = 0
        var day: LocalDate? = null
        var gives = false
        while (at <= horizon && taken < 2_000_000) {
            taken += 1
            if (at.toLocalDate() != day) {
                day = at.toLocalDate()
                gives = generates(daily, start.toLocalDate(), at.toLocalDate()) == true
            }
            val values = listOf(at.hour, at.minute, at.second)
            val fits = (0..2).all { index -> sizes[index] < unit || named[index]?.contains(values[index]) != false }
            if (fits && gives) {
                val finer = (0..2).map { index -> if (sizes[index] < unit) named[index] ?: listOf(own[index]) else listOf(values[index]) }
                val found = finer[0].flatMap { hour -> finer[1].flatMap { minute -> finer[2].map { second -> at.toLocalDate().atTime(hour, minute, second) } } }
                for (time in found.sorted()) if (time >= start && time <= horizon) yield(time)
            }
            at = at.plusSeconds(step)
        }
    }
}

/** The weekdays a rule's `BYDAY` names, as written; null for none. */
private fun weekdays(rule: String?): Set<String>? =
    rule?.split(";")?.firstOrNull { it.substringBefore("=").trim().equals("BYDAY", ignoreCase = true) }
        ?.substringAfter("=")?.split(",")?.map { it.trim().uppercase() }?.filter { it.isNotEmpty() }?.toSet()

/**
 * A rule as a moved start leaves it ([turning]): [rule], and with [day] the
 * day an occurrence the old rule gives on a day lands on, where no move by
 * whole days gives it: where an ordinal weekday moved, or a monthly or yearly
 * rule picking its days of the month moved into another month; null for one
 * that has none, such as a fifth Tuesday in a month with four or the 31st in
 * a short month.
 */
internal class Turn(val rule: String, val day: ((LocalDate) -> LocalDate?)? = null)

/** [rule] as a series whose start moves from the day [from] to [to] writes it ([turning]); null where it cannot carry the move. */
internal fun turned(rule: String, from: LocalDate, to: LocalDate): String? = turning(rule, from, to)?.rule

/**
 * A move of a series whose rule names days the move cannot carry
 * ([turning]), or times of day it cannot move ([clocking]): nothing is
 * written, and the user is told to change the repeat in the editor, as the
 * web client refuses it.
 */
internal class Immovable : Exception("the series' rule cannot carry the move")

/**
 * [rule] for a series whose start moves from the day [from] to [to] on the
 * clock it repeats on, as the server counts only the starts its rule gives.
 * Plain weekdays move by as many days: every one of its `BYDAY`. A weekly
 * rule repeating every so many weeks, or picking positions in its weeks,
 * keeps its week start while each weekday stays in its week, and moves it
 * with them where one is carried past it, so weekdays that fell in one week
 * still do: Saturday and Sunday every other week, moved a day, are Sunday and
 * Monday from Tuesday. One ordinal weekday of a monthly or yearly rule, such
 * as `2TU` or `-1FR`, that [from] is becomes the one [to] is, counted from
 * the same end of its month, or of its year for a yearly rule naming no
 * month, and its occurrences land on that weekday of the month, or year, as
 * far on as the start's ([Turn.day]). Days of the month move by as many days
 * for a daily or weekly rule and, for a monthly or yearly one, as far as the
 * start's day of the month, counted from the end for a day counted from it
 * where the start is one of those, else from the start, so the 1st and the
 * last day moved from 1 February to 1 March stay the 1st and the last,
 * where each stays within the 28 every month has; days the move leaves where
 * they were are kept as written, whatever they are, as the 31st moved from
 * 31 January to 31 March. A monthly or yearly rule picking its days by the
 * days of the month it names, or its start's, carries each occurrence to its
 * month as far on, on its day moved as far, counted from the end for a day
 * counted from it ([Turn.day]). Its one month, [from]'s, follows a move into
 * another where it gives one day a month, by that or an ordinal weekday. Null
 * for a rule naming days the move cannot carry so: days of the year or weeks;
 * weekdays, repeating more often than daily; positions, but in a week; days
 * of the month past the 28th either way that the move changes; weekdays
 * beside days of the month, moved into another month; months, moved into
 * another, but that one; several ordinal weekdays, one [from] is not, or
 * ordinals beside plain weekdays or days of the month. A move within the day
 * changes nothing. A weekly rule's week start moves only where a weekday
 * leaves its week by the move, measured either way within the week. [span],
 * where given, is how the occurrence moved where a move by months set the
 * start ([EventForm.span]): the rule's ordinal weekday and days of the month
 * are read from it in place of the start, which the rule may not give, and
 * its occurrences move as it did. The web client moves
 * a rule's days the same way.
 */
internal fun turning(rule: String, from: LocalDate, to: LocalDate, span: Span? = null): Turn? {
    // The occurrence the move is read from: the one moved where a move by
    // months set the start ([months], [Span]), which the start may not be
    // one of, else the start. One moved within its day changes nothing.
    val moving = span?.from?.toLocalDate() ?: from
    val landing = span?.to?.toLocalDate() ?: to
    val days = ChronoUnit.DAYS.between(moving, landing)
    if (days == 0L) return Turn(rule)
    val parts = rule.split(";")
    fun named(part: String) = part.substringBefore("=").trim().uppercase()
    fun value(name: String) = parts.firstOrNull { named(it) == name }?.substringAfter("=")?.trim()?.uppercase()
    fun list(name: String) = value(name)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
    // A part the rule does not name yet goes on the end.
    fun write(changes: Map<String, String>) =
        (parts.map { part -> changes[named(part)]?.let { "${part.substringBefore("=")}=$it" } ?: part } +
            changes.filterKeys { name -> parts.none { named(it) == name } }.map { (name, value) -> "$name=$value" })
            .joinToString(";")
    val frequency = value("FREQ").orEmpty()
    val monthly = frequency == "MONTHLY" || frequency == "YEARLY"
    val tokens = list("BYDAY")
    val plain = tokens?.all { it in WEEKDAYS } == true
    // Days of the year and weeks no move carries, nor positions but in a
    // week, which move with its start (WKST, below), nor the weekdays of a
    // rule repeating more often than daily, as the web client refuses them.
    if (value("BYYEARDAY") != null || value("BYWEEKNO") != null) return null
    if (tokens != null && frequency in listOf("HOURLY", "MINUTELY", "SECONDLY")) return null
    if (value("BYSETPOS") != null && !(frequency == "WEEKLY" && plain)) return null
    val months = list("BYMONTH")?.map { it.toIntOrNull() ?: return null }
    val monthdays = list("BYMONTHDAY")?.map { it.toIntOrNull() ?: return null }
    if (monthdays != null && tokens != null && !plain) return null
    // How many months on the occurrences go: as far as that occurrence.
    val onward = (landing.year - moving.year) * 12L + landing.monthValue - moving.monthValue
    // Weekdays beside days of the month, such as Friday the 13th, give
    // another month's on other days.
    if (monthdays != null && tokens != null && onward != 0L) return null
    // One day a month: the day it names, or its start's.
    val one = monthly && tokens == null && (monthdays == null || monthdays.size == 1)
    val changes = mutableMapOf<String, String>()
    // Its one month follows the occurrences' month change, judged from the
    // occurrence the move is read from, which the start may not be in.
    if (months != null && moving.monthValue != landing.monthValue) {
        if (months != listOf(moving.monthValue) || !(one || (monthly && tokens != null && !plain))) return null
        changes["BYMONTH"] = landing.monthValue.toString()
    }
    // How far a day of the month moves, counted from its month's start or
    // end, as that occurrence moved: one counted from the end by its move
    // counted from the end only where the occurrence is one of those, else
    // as one counted from the start, so the last day stays the last when
    // the 1st moves to another month's 1st.
    val end = { day: LocalDate -> day.dayOfMonth - day.lengthOfMonth() - 1 }
    val forward = if (monthly) (landing.dayOfMonth - moving.dayOfMonth).toLong() else days
    val backward = if (monthly) (end(landing) - end(moving)).toLong() else days
    // One named both from the start and from the end, such as the 28th of
    // a February, is a day counted from the start.
    val negative = monthdays != null && monthdays.none { it == moving.dayOfMonth } && monthdays.any { it < 0 && it == end(moving) }
    val late = if (negative) backward else forward
    monthdays?.let { values ->
        val by = { value: Int -> if (value > 0) forward else late }
        // Days the move leaves where they were are kept as written, whatever
        // they are; one it moves stays within the 28 every month has.
        if (values.all { by(it) == 0L }) return@let
        val within = { day: Long, sign: Int -> if (sign > 0) day in 1L..28L else day in -28L..-1L }
        if (values.any { by(it) != 0L && (!within(it.toLong(), it) || !within(it + by(it), it)) }) return null
        changes["BYMONTHDAY"] = values.joinToString(",") { (it + by(it)).toString() }
    }
    // An occurrence a month or more on, on its day moved as far, counted from
    // the end where only a day counted from it names it.
    val dated = { on: LocalDate ->
        val month = java.time.YearMonth.from(on).plusMonths(onward)
        val counted = monthdays != null && monthdays.none { it == on.dayOfMonth } && monthdays.any { it < 0 && it == end(on) }
        val day = if (counted) month.lengthOfMonth() + 1 + end(on) + late else on.dayOfMonth + forward
        day.takeIf { it in 1L..month.lengthOfMonth().toLong() }?.let { month.atDay(it.toInt()) }
    }
    if (tokens == null) return if (monthly) Turn(write(changes), dated) else Turn(write(changes))
    val moved = { token: String -> WEEKDAYS[(WEEKDAYS.indexOf(token) + days).mod(7)] }
    if (plain) {
        changes["BYDAY"] = tokens.joinToString(",", transform = moved)
        if (frequency == "WEEKLY" && ((value("INTERVAL")?.toIntOrNull() ?: 1) > 1 || value("BYSETPOS") != null)) {
            // Each weekday's place in its week, from the week start, moved
            // either way by as many days as the start within a week.
            val opens = value("WKST") ?: "MO"
            val shift = (days % 7).toInt()
            if (tokens.any { (WEEKDAYS.indexOf(it) - WEEKDAYS.indexOf(opens)).mod(7) + shift !in 0..6 }) changes["WKST"] = moved(opens)
        }
        return Turn(write(changes))
    }
    val match = Regex("^([+-]?\\d{1,2})(SU|MO|TU|WE|TH|FR|SA)$").find(tokens.singleOrNull() ?: return null) ?: return null
    val nth = match.groupValues[1].toIntOrNull() ?: return null
    if ((frequency != "MONTHLY" && frequency != "YEARLY") || nth == 0) return null
    val yearly = frequency == "YEARLY" && months == null
    val weekday = { day: LocalDate -> day.dayOfWeek.value % 7 }
    if (WEEKDAYS.indexOf(match.groupValues[2]) != weekday(moving) || ordinal(moving, yearly, nth > 0) != nth) return null
    val position = ordinal(landing, yearly, nth > 0)
    changes["BYDAY"] = "$position${WEEKDAYS[weekday(landing)]}"
    // A weekday counted in the year goes as many years on; one counted in
    // its month, as many months.
    val years = landing.year - moving.year
    val day = { on: LocalDate ->
        if (yearly) {
            ordinal(on.year + years, null, position, weekday(landing))
        } else {
            val month = java.time.YearMonth.from(on).plusMonths(onward)
            ordinal(month.year, month.monthValue, position, weekday(landing))
        }
    }
    return Turn(write(changes), day)
}

/**
 * Which such weekday [day] is of its month, or of its year with [yearly],
 * counted from the first with [forward] and from the last otherwise, as an
 * ordinal `BYDAY` counts (RFC 5545 3.3.10): 8 October 2024 is the second
 * Tuesday, and the fourth from the end, -4.
 */
private fun ordinal(day: LocalDate, yearly: Boolean, forward: Boolean): Int {
    val at = if (yearly) day.dayOfYear else day.dayOfMonth
    val count = if (yearly) day.lengthOfYear() else day.lengthOfMonth()
    return if (forward) (at - 1) / 7 + 1 else -((count - at) / 7 + 1)
}

/**
 * The day the [nth] [weekday] (0 for Sunday) is of [month] of [year], or of
 * the year where [month] is null, counted from the last where [nth] is
 * negative; null where there is none, as for a fifth Monday.
 */
private fun ordinal(year: Int, month: Int?, nth: Int, weekday: Int): LocalDate? {
    val opens = LocalDate.of(year, month ?: 1, 1)
    val closes = if (month == null) opens.plusYears(1) else opens.plusMonths(1)
    val count = ChronoUnit.DAYS.between(opens, closes)
    val at = if (nth > 0) {
        ((weekday - opens.dayOfWeek.value % 7 + 7) % 7) + 7L * (nth - 1)
    } else {
        count - 1 - ((closes.minusDays(1).dayOfWeek.value % 7 - weekday + 7) % 7) + 7L * (nth + 1)
    }
    return if (at in 0 until count) opens.plusDays(at) else null
}

/** Whether a component repeats: by a rule, or by the dates it lists. */
private fun recurs(component: EventComponent): Boolean =
    component.property("RRULE") != null || component.property("RDATE") != null

/**
 * [series], cut from another at its occurrence at [moment], starting there:
 * the second time the reading its start is written at comes round, which that
 * start names the first of, an occurrence the series before the cut may keep.
 * So the first is excluded and [moment] listed, a floating time being read in
 * the [user]'s zone.
 */
private fun seconded(series: EventComponent, moment: Long, user: String): EventComponent {
    val starts = series.property("DTSTART") ?: return series
    val excluded = starts.copy(name = "EXDATE")
    val own = CalendarsMapping.occurrence("RDATE", moment * 1000, CalendarsMapping.zone(starts, user), false, CalendarsMapping.floating(starts))
    return series.copy(properties = series.properties + if (moment in listings(series, user)) listOf(excluded) else listOf(excluded, own))
}

/** The instants a component lists by its `RDATE`, a period by its start and a floating one read in the [user]'s zone. */
private fun listings(component: EventComponent, user: String): Set<Long> =
    component.all("RDATE").flatMap { property ->
        property.value.split(",").map { value ->
            CalendarsMapping.moment(property.copy(value = value.trim().substringBefore("/")), user) / 1000
        }
    }.filter { it != 0L }.toSet()

/**
 * [series], cut from [master]'s at its occurrence at [occurrence], with a
 * `COUNT` that leaves as many occurrences from the cut on as there were. The
 * server takes off the ones the rule gave before the cut, which leaves those
 * it still had; but a date [master] lists there, such as one at another time
 * of day, is none of them, and where the new rule gives it, as it gives its
 * own start, it would stand for one, as would a start excluded for the one
 * [second] beside it ([seconded]). A rule the new series has no occurrence
 * left for goes. A rule whose days are not read ([generates]) lets one more
 * in where it gives a start that was listed ([gives]).
 */
private fun counted(series: EventComponent, master: EventComponent, occurrence: Long, second: Boolean, user: String): EventComponent {
    val rule = series.property("RRULE") ?: return series
    val count = rule.value.split(";").firstNotNullOfOrNull { part ->
        part.substringAfter("=").trim().toIntOrNull().takeIf { part.substringBefore("=").trim().equals("COUNT", ignoreCase = true) }
    } ?: return series
    val dates = listings(master, user).filter { it >= occurrence }.toSet()
    if (dates.isEmpty() && !second) return series
    fun recount(to: Int): EventComponent {
        val parts = rule.value.split(";").map { part ->
            if (part.substringBefore("=").trim().equals("COUNT", ignoreCase = true)) "COUNT=$to" else part
        }
        return series.copy(properties = series.properties.map { if (it == rule) it.copy(value = parts.joinToString(";")) else it })
    }
    val start = opens(series, user)
    val instant = { clock: LocalDateTime -> CalendarsMapping.placed(clock, repeats(series, user)) }
    val listed = listings(series, user)
    // The occurrences from the cut on: those the old rule still had and those
    // listed, the one cut at among them.
    val left = readings(master.value("RRULE"), opens(master, user), count)
        ?.map { CalendarsMapping.placed(it, repeats(master, user)) }?.filter { it >= occurrence }
    val goal = left?.let { (it + dates + if (second) listOf(occurrence) else emptyList()).toSet().size }
    val given = goal?.let { readings(rule.value, start, it + listed.size + 1) }
    if (left == null || goal == null || given == null) {
        return if ((second || occurrence in dates) && gives(rule.value, start)) recount(count + 1) else series
    }
    var total = listed.size
    var own = 0
    for (clock in given) {
        // One listed besides, or excluded, adds none.
        val adds = instant(clock) !in listed && !(second && clock == start)
        if (total >= goal && (adds || own >= maxOf(1, left.size))) break
        own += 1
        if (adds) total += 1
    }
    if (own == 0) return series.copy(properties = series.properties.filterNot { it == rule })
    return recount(count + own - left.size)
}

/** How many days on [readings] looks for a rule's occurrences. */
private const val SCAN = 40_000

/**
 * The first [most] readings the series whose rule is [rule] has from [first],
 * whatever its `COUNT`; null for a rule whose days are not read
 * ([generates]), or that does not give as many within [SCAN] days.
 */
private fun readings(rule: String, first: LocalDateTime, most: Int): List<LocalDateTime>? {
    val found = mutableListOf<LocalDateTime>()
    for (day in 0L until SCAN) {
        if (found.size >= most) break
        val on = first.toLocalDate().plusDays(day)
        if (generates(rule, first.toLocalDate(), on) ?: return null) found += on.atTime(first.toLocalTime())
    }
    return found.takeIf { it.size >= most }
}

/**
 * Whether the rule of the series from [start] gives that start, as far as its
 * parts are read: one of a set position, a week or a day of the year is taken
 * to, where its weekday and month do.
 */
private fun gives(rule: String, start: LocalDateTime): Boolean {
    val parts = rule.split(";")
    fun within(name: String, value: Int) = parts
        .firstOrNull { it.substringBefore("=").trim().equals(name, ignoreCase = true) }
        ?.let { part -> part.substringAfter("=").split(",").any { it.trim().toIntOrNull() == value } } ?: true
    val plain = parts.filterNot { it.substringBefore("=").trim().uppercase() in UNREAD }.joinToString(";")
    return within("BYHOUR", start.hour) && within("BYMINUTE", start.minute) && within("BYSECOND", start.second) &&
        generates(plain, start.toLocalDate(), start.toLocalDate()) != false
}

/** The parts of a rule [generates] does not read. */
private val UNREAD = listOf("BYWEEKNO", "BYYEARDAY", "BYSETPOS", "BYHOUR", "BYMINUTE", "BYSECOND")

/**
 * The overrides less the one of the occurrence the editor's form was opened
 * on, which the form replaces when it is saved to the whole series or to it
 * and the ones after it. A drag's form names no occurrence, and a dragged
 * occurrence's override moves along with it.
 */
private fun unopened(overrides: List<EventComponent>, form: EventForm, user: String): List<EventComponent> =
    if (form.occurrence > 0) overrides.filterNot { matches(it, form.occurrence, user) } else overrides

/** The instant a master begins, 0 for one without a readable `DTSTART`. */
private fun begins(master: EventComponent, user: String): Long =
    master.property("DTSTART")?.let { CalendarsMapping.moment(it, user) / 1000 } ?: 0L

/** The occurrence an override replaces, 0 when its `RECURRENCE-ID` will not read. */
private fun key(override: EventComponent, user: String): Long =
    override.property("RECURRENCE-ID")?.let { CalendarsMapping.moment(it, user) / 1000 } ?: 0L

/** Whether a property lists dates: `RDATE` or `EXDATE`. */
private fun listed(property: EventProperty): Boolean =
    property.name.equals("RDATE", ignoreCase = true) || property.name.equals("EXDATE", ignoreCase = true)

/**
 * The reading [property], a date-time, is written at where it is written on
 * [zone]'s clock (by its `TZID`, or floating in the [user]'s zone) and still
 * names [seconds] there ([live]). Null for a date, one in UTC, one written on
 * another clock, and one whose reading no longer names its instant: each of
 * those reads as its instant does.
 */
private fun reading(property: EventProperty?, seconds: Long, zone: ZoneId, user: String): LocalDateTime? {
    if (property == null || property.value.trim().endsWith("Z")) return null
    if (!Zones.same(CalendarsMapping.zone(property, user), zone.id)) return null
    return live(CalendarsMapping.reading(property), seconds, zone.id)
}

/**
 * The reading a listing gives an occurrence, `yyyyMMdd'T'HHmmss`
 * ([Instance.reading]); null for none.
 */
internal fun stated(value: String?): LocalDateTime? =
    value?.takeIf { it.isNotBlank() }?.let {
        runCatching { LocalDateTime.parse(it.trim(), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")) }.getOrNull()
    }

/**
 * The reading the occurrence of [master]'s series at [occurrence] is written
 * at on [zone]'s clock: the series' start's time of day on the occurrence's
 * day, where the start is written on that clock and the reading names
 * [occurrence]. An occurrence the clocks skip, such as 02:30 on New York's 10
 * March 2024 for a series at 02:30, falls on the day before or after the
 * reading its instant gives, so each is tried. Where the clocks skip a whole
 * day, as Kiritimati's did on 31 December 1994, that day's reading and the
 * next day's name the same instant, and the occurrence is on the day the
 * series' rule or listed dates give ([generates]); on the instant's own day
 * where both or neither are. Null otherwise. The listing gives the reading
 * itself where the zone skips it ([Instance.reading]), [given], which is
 * taken first: it holds where the series cannot, as for a listed date at
 * another time of day or an occurrence a later override moved.
 */
private fun occurred(master: EventComponent, occurrence: Long, zone: ZoneId, user: String, given: String? = null): LocalDateTime? {
    // The reading the listing gives the occurrence where its zone skips it,
    // the server's own word on which it is, while it names the occurrence.
    stated(given)?.takeIf { CalendarsMapping.placed(it, zone) == occurrence }?.let { return it }
    val own = reading(master.property("DTSTART"), begins(master, user), zone, user) ?: return null
    val day = LocalDateTime.ofInstant(Instant.ofEpochSecond(occurrence), zone).toLocalDate()
    val found = listOf(day, day.minusDays(1), day.plusDays(1))
        .map { it.atTime(own.toLocalTime()) }
        .filter { CalendarsMapping.placed(it, zone) == occurrence }
    if (found.size < 2) return found.firstOrNull()
    val listed = { clock: LocalDateTime ->
        // A period read by its start.
        master.all("RDATE").any { property ->
            property.value.split(",").any { value ->
                reading(property.copy(value = value.trim().substringBefore("/")), occurrence, zone, user) == clock
            }
        }
    }
    val rule = master.value("RRULE").takeIf { it.isNotBlank() }
    return found.firstOrNull { clock ->
        listed(clock) || (rule != null && generates(rule, own.toLocalDate(), clock.toLocalDate()) == true)
    } ?: found.first()
}

/**
 * Whether the series whose rule is [rule] and whose first day is [first] has
 * an occurrence on [day], both on the clock it repeats on: by its frequency
 * and interval counted from the first day, and by the months, days of the
 * month and weekdays the rule names, or the first day's where it names none
 * (RFC 5545 3.3.10). Null for a rule it does not read: one naming week
 * numbers, days of the year, set positions or times of day. The web client
 * reads a rule the same way.
 */
private fun generates(rule: String, first: LocalDate, day: LocalDate): Boolean? {
    val parts = rule.split(";").mapNotNull { part ->
        part.split("=", limit = 2).takeIf { it.size == 2 }?.let { (name, value) -> name.trim().uppercase() to value.trim().uppercase() }
    }.toMap()
    if (UNREAD.any { it in parts }) return null
    val began = ChronoUnit.DAYS.between(first, day)
    if (began < 0) return false
    fun list(name: String) = parts[name]?.split(",")?.filter { it.isNotBlank() }
    val weekdays = list("BYDAY")?.map { Regex("^([+-]?\\d{1,2})?(SU|MO|TU|WE|TH|FR|SA)$").find(it) ?: return null }
    val months = list("BYMONTH")?.map { it.toIntOrNull() ?: return null }
    val monthdays = list("BYMONTHDAY")?.map { it.toIntOrNull() ?: return null }
    val frequency = parts["FREQ"]
    val interval = (parts["INTERVAL"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
    val weekday = day.dayOfWeek.value % 7
    val length = day.lengthOfMonth()
    if (months != null && day.monthValue !in months) return false
    if (monthdays != null && monthdays.none { it == day.dayOfMonth || (it < 0 && length + it + 1 == day.dayOfMonth) }) return false
    if (weekdays != null) {
        // Which such weekday of the month, or of the year for a yearly rule
        // naming no month, from its start and from its end.
        val yearly = frequency == "YEARLY" && months == null
        val position = if (yearly) day.dayOfYear else day.dayOfMonth
        val count = if (yearly) day.lengthOfYear() else length
        val forward = (position - 1) / 7 + 1
        val backward = -((count - position) / 7 + 1)
        val counted = frequency == "MONTHLY" || frequency == "YEARLY"
        val named = weekdays.any { match ->
            val nth = match.groupValues[1].takeIf { it.isNotEmpty() }?.toInt() ?: 0
            WEEKDAYS.indexOf(match.groupValues[2]) == weekday && (nth == 0 || (counted && (nth == forward || nth == backward)))
        }
        if (!named) return false
    }
    return when (frequency) {
        "DAILY" -> began % interval == 0L
        "WEEKLY" -> {
            // Weeks counted from the week the first day falls in, each
            // beginning on WKST, Monday where the rule names none.
            val opening = WEEKDAYS.indexOf(parts["WKST"] ?: "MO")
            fun back(on: LocalDate) = on.minusDays(((on.dayOfWeek.value % 7 - opening + 7) % 7).toLong())
            val weeks = ChronoUnit.DAYS.between(back(first), back(day)) / 7
            weeks % interval == 0L && (weekdays != null || weekday == first.dayOfWeek.value % 7)
        }
        "MONTHLY" ->
            ((day.year - first.year) * 12 + day.monthValue - first.monthValue) % interval == 0 &&
                (weekdays != null || monthdays != null || day.dayOfMonth == first.dayOfMonth)
        "YEARLY" ->
            (day.year - first.year) % interval == 0 &&
                (weekdays != null || monthdays != null || ((months != null || day.monthValue == first.monthValue) && day.dayOfMonth == first.dayOfMonth))
        else -> null
    }
}

/**
 * [form] moved by as far as the clock moved the occurrence dragged, as the
 * editor opens it ([opened]), to the reading the drop at [start] names on
 * the form's clock: by the days and time of day between, so one written at
 * a time the clocks skip, such as 02:30 on New York's 10 March 2024, which
 * the server places at 03:30 in summer time, moves from 02:30. The drop is
 * at [reading] where the grid gives the clock reading it was made at and
 * that names [start] on the form's clock: a drop on 02:30 that day, which
 * no instant reads, moves the form to 02:30, not to the 03:30 its instant
 * reads. The drop names a minute, and the occurrence keeps its seconds, so a
 * series at 09:00:30 dropped on 10:00 starts at 10:00:30. A monthly or
 * yearly series dragged by a later occurrence moves by months as that
 * occurrence did, and one whose rule does not give its start, dragged within
 * the day, goes from its first occurrence ([months]). Its end follows
 * [length] seconds after its start. A [resize] moves the end alone: the form
 * keeps its start,
 * as written, and ends [length] seconds after it. The web client moves a
 * draft the same way (droppedDraft).
 */
internal fun dropped(
    form: EventForm,
    opened: EventForm,
    start: Long,
    length: Long,
    reading: LocalDateTime? = null,
    resize: Boolean = false,
): EventForm {
    if (resize) return form.copy(allday = false, finish = form.start + length, reading = form.reading.copy(finish = null))
    val zone = zoneOf(form.zone.start.ifBlank { CalendarsMapping.UTC })
    // An instant's reading, its seconds kept: a date listed at 09:00:30, which
    // has no reading of its own to read them from, keeps them.
    val read = { seconds: Long -> LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), zone) }
    val own = { shown: EventForm -> live(shown.reading.start, shown.start, shown.zone.start) ?: read(shown.start) }
    val from = if (Zones.same(opened.zone.start, form.zone.start)) own(opened) else read(opened.start)
    // The drop names a minute: the occurrence keeps its seconds there, and
    // the series its start's, moving by whole minutes.
    val seconded = { at: LocalDateTime -> at.withSecond(from.second).withNano(from.nano) }
    val to = reading?.let(seconded)?.takeIf { CalendarsMapping.placed(it, zone) == start } ?: seconded(read(start))
    // A monthly or yearly series moves by months as its occurrence did
    // ([months]): an override's, the one it replaces ([EventForm.occurrence]),
    // moved as far as the override was dragged.
    val anchor = if (opened.occurrence > 0) slotted(opened, zone) else from
    val dragged = anchor.plusSeconds(ChronoUnit.SECONDS.between(from, to))
    val mapped = months(form.recurrence.rule, own(form), anchor, dragged)
    val opens = mapped ?: own(form).plusSeconds(ChronoUnit.SECONDS.between(from, to))
    val begins = CalendarsMapping.placed(opens, zone)
    return form.copy(allday = false, start = begins, finish = begins + length, reading = Reading(opens, null), span = mapped?.let { spanned(anchor, dragged) })
}

/**
 * Each end of the occurrence of [master]'s series at [occurrence] as the
 * series writes it ([occurred]), which the editor opens it at: one the clocks
 * skip, such as 02:30 on New York's 10 March 2024 for a series at 02:30,
 * reads 02:30, as the series' first occurrence does, not the 03:30 its
 * instant reads. Its end reads as far on from the series' end as its start
 * does from the series' start. No reading where the series' start is not
 * written on its own clock, and an end it does not place reads as its
 * instant does ([live]). [given] is the reading the listing gives it where
 * its zone skips it, taken first ([occurred]). The web client opens an
 * occurrence the same way (occurrenceDraft).
 */
internal fun opening(master: EventComponent, occurrence: Long, user: String, given: String? = null): Reading {
    val own = stored(master, written(master, user), user)
    val first = own.start ?: return Reading()
    val start = occurred(master, occurrence, repeats(master, user), user, given) ?: return Reading()
    return Reading(start, own.finish?.plusSeconds(ChronoUnit.SECONDS.between(first, start)))
}

/**
 * The form of the occurrence of [master]'s series at [occurrence], as the
 * editor opens it: the series' form moved onto it ([draft]) at its reading
 * in the series ([opening]). An all-day form is as [draft] gives it.
 */
internal fun drafted(master: EventComponent, occurrence: Long, user: String, given: String? = null): EventForm {
    val form = draft(master, user, occurrence)
    return if (form.allday) form else form.copy(reading = opening(master, occurrence, user, given))
}

/**
 * The form of the occurrence of [master]'s series at [occurrence] that an
 * override for this and future occurrences, [ruling], governs, as the listing
 * draws it ([Instance.governor]): that override moved onto [at], where the
 * listing places the occurrence (an all-day one's date as its UTC midnight,
 * as a form holds a day), its length, zones, details and reminders its own,
 * its repeat the series'. A drag moves such an occurrence from it, so a
 * change starts from what was drawn, and the editor opens on it.
 */
internal fun governing(ruling: EventComponent, master: EventComponent, occurrence: Long, at: Long, user: String): EventForm {
    val own = draft(ruling, user)
    return own.copy(
        start = at,
        finish = at + (own.finish - own.start),
        reading = Reading(),
        recurrence = draft(master, user).recurrence,
        occurrence = occurrence,
    )
}

/**
 * The override for this and future occurrences in [carried] that governs the
 * occurrence of its series at [occurrence], as the listing reads it: the last
 * one named before it. Null where none is.
 */
internal fun governor(carried: List<EventComponent>, occurrence: Long, user: String): EventComponent? =
    carried.filter { it.name.equals("VEVENT", ignoreCase = true) && it.exception() && ranged(it) }
        .map { override -> override to key(override, user) }
        .filter { (_, at) -> at < occurrence }
        .maxByOrNull { (_, at) -> at }
        ?.first

/**
 * [form], the editor's form on an occurrence an override for this and
 * future occurrences governs, as a save of the whole series takes it: the
 * series' own form, [beneath], the master moved onto the occurrence, with
 * the change the user made to the form since it opened on [ruled], the
 * governing override's ([governing]). A detail left as the override had it
 * stays the series' own, and the series moves as far as the occurrence was
 * moved from where it was drawn, not by the override's offset from it, so a
 * save that changed nothing of the series writes it as it was; the override
 * goes on governing the occurrences after, moved with the series. The
 * repeat is the series' in both. The web client saves one the same way.
 */
internal fun rebased(form: EventForm, ruled: EventForm, beneath: EventForm): EventForm {
    val zoned = form.zone != ruled.zone || form.floating != ruled.floating
    val described = form.description != ruled.description
    val details = form.copy(
        title = if (form.title != ruled.title) form.title else beneath.title,
        location = if (form.location != ruled.location) form.location else beneath.location,
        colour = if (form.colour != ruled.colour) form.colour else beneath.colour,
        url = if (form.url != ruled.url) form.url else beneath.url,
        tentative = if (form.tentative != ruled.tentative) form.tentative else beneath.tentative,
        description = if (described) form.description else beneath.description,
        original = if (described) form.original else beneath.original,
        reminders = if (form.reminders != ruled.reminders) form.reminders else beneath.reminders,
        zone = if (zoned) form.zone else beneath.zone,
        floating = if (zoned) form.floating else beneath.floating,
    )
    // Made all day or timed, the form's own times say where.
    if (form.allday != ruled.allday) return details
    val start = form.start - (ruled.start - beneath.start)
    val length = if (form.finish - form.start == ruled.finish - ruled.start) beneath.finish - beneath.start else form.finish - form.start
    return details.copy(
        start = start,
        finish = start + length,
        reading = if (start == beneath.start && !zoned) beneath.reading else Reading(),
    )
}

/**
 * How a date the series carries moves as the series moves ([shifting]): its
 * reading on [source]'s clock moves on by [distance] seconds and is placed on
 * [target]'s, where the server places it ([CalendarsMapping.placed]). A date
 * of a timed series moves as its day at the series' time of day, [opening],
 * does, and is the day that lands on: 10 March, a date New York's clocks go
 * forward on, moved a day with a series at 10:00 there is 11 March, though
 * its UTC midnight, read on New York's clock, moved a day falls on the 10th.
 * [allday] says whether the series was of whole days, and whether it is: one
 * made all day takes each date to the day it lands on, and a date of one made
 * timed lands at its day's midnight moved as far as the start, its time of
 * day. An all-day series' timed values, such as an override's times, are read
 * and written on the [user]'s clock. [own] moves an override's own times
 * ([beside]), which keep their form and their place beside their occurrence
 * whatever the series becomes; only the occurrence it names takes the
 * series' form. A series made all day takes each of its timed values to its
 * own day on its clock, moved by the whole [days] its start's day moved, or
 * to the day the turned rule gives it, not to the day its time lands on: its
 * 06:00, with a series at 09:00 made all day where it is, stays on its day.
 */
private class Shift(
    private val distance: Long,
    private val source: ZoneId,
    private val target: ZoneId,
    private val user: String,
    private val ruled: Ruled? = null,
    private val opening: LocalTime = LocalTime.MIDNIGHT,
    val allday: Pair<Boolean, Boolean> = false to false,
    private val own: Boolean = false,
    val days: Long = 0,
) {
    /** Nothing moves: no distance, no weekday turned, one zone under whichever names, and all day before and after or neither. */
    val still = distance == 0L && ruled == null && Zones.same(source.id, target.id) && allday.first == allday.second

    /** Whether the series is made all day by the move, whose timed values go by their days ([dated]). */
    private val whole = !allday.first && allday.second

    /**
     * The reading the date at [seconds], written as [property], lands at, on
     * [target]'s clock; a timed value of a series made all day at the
     * midnight of its day ([dated]).
     */
    fun landed(seconds: Long, property: EventProperty?): LocalDateTime {
        val reading = base(seconds, property)
        if (whole && !own && !(property != null && CalendarsMapping.date(property))) return dated(reading).atStartOfDay()
        return moved(reading)
    }

    /** The day the timed value at [reading] goes to once its series is made all day: the turned rule's, or its own moved by the start's [days]. */
    private fun dated(reading: LocalDateTime): LocalDate =
        ruled?.takeIf { it.gives(reading) }?.land(reading)?.toLocalDate() ?: reading.toLocalDate().plusDays(days)

    /** The [user]'s clock, which an all-day series' timed values are read and written on. */
    private val local = zoneOf(user)

    /** The clock a timed value is read on before the move: the [user]'s for a series that was all day. */
    private val before = if (allday.first) local else source

    /** The clock a timed value is written on once moved: the [user]'s for a series all day now. */
    private val after = if (allday.second) local else target

    /**
     * [property]'s reading on the clock its series was read on ([before]) as
     * written, while it names [seconds], else [seconds]'s; a date's day at
     * [opening].
     */
    private fun base(seconds: Long, property: EventProperty?): LocalDateTime {
        if (property != null && CalendarsMapping.date(property)) {
            return Instant.ofEpochSecond(seconds).atZone(ZoneOffset.UTC).toLocalDate().atTime(opening)
        }
        return reading(property, seconds, before, user) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), before)
    }

    /** Where [reading] lands: on the day the turned rule gives it ([Ruled]), else as far on as the start. */
    private fun moved(reading: LocalDateTime): LocalDateTime =
        ruled?.takeIf { it.gives(reading) }?.land(reading) ?: reading.plusSeconds(distance)

    /**
     * Where the occurrence at [reading] on [source]'s clock lands on
     * [target]'s, as [moved], and, of a series made all day, at the midnight
     * of the day it lands on ([dated]), as the write names it; null where the
     * turned rule gives it no day ([gone]), but for a date the series lists,
     * [kept], which moves as far as the start.
     */
    fun lands(reading: LocalDateTime, kept: Boolean): LocalDateTime? {
        val ruling = ruled?.takeIf { it.gives(reading) }
        val landed = ruling?.land(reading)
        if (ruling != null && landed == null && !kept) return null
        if (whole) return (landed?.toLocalDate() ?: reading.toLocalDate().plusDays(days)).atStartOfDay()
        return landed ?: reading.plusSeconds(distance)
    }

    /**
     * Where the date at [seconds], written as [property], lands: at the UTC
     * midnight of the day it lands on for a date, and, of the series' own
     * values, for one of a series made all day; else at the reading it lands
     * at, on the clock it is written on ([after]). An override's own times
     * ([own]) keep their form, timed or all day, whatever its series' is.
     */
    operator fun invoke(seconds: Long, property: EventProperty? = null): Long {
        if (still) return seconds
        val reading = base(seconds, property)
        val moved = moved(reading)
        val date = property != null && CalendarsMapping.date(property)
        val day = when {
            own -> date
            allday.second -> date || !allday.first
            else -> date && !allday.first
        }
        if (day && whole && !own && !date) return dated(reading).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        if (day) return moved.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        return CalendarsMapping.placed(moved, after)
    }

    /**
     * Whether the date at [seconds], written as [property], is an occurrence
     * the rule gives whose turned weekday its month, or year, has none of,
     * such as a fifth Tuesday: it lands on no occurrence, and goes.
     */
    fun gone(seconds: Long, property: EventProperty?): Boolean =
        ruled != null && base(seconds, property).let { ruled.gives(it) && ruled.land(it) == null }

    /**
     * How what belongs to the occurrence at [seconds], written as [property],
     * moves: as far on as it does, where the turned rule lands it on another
     * day than the start's move gives ([Ruled]), so an override moved off its
     * occurrence keeps its place beside it; else as every date does. A date
     * it holds, an all-day override's, is read at the occurrence's own time
     * of day, so it moves by the days the occurrence's day moves: one of a
     * 23:00 occurrence moved two hours goes to the next day with it. It
     * moves [less] seconds short of that ([carried]).
     */
    fun beside(seconds: Long, property: EventProperty?, less: Long = 0): Shift {
        val was = base(seconds, property)
        // An occurrence of a series made all day lands at its day's midnight
        // ([dated]), and its override keeps its place beside it.
        val now = if (whole && !(property != null && CalendarsMapping.date(property))) dated(was).atStartOfDay() else ruled?.takeIf { it.gives(was) }?.land(was)
        val along = now?.let { ChronoUnit.SECONDS.between(was, it) } ?: distance
        return Shift(along - less, source, target, user, opening = was.toLocalTime(), allday = allday, own = true)
    }

    /**
     * The reading to write the date at [seconds], written as [property], at
     * once moved, where it is written on [target]'s clock: it may be one the
     * clocks skip. Null to write it as the instant it lands on reads.
     */
    fun clock(seconds: Long, property: EventProperty?): LocalDateTime? {
        if (property == null || CalendarsMapping.date(property) || property.value.trim().endsWith("Z")) return null
        val zone = CalendarsMapping.zone(property, user)
        if (Zones.same(zone, CalendarsMapping.UTC) || !Zones.same(zone, after.id)) return null
        return moved(base(seconds, property))
    }
}

/**
 * Where the occurrences a series' [rule] gives land once a move turned its
 * ordinal weekday, or carried its days of the month into another month
 * ([Turn.day]): on [day] of each one's, at its own time of day moved as far
 * as the series' start's, [from] to [to]. [start] is the reading the series
 * starts at, which the rule's days count from, and whose time of day it gives
 * where it names none. A date the rule does not give moves as far as the
 * start ([Shift]).
 */
private class Ruled(
    private val rule: String,
    private val start: LocalDateTime,
    private val day: (LocalDate) -> LocalDate?,
    from: LocalTime,
    to: LocalTime,
) {
    private val seconds = (to.toSecondOfDay() - from.toSecondOfDay()).toLong()

    /** The times of day the rule gives ([times]). */
    private val times: Set<LocalTime>? = times(rule, start)

    /** The rule without its times of day, whose days [generates] reads. */
    private val days = untimed(rule)

    /** Whether the rule gives [reading], at one of its times of day to the minute, as [months] reads it, on one of its days ([generates]). */
    fun gives(reading: LocalDateTime): Boolean =
        times?.any { it.hour == reading.hour && it.minute == reading.minute } == true && generates(days, start.toLocalDate(), reading.toLocalDate()) == true

    /** Where the occurrence at [reading] lands; null for none. */
    fun land(reading: LocalDateTime): LocalDateTime? = day(reading.toLocalDate())?.atTime(reading.toLocalTime().plusSeconds(seconds))
}

/**
 * How a date the series carries moves when the series' start moves from
 * [from] to [to], epoch seconds, written at the readings [before] and [after]
 * where given ([reading], [occurred]), and the zone it repeats in from
 * [source] to [target]: the date's reading on [source]'s clock moves by as
 * far as the start's reading moved, from [source]'s clock to [target]'s, and
 * is read back on [target]'s, where the server places it
 * ([CalendarsMapping.placed]). A date across a clock change from the start
 * then keeps its time of day, as the occurrence it names does, rather than
 * landing an hour off as a move by the same seconds would, and a series that
 * changes zone takes each date onto the new zone's clock, whose changes may
 * fall on other days than the old one's. A date written on [source]'s clock
 * moves from its reading as written, so one written at a time the clocks
 * skip, such as 02:30 on New York's 10 March 2024, moves from 02:30 rather
 * than the 03:30 its instant reads, and goes on naming the occurrence it
 * names; one written on [target]'s clock is written at its moved reading
 * ([Shift.clock]). The web client moves them the same way. A date moves as
 * its day at the start's time of day does ([Shift]).
 */
private fun shifting(
    from: Long,
    to: Long,
    source: ZoneId,
    target: ZoneId,
    user: String,
    before: LocalDateTime? = null,
    after: LocalDateTime? = null,
    ruled: Ruled? = null,
    allday: Pair<Boolean, Boolean> = false to false,
): Shift {
    val clock = { seconds: Long, zone: ZoneId -> LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), zone) }
    val begun = before ?: clock(from, source)
    val ended = after ?: clock(to, target)
    val distance = ChronoUnit.SECONDS.between(begun, ended)
    return Shift(distance, source, target, user, ruled, begun.toLocalTime(), allday, days = ChronoUnit.DAYS.between(begun.toLocalDate(), ended.toLocalDate()))
}

/**
 * The [form] moved onto the series' own start, once the occurrence it was
 * opened on moves to the form's start: as far on as the clock moved that
 * occurrence, from the clock where [master]'s series repeated to the one
 * where the form has it repeat ([shifting]), so an occurrence moved across a
 * clock change from its place, such as an override a day after it, or set to
 * a zone whose clocks change on other days, moves the series by the days and
 * time of day it moved, not an hour off. The series' start is read as it is
 * written, so one written at a time the clocks skip, such as 02:30 on New
 * York's 10 March 2024, keeps that reading where it lands, as its end does.
 * The move is measured from the occurrence's reading in the series
 * ([occurred]), which the form opens it at, to the form's own, so an
 * occurrence at 02:30 that day moved to 03:30, or only to another zone, takes
 * the series there and not an hour further. A form opened on no occurrence
 * starts where it says, and a form already on the series' start is as it is,
 * readings and all. A monthly or yearly series moved from a later occurrence
 * moves by months as that occurrence did, and one whose rule does not give
 * its start, moved within the day, goes from its first occurrence
 * ([months]), and the form carries how ([EventForm.span]).
 */
internal fun landing(form: EventForm, master: EventComponent?, user: String, given: String? = null): EventForm {
    if (form.occurrence <= 0 || form.series <= 0) return form
    if (master == null) return shifted(form, form.series - form.occurrence)
    val source = repeats(master, user)
    val target = repeats(form, user)
    val clock = { seconds: Long, zone: ZoneId -> LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), zone) }
    val own = stored(master, written(master, user), user)
    val declared = live(own.start, form.series, source.id)
    // From the occurrence's reading in the series, which the form opens it
    // at ([opening]), to the form's own as typed.
    val from = occurred(master, form.occurrence, source, user, given) ?: clock(form.occurrence, source)
    val to = live(form.reading.start, form.start, target.id) ?: clock(form.start, target)
    val base = declared ?: clock(form.series, source)
    // A monthly or yearly series moves by months as its occurrence did ([months]).
    val mapped = months(master.value("RRULE"), base, from, to)
    val opens = mapped ?: base.plusSeconds(ChronoUnit.SECONDS.between(from, to))
    val start = CalendarsMapping.placed(opens, target)
    val span = mapped?.let { spanned(from, to) }
    if (start == form.start) return form.copy(span = span)
    return form.copy(
        start = start,
        finish = start + (form.finish - form.start),
        reading = Reading(opens, own.finish?.plusSeconds(ChronoUnit.SECONDS.between(base, opens))),
        span = span,
    )
}

/**
 * Where a monthly or yearly series, or a daily or weekly one moved within the
 * day whose rule does not give its start, starting at the reading [start]
 * begins once its occurrence at [from], a later one its [rule] gives, moves
 * to [to],
 * each on the clock it repeats on: as many months on as the occurrence moved,
 * on its day of the month moved as far, counted from the end where the rule
 * names that day counted from it, or, for an ordinal weekday, on the one [to]
 * is in that month, or in its year for a yearly rule naming no month; at its
 * time of day moved as far. Monthly from 15 January, February's moved to 16
 * March is the 16th from 16 February, not the 13th from 13 February, 29 days
 * on. A month without the day, such as a February for the 30th or a month
 * with four Tuesdays for the fifth, gives it in the first month after that
 * has it, of the months the rule repeats in, every so many months or years:
 * monthly from 31 January, March's moved to 30 April, is the 30th from 30
 * March, and every other month from 31 January, from 30 April. Its
 * occurrences move as the one moved ([spanned],
 * [EventForm.span]). A series whose start the rule does not give, as another
 * calendar may write it, starts on its first occurrence's image instead:
 * monthly on the 15th written from 10 January, February's moved to 16 March,
 * is the 16th from 16 February, where January's 15th lands; one written at a
 * time of day the rule does not give, on its first occurrence's time, though
 * that is on its start's own day. An occurrence moved within its day leaves
 * the rule's days as written, whatever they name, and such a start goes to
 * its first occurrence's time moved as far, daily and weekly too: weekly on
 * Mondays at 09:00 written from 23:00 on a Sunday, a Monday's moved to 10:00,
 * is at 10:00 from the first Monday, its move read from that occurrence's
 * 09:00, not the start's 23:00, which would carry it past midnight. Null for
 * a rule repeating more often than daily, a daily or weekly one moved to
 * another day, one picking plain weekdays moved to another day, a move of an
 * occurrence on its start's day, or within its day, where the rule gives its
 * start, a save that moves nothing, and a date the rule does not give on its
 * day and at its time to the minute, such as one it lists at another time of
 * day, each of which moves the series by as far as the occurrence moved. The
 * web client moves a series the same way (travelled).
 */
internal fun months(rule: String?, start: LocalDateTime, from: LocalDateTime, to: LocalDateTime): LocalDateTime? {
    if (rule.isNullOrBlank() || from == to) return null
    val parts = rule.split(";").filter { it.contains('=') }.associate { it.substringBefore("=").trim().uppercase() to it.substringAfter("=").trim().uppercase() }
    val frequency = parts["FREQ"]
    if (frequency !in listOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")) return null
    if (generates(untimed(rule), start.toLocalDate(), from.toLocalDate()) != true) return null
    if (times(rule, start)?.any { it.hour == from.hour && it.minute == from.minute } != true) return null
    // The series' first occurrence, its start where the rule gives it: one
    // written from a day the rule does not give starts on that occurrence's
    // image, not its start's own day, which the moved rule may give, and one
    // written at a time of day it does not give, on that occurrence's time,
    // even moved from its start's own day.
    val first = occurrences(rule, start, start.plusYears(10))?.firstOrNull() ?: start
    // One moved within its day leaves the rule's days as written ([turning]),
    // whatever they name, and a start the rule does not give goes to its
    // first occurrence's time moved as far, so the move is read from the
    // occurrence moved, not from a start at a time the rule does not give,
    // which the move may carry past midnight. A daily or weekly series moved
    // to another day moves by days.
    if (from.toLocalDate() == to.toLocalDate()) return if (first == start) null else first.plusSeconds(ChronoUnit.SECONDS.between(from, to))
    if (frequency == "DAILY" || frequency == "WEEKLY") return null
    if (from.toLocalDate() == start.toLocalDate() && first == start) return null
    val change = ChronoUnit.MONTHS.between(java.time.YearMonth.from(from), java.time.YearMonth.from(to))
    val month = java.time.YearMonth.from(first).plusMonths(change)
    val tokens = parts["BYDAY"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
    val interval = (parts["INTERVAL"]?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
    // The day in [month], or null where it has none.
    val found: (java.time.YearMonth) -> LocalDate? = if (tokens == null) {
        val end = { on: LocalDate -> on.dayOfMonth - on.lengthOfMonth() - 1 }
        val monthdays = parts["BYMONTHDAY"]?.split(",")?.mapNotNull { it.trim().toIntOrNull() }
        // The first occurrence's day, counted from the end where only a day
        // counted from it names it, moved as the occurrence moved: from the
        // end where the occurrence is a day counted from it, and named so
        // alone, else from the start.
        val counted = monthdays != null && monthdays.none { it == first.dayOfMonth } && monthdays.any { it < 0 && it == end(first.toLocalDate()) }
        val negative = monthdays != null && monthdays.none { it == from.dayOfMonth } && monthdays.any { it < 0 && it == end(from.toLocalDate()) }
        val late = if (negative) end(to.toLocalDate()) - end(from.toLocalDate()) else to.dayOfMonth - from.dayOfMonth
        val pick: (java.time.YearMonth) -> LocalDate? = { at ->
            val target = if (counted) {
                at.lengthOfMonth() + 1 + end(first.toLocalDate()) + late
            } else {
                first.dayOfMonth + to.dayOfMonth - from.dayOfMonth
            }
            if (target in 1..at.lengthOfMonth()) at.atDay(target) else null
        }
        pick
    } else {
        val match = Regex("^([+-]?\\d{1,2})(SU|MO|TU|WE|TH|FR|SA)$").find(tokens.singleOrNull() ?: return null) ?: return null
        val nth = match.groupValues[1].toIntOrNull()?.takeIf { it != 0 } ?: return null
        val yearly = frequency == "YEARLY" && parts["BYMONTH"] == null
        val position = ordinal(to.toLocalDate(), yearly, nth > 0)
        val weekday = to.dayOfWeek.value % 7
        if (yearly) {
            // Counted in the year, as many years on as the occurrence, and
            // every so many years after where that year has none.
            val years = (to.year - from.year).toLong()
            val day = (0L until 120L).firstNotNullOfOrNull { ordinal((first.year + years + it * interval).toInt(), null, position, weekday) } ?: throw Immovable()
            return day.atTime(first.toLocalTime()).plusSeconds(ChronoUnit.SECONDS.between(from.toLocalTime(), to.toLocalTime()))
        }
        val pick: (java.time.YearMonth) -> LocalDate? = { at -> ordinal(at.year, at.monthValue, position, weekday) }
        pick
    }
    // A month without the day, such as a February for the 30th or one with
    // four Tuesdays for the fifth, gives it in the first month after that has
    // it, of those the rule repeats in: every so many months, or years, and,
    // for a monthly rule naming its months, one of those as the occurrences'
    // month change takes them, looking at no more than 120.
    val step = interval * (if (frequency == "YEARLY") 12L else 1L)
    val named = parts["BYMONTH"]?.takeIf { frequency == "MONTHLY" }?.split(",")?.mapNotNull { it.trim().toLongOrNull() }
        ?.map { (it - 1 + change).mod(12L).toInt() + 1 }?.toSet()
    val day = (0L until 120L).map { month.plusMonths(it * step) }.filter { named == null || it.monthValue in named }.firstNotNullOfOrNull(found)
        ?: throw Immovable()
    return day.atTime(first.toLocalTime()).plusSeconds(ChronoUnit.SECONDS.between(from.toLocalTime(), to.toLocalTime()))
}

/**
 * [form], the series' own, moved as its occurrence [opened] is moved [days]
 * days on, as a chip dropped on another day moves it: by months where its rule
 * is monthly or yearly ([months]), else by days ([advanced]).
 */
internal fun monthly(form: EventForm, opened: EventForm, days: Long): EventForm {
    if (days == 0L) return form
    val zone = if (form.allday) ZoneOffset.UTC else zoneOf(form.zone.start.ifBlank { CalendarsMapping.UTC })
    val read = { shown: EventForm ->
        (if (shown.allday) null else live(shown.reading.start, shown.start, zone.id)) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(shown.start), zone)
    }
    val from = origin(form, opened)
    val to = from.plusDays(days)
    val opens = months(form.recurrence.rule, read(form), from, to) ?: return advanced(form, days)
    val start = CalendarsMapping.placed(opens, zone)
    return form.copy(
        start = start,
        finish = start + (form.finish - form.start),
        reading = if (form.allday) Reading() else Reading(opens, null),
        span = spanned(from, to),
    )
}

/**
 * The reading of the occurrence [opened] was opened on, on the clock [form],
 * the series' own, repeats on: an override's, the occurrence it replaces
 * ([slotted]), else its own as written, so one the clocks skip reads as the
 * series gives it, 23:30 on a day the listing draws it at 00:30 the next.
 */
internal fun origin(form: EventForm, opened: EventForm): LocalDateTime {
    val zone = if (form.allday) ZoneOffset.UTC else zoneOf(form.zone.start.ifBlank { CalendarsMapping.UTC })
    if (opened.occurrence > 0) return slotted(opened, zone)
    return (if (opened.allday) null else live(opened.reading.start, opened.start, zone.id)) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(opened.start), zone)
}

/**
 * The reading on [zone]'s clock of the occurrence an override [opened]
 * replaces ([EventForm.occurrence]): as its `RECURRENCE-ID` is written
 * ([EventForm.slot]) while that names it, so one the clocks skip reads as the
 * rule gives it, else as its instant reads.
 */
private fun slotted(opened: EventForm, zone: ZoneId): LocalDateTime =
    opened.slot?.takeIf { CalendarsMapping.placed(it, zone) == opened.occurrence }
        ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(opened.occurrence), zone)

/**
 * The zone [master]'s series repeats in, as its start names it: its own,
 * the [user]'s for a floating one, and UTC for one in UTC or of whole days,
 * which are held as their UTC midnights.
 */
private fun repeats(master: EventComponent, user: String): ZoneId =
    zoneOf(CalendarsMapping.zone(master.property("DTSTART"), user))

/**
 * The zone the series [form] describes repeats in, read as [repeats] reads a
 * master from the start [component] writes for it: the editor may set another
 * zone in the same save as it moves the series.
 */
private fun repeats(form: EventForm, user: String): ZoneId {
    val zone = form.zone.start.ifBlank { CalendarsMapping.UTC }
    val loose = floats(form)
    return zoneOf(CalendarsMapping.zone(CalendarsMapping.stamp("DTSTART", form.start * 1000, zone, form.allday, loose), user))
}

/**
 * The head with the master's listed dates from [from] on, each moved by
 * [shift], in place of any it carries. A head with neither a rule nor listed
 * dates of its own repeats no longer, and gets none back.
 */
private fun relisted(head: EventComponent, master: EventComponent, from: Long, shift: Shift, user: String, opened: Shift = shift): EventComponent {
    if (!recurs(head)) return head
    val (_, after) = dates(master.properties, from, shift, user, opened, head.property("DTSTART")) { names(master, it, user) }
    return head.copy(properties = head.properties.filterNot { listed(it) } + after)
}

/**
 * [series] with its rule's `UNTIL` moved with it, as [shift] moves the dates
 * it carries, so a moved series keeps the occurrences it had, as one ending
 * after a `COUNT` does: a series "This and following" cut, then moved an
 * hour earlier, gains no occurrence on the day it was cut at, and one ending
 * on a day loses its last when moved a day later no more than it gains one
 * when moved a day earlier. [master]'s `UNTIL` is read on the clock the
 * series repeated on, moved as far as its start, and written in the form the
 * series' start now takes: a date for a series of whole days, as its clock
 * reads for a floating one, else in UTC. A series turned all day or back
 * already ends on the last day it let in, in its new form
 * ([Recurrence.rule]), which moves by the days its start's day moved. A rule
 * the [settings] wrote in this save ends where the form showed, and stays.
 * The web client moves an `UNTIL` the same way.
 */
private fun ended(series: EventComponent, master: EventComponent, shift: Shift, user: String, settings: Boolean): EventComponent {
    if (settings) return series
    val rule = series.property("RRULE") ?: return series
    val starts = series.property("DTSTART") ?: return series
    val now = ended(rule.value, master.value("RRULE"), starts, shift, user)
    if (now == rule.value) return series
    return series.copy(properties = series.properties.map { if (it === rule) it.copy(value = now) else it })
}

/** [rule], a series' rule as a move wrote it, its `UNTIL` moved from [was]'s as [ended] moves a series'; [starts] is the series' start. */
private fun ended(rule: String, was: String, starts: EventProperty, shift: Shift, user: String): String {
    if (shift.still) return rule
    val parts = rule.split(";")
    val index = parts.indexOfFirst { part -> part.substringBefore('=').trim().equals("UNTIL", ignoreCase = true) }
    if (index < 0) return rule
    val written = moving(parts[index].substringAfter('=').trim(), was, starts, shift, user) ?: return rule
    return parts.toMutableList().apply { this[index] = "UNTIL=$written" }.joinToString(";")
}

/**
 * The `UNTIL` [now], a series' rule's end as the save wrote it, moved with
 * the series as [ended] says, from [was], the rule it was moved from, and
 * written in the form [starts], the series' start, takes. Null where either
 * will not read.
 */
private fun moving(now: String, was: String, starts: EventProperty, shift: Shift, user: String): String? {
    val date = CalendarsMapping.date(starts)
    val loose = CalendarsMapping.floating(starts)
    if (shift.allday.first != shift.allday.second) {
        // Already the last day it lets in, in the series' new form: on by
        // the days its start's day moved, at the same reading.
        if (shift.days == 0L) return now
        val single = property("UNTIL", now)
        if (CalendarsMapping.date(single)) {
            val day = Instant.ofEpochSecond(CalendarsMapping.moment(single) / 1000).atZone(ZoneOffset.UTC).toLocalDate()
            return CalendarsMapping.stamp("UNTIL", day.plusDays(shift.days).atStartOfDay(ZoneOffset.UTC).toEpochSecond() * 1000, CalendarsMapping.UTC, true).value
        }
        val reading = CalendarsMapping.reading(single) ?: return null
        if (loose) return CalendarsMapping.stamp("UNTIL", reading.plusDays(shift.days), "", true).value
        val zone = zoneOf(CalendarsMapping.zone(starts, user))
        val read = LocalDateTime.ofInstant(Instant.ofEpochSecond(CalendarsMapping.moment(single) / 1000), zone)
        return CalendarsMapping.stamp("UNTIL", CalendarsMapping.placed(read.plusDays(shift.days), zone) * 1000, CalendarsMapping.UTC, false).value
    }
    val value = was.split(";").firstOrNull { part -> part.substringBefore('=').trim().equals("UNTIL", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val single = property("UNTIL", value)
    val seconds = CalendarsMapping.moment(single, user) / 1000
    if (seconds == 0L) return null
    val moved = shift(seconds, single)
    return when {
        date -> CalendarsMapping.stamp("UNTIL", moved * 1000, CalendarsMapping.UTC, true).value
        loose -> CalendarsMapping.stamp("UNTIL", shift.clock(seconds, single) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(moved), zoneOf(user)), "", true).value
        else -> CalendarsMapping.stamp("UNTIL", moved * 1000, CalendarsMapping.UTC, false).value
    }
}

/**
 * The master's list-valued dates, `RDATE` and `EXDATE`, kept to one side of a
 * cut: the first of the pair keeps those naming instants before [from], the
 * second the rest, each moved by [shift] in the form it had: at its moved
 * reading where it is written on the clock the series now repeats on, so one
 * written at a time the clocks skip goes on naming the occurrence it names,
 * else as the instant it lands on reads, and in UTC where no reading names
 * that one ([CalendarsMapping.occurrence]). A period, `RDATE;VALUE=PERIOD`, is
 * read by its start, as the server reads it, and moves as its start does: a
 * duration after it is kept as written, and an end follows the moved start by
 * the period's length in elapsed time, written as that length where no
 * reading in the period's form names it. A property left with no values is
 * dropped. A floating value is read, and written, as the clock reads in the
 * [user]'s zone. Where the series written, whose start is [target], is all
 * day and the series was timed, each date-time is written as the date it
 * lands on; where it is timed and the series was all day, each date is
 * written at the reading it lands at, in the series' zone.
 */
private fun dates(
    properties: List<EventProperty>,
    from: Long,
    shift: Shift,
    user: String,
    opened: Shift = shift,
    target: EventProperty? = null,
    naming: (EventProperty) -> Boolean = { true },
): Pair<List<EventProperty>, List<EventProperty>> {
    val before = mutableListOf<EventProperty>()
    val after = mutableListOf<EventProperty>()
    val local = zoneOf(user)
    // The date listed at the cut moves as the occurrence cut at does ([opened]).
    val moving = { property: EventProperty, seconds: Long ->
        if (seconds == from && property.name.equals("RDATE", ignoreCase = true)) opened else shift
    }
    // Whether the series written is all day, where its start says.
    val whole = target?.let { CalendarsMapping.date(it) }
    // One date-time of the property, moved as the series moves.
    val carry = { property: EventProperty, single: EventProperty, seconds: Long ->
        val zone = CalendarsMapping.zone(single, user)
        val loose = CalendarsMapping.floating(single)
        val by = moving(property, seconds)
        val date = CalendarsMapping.date(single)
        when {
            whole == true && !date && !by.allday.first ->
                CalendarsMapping.stamp(property.name, by.landed(seconds, single).toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond() * 1000, CalendarsMapping.UTC, true)
            whole == false && date && by.allday.first ->
                CalendarsMapping.stamp(property.name, by.landed(seconds, single), CalendarsMapping.zone(target, user), CalendarsMapping.floating(target))
            else -> by.clock(seconds, single)?.let { CalendarsMapping.stamp(property.name, it, zone, loose) }
                ?: CalendarsMapping.occurrence(property.name, by(seconds, single) * 1000, zone, date, loose)
        }
    }
    // Where each date listed lands, and where it was. An exclusion moved onto
    // a date listed elsewhere goes, as it would exclude it: one of the first
    // time a reading comes round and a date listed at the second (seconded)
    // land together on a day it comes round once.
    val added = mutableMapOf<Long, Long>()
    for (property in properties) {
        if (!property.name.equals("RDATE", ignoreCase = true)) continue
        for (value in property.value.split(",")) {
            val single = property.copy(value = value.trim().substringBefore("/"))
            val seconds = CalendarsMapping.moment(single, user) / 1000
            if (seconds != 0L && seconds >= from) added[moving(property, seconds)(seconds, single)] = seconds
        }
    }
    // Dates a move takes from different instants onto one, such as two
    // exclusions counted from each end of their months onto one day, are
    // written once, periods too; two that named one instant before, in two
    // zones, stay as they were written.
    val once = mutableMapOf<Pair<String, Long>, Long>()
    for (property in properties) {
        if (!listed(property)) continue
        val early = mutableListOf<String>()
        val late = mutableListOf<EventProperty>()
        for (value in property.value.split(",")) {
            if (value.isBlank()) continue
            val (head, tail) = value.trim().split("/", limit = 2).let { it[0] to it.getOrNull(1) }
            val single = property.copy(value = head)
            val seconds = CalendarsMapping.moment(single, user) / 1000
            if (seconds == 0L || seconds < from) {
                early.add(value.trim())
                continue
            }
            val excluded = property.name.equals("EXDATE", ignoreCase = true)
            val named = excluded && naming(single)
            // A date's exclusion of a timed series that names an occurrence,
            // the one at its day's midnight on the user's clock, goes as that
            // occurrence does, a date where it lands at a midnight there or
            // on a series all day, else a time in the series' form; one that
            // names nothing moves as a date.
            val by = moving(property, seconds)
            val occurrence = if (named && CalendarsMapping.date(single) && !by.allday.first) {
                CalendarsMapping.placed(Instant.ofEpochSecond(seconds).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(), local)
            } else {
                null
            }
            // An exclusion of an occurrence the turned rule has no day for
            // goes ([Shift.gone]); one that named none moves as far as the
            // start, and a date listed is never dropped so.
            if (named && (occurrence?.let { by.gone(it, null) } ?: by.gone(seconds, single))) continue
            val where = added[occurrence?.let { shift(it, null) } ?: shift(seconds, single)]
            if (excluded && where != null && where != (occurrence ?: seconds)) continue
            val start = if (occurrence == null) {
                carry(property, single, seconds)
            } else {
                val lands = by(occurrence, null)
                val day = Instant.ofEpochSecond(lands).atZone(if (whole == true) ZoneOffset.UTC else local)
                if (whole == true || day.toLocalTime() == LocalTime.MIDNIGHT) {
                    CalendarsMapping.stamp(property.name, day.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond() * 1000, CalendarsMapping.UTC, true)
                } else {
                    // At the reading the series gives the occurrence, which may
                    // be one the clocks skip, as the occurrence is named.
                    val zone = CalendarsMapping.zone(target, user)
                    if (target != null && !target.value.trim().endsWith("Z") && !Zones.same(zone, CalendarsMapping.UTC)) {
                        CalendarsMapping.stamp(property.name, by.landed(occurrence, null), zone, CalendarsMapping.floating(target))
                    } else {
                        CalendarsMapping.like(property.name, lands * 1000, target, user)
                    }
                }
            }
            // Dates a move brings onto one instant are written once.
            val earlier = once.putIfAbsent(property.name.uppercase() to CalendarsMapping.moment(start, user) / 1000, seconds)
            if (earlier != null && earlier != seconds) continue
            // A period of a series made all day is the plain date it lands on.
            if (tail == null || (CalendarsMapping.date(start) && !CalendarsMapping.date(single))) {
                late.add(start)
                continue
            }
            val ending = property.copy(value = tail)
            val ends = if (tail.trimStart('+', '-').startsWith("P")) 0L else CalendarsMapping.moment(ending, user) / 1000
            // An end follows the moved start by the period's length in
            // elapsed time, written in the form the period takes where that
            // names it and the start is in it, and as the length otherwise,
            // the second time a reading comes round.
            val at = moving(property, seconds)(seconds, single) + (ends - seconds)
            val written = CalendarsMapping.like(property.name, at * 1000, ending, user)
            val end = when {
                ends == 0L -> tail
                start.value.endsWith("Z") == head.endsWith("Z") && CalendarsMapping.moment(written, user) / 1000 == at -> written.value
                else -> CalendarsMapping.duration(ends - seconds)
            }
            late.add(start.copy(value = "${start.value}/$end", params = start.params + period(property)))
        }
        if (early.isNotEmpty()) before.add(property.copy(value = early.joinToString(",")))
        // One written in UTC is a property of its own.
        for ((params, values) in late.groupBy { it.params }) {
            after.add(EventProperty(property.name, params, values.joinToString(",") { it.value }))
        }
    }
    return before to after
}

/** The `VALUE` parameter a list of periods carries, which a moved one keeps; none for any other. */
private fun period(property: EventProperty): Map<String, List<String>> =
    property.params.filterKeys { it.equals("VALUE", ignoreCase = true) }

/**
 * The overrides of occurrences at or after [from], following a master that
 * moved as [shift] moves a date: each keeps its own title, length and zones,
 * its start moving as far as its occurrence does, which a turned ordinal
 * weekday may take further than the start ([Shift.beside]), and its end
 * following by its length in elapsed time, and names its occurrence, moved
 * likewise, as the new [head] does. Each is moved from its reading as written, so one written at a time
 * the clocks skip goes on naming the occurrence it replaces, and is written
 * at its moved reading where it is written on the clock the series now
 * repeats on. The override of the occurrence cut at, [from], moves as that
 * occurrence does, [cut]: dragged from a date listed at another time of day
 * than the series', it goes with the drag. One [keep] refuses, from the
 * occurrence it replaced to the one it replaces, goes. Each one's own start
 * moves [less] seconds short of its occurrence, the offset an override for
 * this and future occurrences gave the occurrence the move was made from
 * ([split]). The web client moves them the same way.
 */
private fun carried(
    overrides: List<EventComponent>,
    head: EventComponent,
    from: Long,
    shift: Shift,
    user: String,
    cut: Shift = shift,
    keep: (EventProperty, EventProperty) -> Boolean = { _, _ -> true },
    less: Long = 0,
): List<EventComponent> {
    val out = mutableListOf<EventComponent>()
    // Each occurrence an override lands on, and the one it replaced.
    val taken = mutableMapOf<Long, Long>()
    val starts = head.property("DTSTART")
    val whole = starts?.let { CalendarsMapping.date(it) } ?: false
    for (item in overrides) {
        val at = key(item, user)
        val named = item.property("RECURRENCE-ID")
        if (at == 0L || at < from || named == null) continue
        val moving = if (at == from) cut else shift
        // One whose occurrence the turned rule has no day for goes ([Shift.gone]).
        if (moving.gone(at, named)) continue
        // One naming its occurrence in another form than the head's start, a
        // date for a timed series or a time for an all-day one, is named anew
        // in the head's form from the reading its occurrence lands at
        // ([Shift.landed]): a date's day at the series' time of day, a time's
        // reading on the clock the series was read on, the user's for one all
        // day. Never through its instant: a date's UTC midnight reads 19:00
        // the day before in New York, and Tokyo's midnight is the day before
        // in UTC.
        val form = CalendarsMapping.date(named) == whole
        val landed = if (form) null else moving.landed(at, named)
        val occurrence = when {
            landed == null -> moving(at, named)
            whole -> landed.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            else -> CalendarsMapping.placed(landed, zoneOf(CalendarsMapping.zone(starts, user)))
        }
        val clock = if (landed != null && !whole) landed else moving.clock(at, named)
        val identifier = identifier(head, occurrence, user, clock, named)
        if (!keep(named, identifier)) continue
        // Two overrides a move takes from different occurrences onto one
        // cannot both stand, and keeping one would lose the other's changes:
        // refused. Two copies of one override, as another client may leave
        // them, are one override still.
        if ((taken.putIfAbsent(occurrence, at) ?: at) != at) throw Immovable()
        // An override stays as it is while its occurrence does, by instant
        // and by reading: one moved from 01:45 to 02:45 on a day the clocks
        // skip from 02:00 to 03:00 names the same instant, at a new reading.
        if (occurrence == at && form && (clock == null || clock == CalendarsMapping.reading(named))) {
            out.add(item)
            continue
        }
        val opened = draft(item, user)
        val opens = item.property("DTSTART")
        // As far on as its occurrence, which a turned rule may take to
        // another day than the start's move ([Shift.beside]).
        val along = moving.beside(at, named, less)
        val start = along(opened.start, opens)
        // Its end follows its start by the override's length in elapsed
        // time, the length the listing gives it: one written at readings the
        // clocks skip, such as 02:50 to 03:50 on New York's 10 March 2024,
        // which the server places at one instant, stays as long. It is
        // written by that length where it lands the second time a reading
        // comes round, at its reading otherwise (component).
        val own = opened.copy(
            start = start,
            finish = start + (opened.finish - opened.start),
            reading = Reading(along.clock(opened.start, opens), null),
        )
        out.add(
            component(
                own.copy(recurrence = Recurrence()),
                item,
                recurrence = false,
                start = own.start,
                identifier = identifier,
            ),
        )
    }
    return out
}

/**
 * A `RECURRENCE-ID` naming the occurrence at [occurrence], in the form the
 * [head]'s own `DTSTART` uses so the two describe the same instant: at the
 * reading [clock] on the head's clock where given, which may be one the
 * clocks skip, as the occurrence's own start is written. It keeps the
 * parameters of [named], the one it replaces, other than the form's own
 * (`TZID`, `VALUE`): `RANGE=THISANDFUTURE` among them, without which an
 * override governing every later occurrence would govern its own alone.
 */
private fun identifier(
    head: EventComponent,
    occurrence: Long,
    user: String,
    clock: LocalDateTime? = null,
    named: EventProperty? = null,
): EventProperty {
    val starts = head.property("DTSTART")
    val written = if (clock != null && starts != null && !CalendarsMapping.date(starts) && !starts.value.trim().endsWith("Z") &&
        !Zones.same(CalendarsMapping.zone(starts, user), CalendarsMapping.UTC)
    ) {
        CalendarsMapping.stamp("RECURRENCE-ID", clock, CalendarsMapping.zone(starts, user), CalendarsMapping.floating(starts))
    } else {
        CalendarsMapping.like("RECURRENCE-ID", occurrence * 1000, starts, user)
    }
    val kept = named?.params.orEmpty().filterKeys { key -> !key.equals("TZID", ignoreCase = true) && !key.equals("VALUE", ignoreCase = true) }
    return if (kept.isEmpty()) written else written.copy(params = written.params + kept)
}

/**
 * A property, [name], naming the occurrence of [master]'s series at
 * [occurrence] in the form the series' start takes, a floating one as the
 * clock reads in the [user]'s zone: its date, or the reading the series
 * writes it at ([occurred], [given] the one the listing gives it). One the
 * series gives no reading, such as a date it lists at another time of day, is
 * named by its instant ([CalendarsMapping.occurrence]): a date listed at
 * London's second 01:30 on 27 October 2024 is not the 01:30 a daily rule
 * gives that day, which is the first. The web client names one the same way.
 */
private fun naming(name: String, master: EventComponent, occurrence: Long, user: String, given: String? = null): EventProperty {
    val starts = master.property("DTSTART")
    val allday = starts != null && CalendarsMapping.date(starts)
    val loose = CalendarsMapping.floating(starts)
    val zone = CalendarsMapping.zone(starts, user)
    val clock = if (allday || Zones.same(zone, CalendarsMapping.UTC)) null else occurred(master, occurrence, repeats(master, user), user, given)
    return clock?.let { CalendarsMapping.stamp(name, it, zone, loose) }
        ?: CalendarsMapping.occurrence(name, occurrence * 1000, zone, allday, loose)
}

/**
 * The tree with one occurrence excluded: its override dropped and its start
 * added to the master's `EXDATE` ([naming], [given] the reading the listing
 * gives it), which is how an occurrence is taken out of a series. An
 * override there for this and future occurrences goes on governing those
 * after it ([reanchored]). A floating series is read in the [user]'s zone.
 */
fun excluded(
    carried: List<EventComponent>,
    occurrence: Long,
    user: String = CalendarsMapping.UTC,
    given: String? = null,
): List<EventComponent> {
    val events = carried.filter { it.name.equals("VEVENT", ignoreCase = true) }
    val master = events.firstOrNull { !it.exception() } ?: return carried
    val exdate = naming("EXDATE", master, occurrence, user, given)
    val overrides = events.filter { it.exception() }
    val kept = overrides.filter { !matches(it, occurrence, user) }
    // An override for this and future occurrences goes on governing those
    // after this one ([reanchored]).
    val anchored = overrides.firstOrNull { matches(it, occurrence, user) && ranged(it) }?.let { reanchored(it, master, occurrence, user, overrides) }
    return listOf(master.copy(properties = master.properties + exdate)) + kept + listOfNotNull(anchored)
}

/** Whether [override] stands for its occurrence and every later one: its `RECURRENCE-ID` carries `RANGE=THISANDFUTURE`. */
private fun ranged(override: EventComponent): Boolean =
    override.property("RECURRENCE-ID")?.parameter("RANGE").equals("THISANDFUTURE", ignoreCase = true)

/**
 * [range], an override for this and future occurrences found at
 * [occurrence], once a change of that occurrence alone, an edit or a delete,
 * takes the occurrence from it: it goes on governing the later ones, so it
 * moves on to the next occurrence of [master]'s series it governs, the first
 * after this one with no override of its own, before any later override for
 * this and future occurrences takes over. Its `RECURRENCE-ID` names that
 * occurrence, its `RANGE` kept, and its own start and end move on as far as
 * that occurrence is from this one on the clock the series repeats on, so
 * the occurrences after keep the time and details they were listed with.
 * Null where it governs none after this one. [overrides] are the series'.
 * The web client re-anchors one the same way.
 */
private fun reanchored(range: EventComponent, master: EventComponent, occurrence: Long, user: String, overrides: List<EventComponent>): EventComponent? {
    val source = repeats(master, user)
    val named = range.property("RECURRENCE-ID") ?: return null
    // An all-day series' occurrences are named by their days, at their UTC midnights.
    val whole = master.property("DTSTART")?.let { CalendarsMapping.date(it) } ?: false
    val placed = { at: LocalDateTime ->
        if (whole) at.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond() else CalendarsMapping.placed(at, source)
    }
    val was = if (whole) {
        Instant.ofEpochSecond(occurrence).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay()
    } else {
        reading(named, occurrence, source, user) ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(occurrence), source)
    }
    // The next override for this and future occurrences, which takes over from its own.
    val bound = overrides.filter { it !== range && ranged(it) }.map { key(it, user) }.filter { it > occurrence }.minOrNull() ?: Long.MAX_VALUE
    var after = was
    var next: LocalDateTime? = null
    // An occurrence with an override of its own is that override's, not the range's.
    var left = overrides.size + 1
    while (next == null && left-- > 0) {
        val found = following(master, after, user) ?: return null
        val at = placed(found)
        if (at >= bound) return null
        if (overrides.none { matches(it, at, user) }) next = found else after = found
    }
    val to = next ?: return null
    val shift = shifting(occurrence, placed(to), source, source, user, was, to, allday = whole to whole)
    return carried(listOf(range), master, occurrence, shift, user).singleOrNull()
}

/**
 * One occurrence of a series as an event of its own: the form over the
 * occurrence's own override or, failing one, the master, with nothing of the
 * series on it.
 */
fun single(form: EventForm, carried: List<EventComponent>, user: String = CalendarsMapping.UTC): List<EventComponent> {
    val events = carried.filter { it.name.equals("VEVENT", ignoreCase = true) }
    val own = events.firstOrNull { it.exception() && matches(it, form.occurrence, user) }
        ?: events.firstOrNull { !it.exception() }
    return listOf(component(form, own, recurrence = false, start = form.start))
}

/**
 * One occurrence of a series moved to another calendar: [create] makes it an
 * event of its own there, then [exclude] takes it out of the series. The copy
 * is taken back if the series cannot be written, so the occurrence is never
 * left in both calendars. Once begun, the move runs to its end whatever
 * cancels its caller: cut short, the copy could stay beside the series, or be
 * taken back after the series had already let the occurrence go, leaving it
 * in neither. A caller cancelled meanwhile is thrown the cancellation, not
 * the move's answer.
 */
suspend fun <T> moveOccurrence(
    create: suspend () -> T,
    exclude: suspend () -> Unit,
    delete: suspend (T) -> Unit,
): T {
    // A caller cancelled before the move begins has nothing to finish.
    currentCoroutineContext().ensureActive()
    val moved = withContext(NonCancellable) {
        catching {
            val created = create()
            try {
                exclude()
            } catch (e: Exception) {
                catching { delete(created) }
                throw e
            }
            created
        }
    }
    currentCoroutineContext().ensureActive()
    return moved.getOrThrow()
}

/**
 * Whether an override replaces the occurrence starting at [occurrence], its
 * `RECURRENCE-ID` read as the tree names one, a floating one in the [user]'s
 * zone.
 */
fun matches(override: EventComponent, occurrence: Long, user: String = CalendarsMapping.UTC): Boolean =
    override.property("RECURRENCE-ID")?.let { CalendarsMapping.moment(it, user) / 1000 } == occurrence

/**
 * The occurrence the listing gives at [moment], as [carried], the event's
 * tree, names it: the same instant in a timed series, and in an all-day one,
 * whose days the listing gives at the [user]'s own midnight and the tree as
 * their dates, that day's UTC midnight. The day is [date], the one the
 * listing gives the occurrence ([Instance.date]), where given ([dated]).
 */
fun named(carried: List<EventComponent>, moment: Long, user: String, date: String? = null): Long {
    val starts = carried.firstOrNull { it.name.equals("VEVENT", ignoreCase = true) && !it.exception() }
        ?.property("DTSTART")
    if (moment <= 0 || starts == null || !CalendarsMapping.date(starts)) return moment
    return dated(moment, user, date).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
}

/**
 * The day of the all-day occurrence the listing gives at [moment], the
 * [user]'s midnight of it: [date], the one the listing gives it, where it
 * reads, else the day [moment] reads on the [user]'s clock. Where the clocks
 * skip a whole day, as Kiritimati's did on 31 December 1994, that day's
 * midnight is placed on the next, which is the day it reads on.
 */
internal fun dated(moment: Long, user: String, date: String? = null): LocalDate =
    date?.let { runCatching { LocalDate.parse(it.trim()) }.getOrNull() }
        ?: Instant.ofEpochSecond(moment).atZone(zoneOf(user)).toLocalDate()

/**
 * Whether [form] is written floating, its times naming no zone: only while
 * both its ends are still in the zone it was read in ([EventForm.floating]).
 * Floating belongs to the event, not to an end, as RFC 5545 has `DTEND`
 * float exactly when `DTSTART` does: once either end is given another zone,
 * both are pinned, the one left alone under the zone it was read in. The
 * web client decides it the same way.
 */
internal fun floats(form: EventForm): Boolean {
    if (form.floating.isBlank()) return false
    val zone = form.zone.start.ifBlank { CalendarsMapping.UTC }
    val ends = form.zone.finish.ifBlank { zone }
    return zone == form.floating && ends == form.floating
}

/**
 * One `VEVENT` from the form. [carried] is the component as the server last
 * sent it, whose properties the editor has no field for are kept.
 * [recurrence] says whether this component owns the series' `RRULE`;
 * [identifier] is an override's `RECURRENCE-ID`, null for any other.
 * [start] is the component's own start: the occurrence's for an override and
 * the master's for the series. Each end is stamped in its own zone, so
 * `DTSTART` and `DTEND` may carry different `TZID`s, and both ends are
 * written floating while the form [floats]. [alarmed] holds the alarms the
 * form's reminders were read from, [carried]'s own unless this is a new
 * override, whose are its series'.
 */
private fun component(
    form: EventForm,
    carried: EventComponent?,
    recurrence: Boolean,
    start: Long,
    identifier: EventProperty? = null,
    alarmed: EventComponent? = carried,
): EventComponent {
    val zone = form.zone.start.ifBlank { CalendarsMapping.UTC }
    val ends = form.zone.finish.ifBlank { zone }
    val loose = floats(form)
    val rule = if (recurrence) form.recurrence.rule(zone, form.allday, loose) else null
    // A series of listed dates alone, with no rule, keeps them, as the
    // repeat setting cannot say them; an RRULE the editor dropped takes its
    // exclusions and dates with it.
    val dates = if (recurrence && (rule != null || carried?.property("RRULE") == null)) {
        carried?.all("EXDATE").orEmpty() + carried?.all("RDATE").orEmpty()
    } else {
        emptyList()
    }
    // A description edited here leaves behind the rich copy another client
    // kept beside it, which would go on showing the old text there.
    val edited = form.description != descriptionText(form.original)
    val properties = mutableListOf<EventProperty>()
    // Tentative is the one status the editor sets. Turned off, it goes, and
    // a confirmed or cancelled event keeps its status.
    carried?.properties?.filterNot {
        it.name.uppercase() in MANAGED ||
            (edited && it.name.equals(CalendarsMapping.ALTERNATIVE, ignoreCase = true)) ||
            (it.name.equals("STATUS", ignoreCase = true) && (form.tentative || it.value.equals("TENTATIVE", ignoreCase = true)))
    }?.let(properties::addAll)
    properties.add(property("SUMMARY", form.title.trim()))
    // Each end as its clock reads, typed or stored, while it is still where
    // the form has it (live), so a time the clocks skip is written as it
    // reads rather than as its instant does; any other as its instant reads,
    // where that reading names it. The second time a reading the clocks read
    // twice comes round (CalendarsMapping.held), such as the end of an hour
    // from London's first 01:30 on 27 October 2024, its reading would name
    // the first, so a start there goes in UTC (CalendarsMapping.exact), which
    // loses the zone it was shown in: no other form names that instant.
    val opens = if (form.allday || start != form.start) null else live(form.reading.start, start, zone)
    val starts = opens?.let { CalendarsMapping.stamp("DTSTART", it, zone, loose) }
        ?: if (rule != null || dates.any { it.name.equals("RDATE", ignoreCase = true) }) {
            CalendarsMapping.stamp("DTSTART", start * 1000, zone, form.allday, loose)
        } else {
            CalendarsMapping.exact("DTSTART", start * 1000, zone, form.allday, loose)
        }
    properties.add(starts)
    // A series' start keeps the clock of the zone it repeats in, and a
    // floating one has no other, so there it is written the first time its
    // reading comes round: the end follows the start as written, by the
    // length shown.
    val begins = if (!form.allday && CalendarsMapping.held(start, zone)) CalendarsMapping.moment(starts, zone) / 1000 else start
    val finish = begins + (form.finish - form.start)
    val closes = if (form.allday || finish != form.finish) null else live(form.reading.finish, finish, ends)
    // An end no reading names in its start's zone, a floating one included,
    // goes as the event's length, which the server reads too and which
    // leaves the event in that zone. In another zone than its start's it
    // goes in UTC, which loses the zone it was shown in. The web client
    // writes both ends the same way.
    if (closes == null && !form.allday && CalendarsMapping.held(finish, ends) && (loose || Zones.same(ends, zone))) {
        properties.add(property("DURATION", CalendarsMapping.duration(finish - begins)))
    } else {
        properties.add(
            closes?.let { CalendarsMapping.stamp("DTEND", it, ends, loose) }
                ?: CalendarsMapping.exact("DTEND", finish * 1000, ends, form.allday, loose),
        )
    }
    if (form.location.isNotBlank()) properties.add(property("LOCATION", form.location.trim()))
    if (form.colour.isNotBlank()) properties.add(property("COLOR", form.colour.trim()))
    if (form.url.isNotBlank()) properties.add(property("URL", form.url.trim()))
    if (form.tentative) properties.add(property("STATUS", "TENTATIVE"))
    val description = if (edited) form.description.trim() else form.original
    if (description.isNotBlank()) properties.add(property("DESCRIPTION", description))
    if (rule != null) properties.add(property("RRULE", rule))
    properties.addAll(dates)
    identifier?.let(properties::add)
    // The alarms the reminder setting cannot say are kept as they are, and so
    // is each one it can whose reminder the form still has; a reminder no
    // alarm holds is a new one. The form shows alarms at the same time as
    // one reminder, so each it keeps keeps every one of them.
    val nested = carried?.components?.filterNot { it.name.equals("VALARM", ignoreCase = true) }.orEmpty()
    val held = alarmed?.let(::alarms).orEmpty()
    val counts = held.mapNotNull(CalendarsMapping::minutes)
    val asked = form.reminders.distinct().flatMap { minutes -> List(maxOf(1, counts.count { it == minutes })) { minutes } }
    return EventComponent("VEVENT", properties, nested + CalendarsMapping.alarms(held, asked, form.title.trim()))
}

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
