// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.ui.calendar

import org.mochios.android.sync.CalendarsMapping
import org.mochios.calendars.model.Instance
import org.mochios.calendars.ui.editor.EventForm
import org.mochios.calendars.ui.editor.Scope
import org.mochios.calendars.ui.editor.stated
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** The grid a dragged block snaps to, in hours: a quarter of an hour. */
const val SNAP = 0.25f

/** [hours] rounded to the nearest quarter of an hour. */
fun snap(hours: Float): Float = (hours / SNAP).roundToInt() * SNAP

/**
 * A lifted block carried [hours] down the day, negative for up: it keeps its
 * length, snaps to the quarter hour, and stops at the day's ends.
 */
fun moved(cut: Cut, hours: Float): Cut {
    val length = cut.to - cut.from
    val from = snap(cut.from + hours).coerceIn(0f, (24f - length).coerceAtLeast(0f))
    return Cut(from, from + length, cut.backwards)
}

/**
 * A block whose end handle was dragged to [hours] from midnight: the end
 * snaps to the quarter hour, comes no nearer the start than one, and goes
 * no later than the day's end.
 */
fun resized(cut: Cut, hours: Float): Cut {
    val least = minOf(cut.from + SNAP, 24f)
    return Cut(cut.from, snap(hours).coerceIn(least, 24f), cut.backwards)
}

/**
 * The clock reading [hours] from midnight on [day], to the minute; 24 is the
 * next day's midnight. It may be one the clocks skip, such as 02:30 on New
 * York's 10 March 2024, which no instant reads.
 */
fun reading(day: LocalDate, hours: Float): LocalDateTime {
    val minutes = (hours * 60).roundToInt()
    if (minutes >= 1440) return day.plusDays(1).atStartOfDay()
    return day.atTime(LocalTime.ofSecondOfDay(minutes.coerceAtLeast(0) * 60L))
}

/**
 * The instant [hours] from midnight on [day] by the clock in [zone], to the
 * minute; 24 is the next day's midnight. A time the clocks skip or read twice
 * is placed where the server places it ([CalendarsMapping.placed]), as the
 * web client places a drop: 02:30 on New York's 10 March 2024 at 03:30 in
 * summer time. [second] is the second past that minute, a start's own kept.
 */
fun at(day: LocalDate, hours: Float, zone: ZoneId, second: Int = 0): Long = CalendarsMapping.placed(reading(day, hours).withSecond(second), zone)

/**
 * Where [seconds], an occurrence of a series or the series' own start, lands
 * when a drag moves the occurrence at [from] to [to]: as far on by the clock
 * in [zone] as that one moved, so a time across a clock change from it keeps
 * its time of day there, placed where the server places it
 * ([CalendarsMapping.placed]). The occurrence dragged lands where it was
 * dropped. [seconds] and [from] read as [own] and [opened], the readings
 * the listing gives them where their zone skips the one their instants read
 * ([Instance.reading]), so a series written at 02:30 on a day the clocks
 * skip, drawn at 03:30, moves from 02:30; [to] reads as [dropped], the
 * clock reading the drop was made at on [zone]'s clock, where it names [to],
 * so one dropped on 02:30 that day moves to 02:30. A drop names a minute,
 * and the occurrence keeps its seconds there, as the write keeps them: one
 * at 09:00:30 dropped on 10:00 lands at 10:00:30, and every other an hour on.
 * A [to] that is [from], as a resize gives, moves nothing.
 */
fun slid(
    seconds: Long,
    from: Long,
    to: Long,
    zone: ZoneId,
    own: String? = null,
    opened: String? = null,
    dropped: LocalDateTime? = null,
): Long {
    if (to == from) return seconds
    val clock = { at: Long, given: String? -> stated(given) ?: Instant.ofEpochSecond(at).atZone(zone).toLocalDateTime() }
    val start = clock(from, opened)
    val seconded = { at: LocalDateTime -> at.withSecond(start.second).withNano(start.nano) }
    val landed = dropped?.let(seconded)?.takeIf { CalendarsMapping.placed(it, zone) == to } ?: seconded(clock(to, null))
    // The one dragged lands at [to] itself where that holds its seconds, which
    // may be the second time a reading comes round, as the write puts it.
    if (seconds == from) return if (clock(to, null).second == start.second) to else CalendarsMapping.placed(landed, zone)
    return CalendarsMapping.placed(clock(seconds, own).plusSeconds(ChronoUnit.SECONDS.between(start, landed)), zone)
}

/**
 * [seconds] moved on by whole [days] by the clock in [zone], as a chip
 * dragged to another day moves each end, placed where the server places it
 * ([CalendarsMapping.placed]).
 */
fun stepped(seconds: Long, days: Long, zone: ZoneId): Long =
    CalendarsMapping.placed(Instant.ofEpochSecond(seconds).atZone(zone).toLocalDateTime().plusDays(days), zone)

