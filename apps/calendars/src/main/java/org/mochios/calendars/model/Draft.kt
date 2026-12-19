// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.model

/**
 * The editor's form as it goes to and from the server, the web client's
 * `EventDraft` (`apps/calendars/web/src/lib/ical.ts`) as JSON. The server
 * reads an event or one of its occurrences into it and writes events from
 * it, and does every piece of iCalendar work; the phone only fills the form.
 * A day is `YYYY-MM-DD` as it reads in the zone of its end, a time minutes
 * past midnight, an instant epoch seconds. [startTime] and [finishTime] are
 * the wire's own names, and are ignored for an all-day event, whose [finish]
 * is its last day. [instants] holds an end at the second time its reading
 * comes round, which the reading alone names the first of; [seconds] the
 * seconds past its minute an end is written at; [carried] how the occurrence
 * a monthly or yearly series was moved by moved, which the phone hands back
 * as it was given; [floating] the zone a floating event was read in.
 * [tentative] is its `STATUS`, and [original] the description as the event
 * holds it, which [description] shows as text. [reminders] are minutes before
 * the start, which an alarm another client wrote in seconds holds a part of.
 */
data class EventDraft(
    val title: String = "",
    val calendar: String = "",
    val allday: Boolean = false,
    val start: String = "",
    val startTime: Int = 0,
    val finish: String = "",
    val finishTime: Int = 0,
    val zone: Zone = Zone(),
    val instants: Instants? = null,
    val seconds: Seconds? = null,
    val carried: Carried? = null,
    val floating: String? = null,
    val location: String = "",
    val colour: String = "",
    val url: String = "",
    val tentative: Boolean = false,
    val description: String = "",
    val original: String = "",
    val repeat: Repeat = Repeat(),
    val reminders: List<Double> = emptyList(),
)

/** The instants a draft's ends are held at, where each is not the one its reading names; null for an end it names. */
data class Instants(val start: Long? = null, val finish: Long? = null)

/** The seconds past its minute each timed end of a draft is written at; null for an end on the minute. */
data class Seconds(val start: Int? = null, val finish: Int? = null)

/** The days, `YYYY-MM-DD`, the occurrence a monthly or yearly series was moved by was moved from and to. */
data class Carried(val from: String = "", val to: String = "")

/**
 * A draft's repeat, the web's `Repeat`: [frequency] `never`, `daily`,
 * `weekly`, `monthly` or `yearly`; [weekdays] 0 for Sunday to 6; [ending]
 * `never`, `until` or `count`, with [until] the last day the series may fall
 * on and [count] how many occurrences; [week] the weekday token a weekly
 * rule's weeks start on, where it names one; [rule] the `RRULE` as it was
 * read, written back as it is while the settings are untouched, and empty
 * once they change.
 */
data class Repeat(
    val frequency: String = "never",
    val interval: Int = 1,
    val weekdays: List<Int> = emptyList(),
    val ending: String = "never",
    val until: String = "",
    val count: Int = 10,
    val week: String? = null,
    val rule: String = "",
)

/**
 * The override for this and future occurrences that governs the occurrence
 * open or dragged, by its `RECURRENCE-ID` as the listing gives it, with the
 * start the listing gives that occurrence ([Instance.governor]): the server
 * opens and writes the occurrence from that override.
 */
data class Governing(val override: Long = 0, val start: Long = 0)

/** The body of `-/events/open`: the event as stored, and the form it opens on. */
data class OpenResponse(val event: Event = Event(), val draft: EventDraft = EventDraft())

/**
 * The body of `-/events/save`. [event] is the event as written: the series
 * cut before the occurrence for "This and following", the series that left
 * an occurrence behind for one taken to another calendar. [following] is
 * the event the editor goes on as where that is another: the series from the
 * occurrence on, or the occurrence on its own. [start] is where the edited
 * occurrence now is, as the listing gives a start, [occurrence] the
 * occurrence of its series it is and [override] the override for this and
 * future occurrences governing it there; [draft] the form it goes on as.
 */
data class SaveResponse(
    val event: Event = Event(),
    val following: Event? = null,
    val start: Long? = null,
    val occurrence: Long? = null,
    val override: Long? = null,
    val draft: EventDraft? = null,
)

/**
 * The body of `-/events/move`: the event as written, and any event the move
 * made besides, which undoing it takes away: [following], the series from
 * the occurrence dragged on, and [created], an event made of one occurrence.
 */
data class MoveResponse(
    val event: Event = Event(),
    val following: Event? = null,
    val created: Event? = null,
)

/** The body of `-/events/delete`: the event as rewritten where an occurrence, or the ones from it on, went; null where the whole event went. */
data class DeleteResponse(val event: Event? = null)