/**
 * The occurrence's ends, epoch seconds, after its block on [day] went from
 * [before] to [after] on [target]. A move carries the whole occurrence by
 * as far as the block moved, so one that crosses midnight and stands on
 * this day for part of itself moves entirely, and the length is kept; a
 * [resize] leaves the start alone and ends the occurrence where the block's
 * bottom now is. The start moves by the clock the block's top is placed
 * by, [startZone], and the bottom by [finishZone].
 */
fun dropped(
    instance: Instance,
    day: LocalDate,
    before: Cut,
    target: LocalDate,
    after: Cut,
    startZone: ZoneId,
    finishZone: ZoneId,
    resize: Boolean,
): Pair<Long, Long> {
    if (resize) return instance.start to at(day, after.to, finishZone)
    val shift = at(target, after.from, startZone) - at(day, before.from, startZone)
    return instance.start + shift to instance.finish + shift
}

/**
 * The clock reading on [zone]'s clock the occurrence's start lands at when
 * its block on [day] goes from [before] to [after] on [target], as
 * [dropped] moves it: its own start's reading moved as far as the block's
 * top moved by the clock. A block dropped on 02:30 of New York's 10 March
 * 2024, which the clocks skip, names 02:30, though the instant it lands on
 * reads 03:30. Null for a [resize], which leaves the start where it is.
 */
fun lands(
    instance: Instance,
    day: LocalDate,
    before: Cut,
    target: LocalDate,
    after: Cut,
    zone: ZoneId,
    resize: Boolean,
): LocalDateTime? {
    if (resize) return null
    val own = Instant.ofEpochSecond(instance.start).atZone(zone).toLocalDateTime().withSecond(0).withNano(0)
    return own.plusMinutes(ChronoUnit.MINUTES.between(reading(day, before.from), reading(target, after.from)))
}

/**
 * Whether a move of [instance] over [scope] takes [occurrence], which the
 * move's preview then draws where the move puts it: the occurrence itself,
 * known by its identity rather than its start, since "This event" may have
 * moved an override onto another occurrence's start; every occurrence of a
 * series moved whole; and each from the one moved on for "This and
 * following", by its place in the series, as the series is cut there: an
 * override's is the occurrence it replaces, wherever it was moved.
 */
fun takes(instance: Instance, scope: Scope, occurrence: Instance): Boolean =
    occurrence.event == instance.event && (
        !instance.recurring || occurrence.identity == instance.identity ||
            scope == Scope.ALL || (scope == Scope.FOLLOWING && occurrence.occurrence >= instance.occurrence)
        )

/** How long a drag rests at a grid's edge before the page turns, and again for each further page. */
const val PAGE_HOLD = 500L

/**
 * A page turned by resting a drag at a grid's edge: the first turn comes
 * once the finger has rested there for [PAGE_HOLD], and another each hold
 * for as long as it stays. Leaving the edge, or crossing to the other,
 * starts the count again.
 */
class Dwell {
    private var since: Long? = null
    private var direction = 0

    /** [direction] is 0 away from any edge, -1 at the start and 1 at the end; returns the page to turn now, or 0. */
    fun step(direction: Int, now: Long): Int {
        if (direction != this.direction) {
            this.direction = direction
            since = if (direction == 0) null else now
            return 0
        }
        val began = since ?: return 0
        if (now - began < PAGE_HOLD) return 0
        since = now
        return direction
    }

    fun reset() {
        since = null
        direction = 0
    }
}

/**
 * The page a drag resting at [x] wants, from the columns' outer edges
 * [first] and [last], the sides the first and last days are drawn on: -1
 * within [edge] of the first day's side or beyond it, over the gutter, 1
 * within it of the last day's side or beyond, 0 between. The first day is
 * on the left in a left-to-right layout and on the right in a right-to-left
 * one. The caller asks only while the finger is over the grid.
 */
fun edge(x: Float, first: Float, last: Float, edge: Float): Int {
    val width = kotlin.math.abs(last - first)
    val across = if (last >= first) x - first else first - x
    return when {
        across < edge -> -1
        across > width - edge -> 1
        else -> 0
    }
}

/**
 * A form made all day for a block dropped in the all-day band: from the day
 * [days] after its own first day, as the views read that day in [zone], over
 * [length] days. An all-day form holds the UTC midnights of its first day
 * and of the day after its last.
 */
fun whole(form: EventForm, days: Long, length: Long, zone: ZoneId): EventForm {
    val first = Instant.ofEpochSecond(form.start).atZone(if (form.allday) ZoneOffset.UTC else zone).toLocalDate().plusDays(days)
    return form.copy(
        allday = true,
        start = first.atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
        finish = first.plusDays(maxOf(1L, length)).atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
    )
}

/**
 * A form made timed for an all-day bar dropped in the time grid: on the day
 * [days] after its own first day, from [hours] past midnight by the [user]'s
 * clock, lasting [length] seconds, [second] seconds past its minute.
 */
fun clocked(form: EventForm, days: Long, hours: Float, length: Long, user: ZoneId, second: Int = 0): EventForm {
    val first = Instant.ofEpochSecond(form.start).atZone(if (form.allday) ZoneOffset.UTC else user).toLocalDate()
    val begins = at(first.plusDays(days), hours, user, second)
    return form.copy(allday = false, start = begins, finish = begins + length)
}
