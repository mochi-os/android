// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.ui.editor

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.sync.CalendarsMapping
import org.mochios.android.sync.EventComponent
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.Zones
import org.mochios.android.util.catching
import org.mochios.android.util.descriptionText
import org.mochios.calendars.model.Calendar
import org.mochios.calendars.model.Event
import org.mochios.calendars.model.Hours
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.Preferences
import org.mochios.calendars.model.Zone
import org.mochios.calendars.di.Viewer
import org.mochios.calendars.model.defaultCalendar
import org.mochios.calendars.R
import org.mochios.android.i18n.Format
import org.mochios.android.share.Shared
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.repository.EventChangedException
import org.mochios.calendars.storage.Memory
import org.mochios.calendars.storage.MemoryStore
import org.mochios.calendars.storage.VisibilityStore
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import javax.inject.Inject

/**
 * The event editor. [event] is null for a new event, a copy of another
 * included, which Create makes: [copying] says the form was filled from an
 * original, whose title opens selected to be typed over. [occurrence] is the occurrence the user opened, which "This
 * event" detaches, as the event's tree names it: a timed occurrence's own
 * start, epoch seconds, and the UTC midnight of an all-day one's date;
 * [moment] is the same occurrence's start as the server lists it, which a
 * series cut there is told: for an override, the start of the occurrence it
 * replaces, wherever it was moved. Both are 0 for a new event or one that does not
 * repeat. [zone] is the zone each end is typed and written in, the user's
 * own for a new event. [copy] is a copy the user asked for, with how far it
 * reaches, which the screen opens the editor on.
 */
data class EditorUiState(
    val event: String? = null,
    val copying: Boolean = false,
    val occurrence: Long = 0,
    val moment: Long = 0,
    val calendars: List<Calendar> = emptyList(),
    val calendar: String = "",
    val title: String = "",
    /** A save was tried without a title, which the title field says until one is typed. */
    val untitled: Boolean = false,
    /** How many saves were tried without a title; each takes the user to the title. */
    val asked: Int = 0,
    val allday: Boolean = false,
    val start: Long = 0,
    val finish: Long = 0,
    /**
     * Each timed end as its clock reads, as typed or as the event stores it,
     * which the form shows and writes while it is still the end's own
     * ([live]): a time the clocks skip has no instant that reads it.
     */
    val reading: Reading = Reading(),
    val zone: Zone = Zone(),
    /** The zone a floating event's times were read in, which they are written back floating from; blank for any other. */
    val floating: String = "",
    val location: String = "",
    /** The event's own colour, blank for its calendar's. */
    val colour: String = "",
    val url: String = "",
    /** The event is only tentative, its `STATUS`. */
    val tentative: Boolean = false,
    val description: String = "",
    /** The description as the event holds it, which [description] shows as text. */
    val original: String = "",
    val recurrence: Recurrence = Recurrence(),
    /** The repeat's custom settings are open, as the web editor's Custom choice opens them. */
    val custom: Boolean = false,
    val reminders: List<Int> = emptyList(),
    /**
     * The times of day the ends had, minutes past midnight, while All day is
     * on: turning it off again puts them back. Null for an event that opened
     * all day with no times of its own, which comes back from midnight to the
     * last minute of its day.
     */
    val clock: Pair<Int, Int>? = null,
    val etag: String = "",
    val recurring: Boolean = false,
    /**
     * The master's own start, epoch seconds, when a recurring event is open;
     * the form shows the occurrence, so a change to the whole series moves it
     * by the same amount rather than onto the occurrence's date.
     */
    val series: Long = 0,
    val prompt: Prompt? = null,
    /** The save the prompt asks about is the one leaving makes: the screen goes once it lands. */
    val closing: Boolean = false,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val confirming: Boolean = false,
    val error: MochiError? = null,
    /** The event, or what the form needs, failed to load: no form is shown, only this and Retry. */
    val failure: MochiError? = null,
    /** A save or delete was refused because the event changed elsewhere; Reload reads it again. */
    val changed: Boolean = false,
    /** A save or copy of the series was refused: its repeat cannot carry the move ([Immovable]). */
    val immovable: Boolean = false,
    /**
     * The form and calendar as the editor opened them, which an edit is
     * measured against: leaving with anything different asks first.
     */
    val opened: Pair<EventForm, String>? = null,
    val deleted: Boolean = false,
    /** An event the screen goes on as: the one a copy made, or a save left the occurrence in. */
    val follow: Follow? = null,
    /** A new event was made: the screen goes back to the calendar, which says so. */
    val created: Boolean = false,
    /** Leaving saved what was pending, so the screen can go. */
    val left: Boolean = false,
    /** Leaving with a change that cannot be saved, no title or an end before the start: ask before it is dropped. */
    val discarding: Boolean = false,
) {
    val writable: Boolean get() = calendars.firstOrNull { it.id == calendar }?.readonly != true

    /** An event in one of the user's own calendars, which Share offers: calendars are private. */
    val shareable: Boolean get() = event != null && calendars.firstOrNull { it.id == calendar }?.kind == Calendar.KIND_OWN

    /**
     * Whether the end follows the start as instants, which Save waits for.
     * A timed event may end as it starts; an all-day one holds the day after
     * its last, so its last day may be its first but no earlier.
     */
    val ordered: Boolean get() = if (allday) finish > start else finish >= start
}

/** An event to go on as, at the occurrence listed at [moment]. */
data class Follow(val event: String, val moment: Long)

/**
 * The occurrence listed at [moment] that the override for this and future
 * occurrences whose `RECURRENCE-ID` the listing gives as [override] governs,
 * placed at [at], the form's start.
 */
data class Governed(val moment: Long, val override: Long, val at: Long)

/** How long typing in a one-time event rests before it is saved. */
private const val PAUSE = 1_000L

/** Which question the screen is asking: "This event or all events?", and why. */
enum class Prompt {
    SAVE,
    DELETE,
    COPY,
}

@HiltViewModel
class EventEditViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: CalendarsRepository,
    private val viewer: Viewer,
    handle: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val _shares = MutableSharedFlow<Shared>(extraBufferCapacity = 1)

    /** The event, readied for the system share sheet. */
    val shares: SharedFlow<Shared> = _shares.asSharedFlow()

    /** Share the event as the form holds it, its times written in [format]. */
    fun share(format: Format) {
        val state = _uiState.value
        if (!state.shareable) return
        _shares.tryEmit(eventShare(state, zone, context.resources, context.resources.configuration.locales[0], format))
    }

    /** The tree the server last sent, whose unmanaged properties are kept. */
    private var carried: Event? = null

    /**
     * Opened on an occurrence an override for this and future occurrences
     * governs, the form it opened on, that override's ([governing]), and the
     * series' own form there, the master moved onto it, which a save of the
     * whole series starts from ([rebased]). Null for any other.
     */
    private var ruled: Pair<EventForm, EventForm>? = null

    /** The zone the editor writes in when the event names none. */
    val zone: String
        get() = viewer.zone()

    /** The user's preferences as last read, which turning all day off starts from. */
    private var preferences = Preferences()

    /** Reads the user's preferences, keeping them for later; null when they cannot be read. */
    private suspend fun read(): Preferences? =
        catching { repository.getPreferences() }.getOrNull()?.also { preferences = it }

    /** How the editor was opened, which Retry does again after a failure to load. */
    private var opening: () -> Unit = {}

    /** The calendar viewed on its own that a new event was asked for from; empty for none. */
    private val chosen: String = handle.get<String>("calendar").orEmpty()

    /**
     * The reading the listing gives the occurrence opened where its zone
     * skips the one its start reads ([Instance.reading]), which it opens at
     * and a move of the series is measured from; null for none, when the
     * series is read for it.
     */
    private val given: String? = handle.get<String>("reading")?.takeIf { it.isNotBlank() }

    /**
     * The date the listing gives the all-day occurrence opened, with the
     * moment it lists it at, which it names ([named]): where the clocks skip
     * a whole day, that moment does not read on its date. Null for none.
     */
    private val dated: Pair<Long, String>? = handle.get<String>("date")?.takeIf { it.isNotBlank() }?.let { date ->
        (handle.get<String>("occurrence")?.toLongOrNull() ?: 0) to date
    }

    /**
     * The override for this and future occurrences the listing says governs
     * the occurrence opened ([Instance.governor]), by its `RECURRENCE-ID` as
     * the listing gives it, with the moment the listing gives the occurrence
     * and where it places it, the form's start ([listed]): the occurrence
     * opens from that override, not from the master. Null for none.
     */
    private val governed: Governed? = handle.get<String>("override")?.toLongOrNull()?.let { override ->
        handle.get<String>("listed")?.toLongOrNull()?.let { at ->
            Governed(handle.get<String>("occurrence")?.toLongOrNull() ?: 0, override, at)
        }
    }

    init {
        val event = handle.get<String>("event")?.takeIf { it.isNotBlank() && it != "new" }
        val occurrence = handle.get<String>("occurrence")?.toLongOrNull() ?: 0
        val start = handle.get<String>("start")?.toLongOrNull() ?: 0
        // The route says all-day or timed when a tap on the grid chose it,
        // and nothing when the screen's own "new event" action opened us.
        val allday = when (handle.get<String>("allday")) {
            "1" -> true
            "0" -> false
            else -> null
        }
        val source = handle.get<String>("source")
        val zones = handle.get<String>("zones").orEmpty().split(",")
        val instance = Instance(
            summary = handle.get<String>("summary").orEmpty(),
            location = handle.get<String>("location").orEmpty(),
            description = handle.get<String>("description").orEmpty(),
            start = start,
            finish = handle.get<String>("finish")?.toLongOrNull() ?: 0,
            allday = handle.get<String>("allday") == "1",
            date = handle.get<String>("date")?.takeIf { it.isNotBlank() },
            zone = Zone(zones.getOrElse(0) { "" }, zones.getOrElse(1) { "" }),
        )
        _uiState.value = EditorUiState(
            event = event,
            copying = source == "occurrence",
        )
        opening = {
            if (source == "occurrence") copy(instance) else load(event, occurrence, start, allday, instance.finish)
        }
        opening()
    }

    /** Saves, and everything that writes the event, go one at a time. */
    private val writing = Mutex()
    private var pause: Job? = null

    /**
     * A save was refused because the event changed elsewhere: nothing more
     * is written over it until Reload reads it again.
     */
    private var refused = false

    /** Opens the editor again after it failed to load. */
    fun retry() = opening()

    /**
     * Reads the open event again after a save or delete was refused because
     * it changed elsewhere, replacing the form with what the server now holds.
     */
    fun reload() {
        val state = _uiState.value
        val event = state.event ?: return
        viewModelScope.launch {
            _uiState.value = state.copy(changed = false, error = null)
            try {
                fill(repository.getEvent(event), state.moment, state.calendars)
                refused = false
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /**
     * Opens the stored [event], or a new one at [start] when it names none:
     * over [finish] when a span was marked out on the grid, all day across
     * the days from [start] to [finish] when a run of days was picked, and
     * for the default length otherwise.
     */
    private fun load(event: String?, occurrence: Long, start: Long, allday: Boolean?, finish: Long) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, failure = null)
            val calendars = calendars() ?: return@launch
            if (event == null) {
                val preferences = read()
                val memory = remembered(MemoryStore.memory(context), zone, start, allday)
                // A tap keeps the clock time it was made at in the user's
                // zone, read in whatever zone is remembered; an all-day form
                // holds the UTC midnight of its day, as a loaded one does,
                // and runs to the end of it.
                val begins = when {
                    memory.allday -> day(if (start > 0) start else Instant.now().epochSecond)
                    start > 0 -> moved(start, zone, memory.zone.start)
                    else -> opening(preferences?.hours ?: Hours())
                }
                val length = when {
                    memory.allday -> 86_400L
                    start > 0 && finish > start -> finish - start
                    else -> 60L * (preferences?.duration ?: 60)
                }
                val opened = EditorUiState(
                    calendars = calendars,
                    calendar = preferred(calendars, preferences?.calendar.orEmpty()),
                    allday = memory.allday,
                    start = begins,
                    finish = begins + length,
                    zone = memory.zone,
                    reminders = defaultReminders(preferences?.reminder ?: 15),
                    isLoading = false,
                )
                // A run of days picked on the grid comes all day with a span:
                // it opens over the days the span falls on, and keeps the
                // span's times beneath for turning all day off, as switching
                // a timed event to all day does.
                _uiState.value = if (allday == true && start > 0 && finish > start) {
                    val timed = opened.copy(
                        allday = false,
                        start = moved(start, zone, memory.zone.start),
                        finish = moved(finish, zone, memory.zone.finish),
                    )
                    toggled(timed, true, zone)
                } else {
                    opened
                }
                settled()
                return@launch
            }
            // Read beside the event, for the times turning all day off gives.
            val preferring = async { read() }
            try {
                val loaded = repository.getEvent(event)
                preferring.await()
                fill(loaded, occurrence, calendars)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, failure = e.toMochiError())
            }
        }
    }

    /**
     * A copy of an occurrence with no stored event to load - a subscription's
     * or a birthday - opened as a new event from the occurrence as listed,
     * with the reminder a new event gets, which Create makes.
     */
    private fun copy(instance: Instance) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, failure = null)
            val calendars = calendars() ?: return@launch
            val preferences = read()
            open(copied(instance, zone, preferences?.reminder ?: 15), calendars, preferred(calendars, preferences?.calendar.orEmpty()))
        }
    }

    /**
     * The editor on a copy's [form], in [calendar]: a new event, which Create
     * makes. [baseline] is what closing measures edits against when the copy
     * already carries some: the copy as the stored event would give it.
     */
    private fun open(
        form: EventForm,
        calendars: List<Calendar>,
        calendar: String,
        baseline: Pair<EventForm, String>? = null,
    ) {
        _uiState.value = EditorUiState(
            copying = true,
            calendars = calendars,
            calendar = calendar,
            title = form.title,
            allday = form.allday,
            start = form.start,
            finish = form.finish,
            reading = form.reading,
            zone = form.zone,
            floating = form.floating,
            location = form.location,
            colour = form.colour,
            url = form.url,
            tentative = form.tentative,
            description = form.description,
            original = form.original,
            recurrence = form.recurrence,
            custom = !form.recurrence.plain,
            reminders = form.reminders,
            isLoading = false,
        )
        settled()
        if (baseline != null) _uiState.value = _uiState.value.copy(opened = baseline)
    }

    /** The calendars the editor offers, the default first; null once a failure to list them is shown. */
    private suspend fun calendars(): List<Calendar>? = try {
        repository.listCalendars()
            .filterNot { it.readonly }
            .sortedWith(compareByDescending<Calendar> { it.default }.thenBy(NaturalCompare) { it.name })
    } catch (e: Exception) {
        _uiState.value = _uiState.value.copy(isLoading = false, failure = e.toMochiError())
        null
    }

    /**
     * Keeps a created event's all-day setting and zones for the next new
     * event on this device, as [preferred] keeps its calendar; an edit of a
     * stored event says nothing about what the user makes next.
     */
    private fun remember(state: EditorUiState) {
        if (state.event != null) return
        MemoryStore.memory(context, Memory(allday = state.allday, zone = form(state).zone))
    }

    /**
     * The calendar a new event lands in, of [calendars], those it can be
     * written to: the one viewed on its own that the editor was opened from,
     * else the one the preferences name, else the built-in default.
     */
    private fun preferred(calendars: List<Calendar>, preference: String): String =
        calendars.firstOrNull { it.id == chosen }?.id ?: defaultCalendar(calendars, preference)

    /**
     * The form for a loaded event, showing the occurrence the user opened,
     * which the server lists at [moment]. A floating time reads in the user's
     * own zone, as the server lists it.
     */
    private fun fill(loaded: Event, moment: Long, calendars: List<Calendar>) {
        carried = loaded
        val master = loaded.master()
        // The tree names an all-day occurrence by its date, which reads as
        // that day's UTC midnight; the server lists it at the user's own,
        // which where the clocks skip that whole day does not read on that
        // date, and gives the date beside it.
        val occurrence = named(loaded.components, moment, zone, dated?.takeIf { it.first == moment }?.second)
        val override = loaded.overrides().firstOrNull { matches(it, occurrence, zone) }
        // An occurrence no override names may be one an override for this
        // and future occurrences governs, as the listing said: it shows that
        // override's details at the place the listing gave it, and "This
        // event" writes its own override from them.
        val governing = governed?.takeIf { override == null && it.moment == moment }?.let { given ->
            val named = named(loaded.components, given.override, zone)
            loaded.overrides().firstOrNull { matches(it, named, zone) }?.let { found -> found to given.at }
        }
        val shown = override ?: governing?.first ?: master ?: EventComponent("VEVENT")
        val starts = shown.property("DTSTART")
        val allday = starts != null && CalendarsMapping.date(starts)
        val declared = starts?.let { CalendarsMapping.moment(it, zone) / 1000 } ?: loaded.start
        val length = shown.property("DTEND")?.let { CalendarsMapping.moment(it, zone) / 1000 - declared }
            ?: shown.value("DURATION").takeIf { it.isNotBlank() }?.let { CalendarsMapping.seconds(it) }
            ?: if (allday) 86_400L else 3_600L
        // An occurrence with no override of its own still shows its own times
        // rather than the series', which is the one the master declares, at
        // its reading in the series where the master is moved onto it.
        val at = when {
            governing != null -> governing.second
            override == null && occurrence > 0 -> occurrence
            else -> declared
        }
        val reading = when {
            allday || governing != null -> Reading()
            at == declared -> stored(shown, written(shown, zone), zone)
            master != null -> opening(master, occurrence, zone, given)
            else -> Reading()
        }
        // An override replaces its occurrence whole: its reminders are its own,
        // and one with none has none.
        val alarms = alarms(shown)
        // A timed series' own start, which says the last day its end lets in.
        val first = master?.property("DTSTART")
            ?.takeIf { !CalendarsMapping.date(it) }
            ?.let { CalendarsMapping.moment(it, zone) / 1000 } ?: 0L
        val repeat = recurrence(master?.value("RRULE"), master?.let { written(it, zone).start } ?: zone, first)
        _uiState.value = EditorUiState(
            event = loaded.id,
            occurrence = occurrence,
            moment = moment,
            calendars = calendars,
            calendar = loaded.calendar,
            title = shown.value("SUMMARY"),
            allday = allday,
            start = at,
            finish = at + length,
            // The ends as the event writes them, so one written at a time
            // the clocks skip opens, and saves, as it reads; an occurrence
            // the master is moved onto reads as the series writes it there.
            reading = reading,
            zone = written(shown, zone),
            floating = if (CalendarsMapping.floating(starts)) zone else "",
            location = shown.value("LOCATION"),
            colour = shown.value("COLOR"),
            url = shown.value("URL"),
            tentative = tentative(shown),
            description = descriptionText(shown.value("DESCRIPTION")),
            original = shown.value("DESCRIPTION"),
            recurrence = repeat,
            custom = !repeat.plain,
            reminders = alarms.mapNotNull(::alarmMinutes).distinct(),
            etag = loaded.etag,
            recurring = master?.property("RRULE") != null || master?.property("RDATE") != null,
            series = master?.property("DTSTART")?.let { CalendarsMapping.moment(it, zone) / 1000 } ?: 0,
            isLoading = false,
        )
        ruled = if (governing != null && master != null) form(_uiState.value) to drafted(master, occurrence, zone, given) else null
        settled()
    }

    // ---- the form ----

    fun title(value: String) = edit { copy(title = value, untitled = untitled && value.isBlank()) }

    fun calendar(value: String) = edit { copy(calendar = value) }

    fun location(value: String) = edit { copy(location = value) }

    fun colour(value: String) = edit { copy(colour = value) }

    fun url(value: String) = edit { copy(url = value) }

    fun tentative(value: Boolean) = edit { copy(tentative = value) }

    fun description(value: String) = edit { copy(description = value) }

    /** Sets the reminder at [index] to [minutes] before the start. */
    fun reminder(index: Int, minutes: Int) =
        edit { copy(reminders = reminders.mapIndexed { at, each -> if (at == index) minutes else each }) }

    fun addReminder() = edit { copy(reminders = reminders + nextReminder(reminders)) }

    fun removeReminder(index: Int) = edit { copy(reminders = reminders.filterIndexed { at, _ -> at != index }) }

    fun repeat(frequency: Frequency) = edit { repeated(this, frequency) }

    fun custom() = edit { customised(this) }

    fun recurrence(value: Recurrence) = edit { recurred(this, value, this@EventEditViewModel.zone) }

    fun allday(value: Boolean) = edit {
        val model = this@EventEditViewModel
        toggled(this, value, model.zone, model.preferences.hours, model.preferences.duration)
    }

    /** The start as picked, [value] on its clock ([started]). */
    fun start(value: LocalDateTime) = edit { started(this, value, this@EventEditViewModel.zone) }

    /**
     * The end as picked, even before the start: the End field then says so
     * and Save waits, as the web editor does, rather than moving it
     * ([finished]).
     */
    fun finish(value: LocalDateTime) = edit { finished(this, value, this@EventEditViewModel.zone) }

    /** The zones the ends read in ([zoned]). */
    fun zone(value: Zone) = edit { zoned(this, value, this@EventEditViewModel.zone) }

    private inline fun edit(change: EditorUiState.() -> EditorUiState) {
        _uiState.value = _uiState.value.change().copy(error = null)
        later()
    }

    /**
     * A one-time event saves once typing rests. A series waits for its field
     * or the screen to be left, since each of its saves asks which
     * occurrences it is for; a new event waits for Create.
     */
    private fun later() {
        val state = _uiState.value
        if (state.event == null || state.recurring) return
        pause?.cancel()
        pause = viewModelScope.launch {
            delay(PAUSE)
            save()
        }
    }

    /** Marks the form now showing as the one the editor opened. */
    private fun settled() {
        val state = _uiState.value
        _uiState.value = state.copy(opened = form(state) to state.calendar)
    }

    /** Whether the form or calendar differs from the one the editor opened. */
    fun dirty(state: EditorUiState): Boolean = dirty(state, zone)

    // ---- saving ----

    /**
     * Saves what the form holds, as leaving a field or a pause in typing
     * asks: an edit saves as it goes, as the web's side panel does. A series
     * asks first which occurrences the change is for. A change that cannot
     * be saved, no title or an end before the start, waits; leaving with one
     * asks before it is dropped. [closing] is the save leaving makes, after
     * which the screen goes. Once a save was refused nothing is written until
     * Reload, so leaving asks before what was typed is dropped, or goes at
     * once when nothing was.
     */
    fun save(closing: Boolean = false) {
        pause?.cancel()
        val state = _uiState.value
        if (state.event == null || state.prompt != null) return
        if (refused) {
            if (closing) _uiState.value = if (dirty(state)) state.copy(discarding = true) else state.copy(left = true)
            return
        }
        if (!dirty(state)) {
            if (closing) after(closing = true)
            return
        }
        if (state.title.isBlank() || !state.ordered) {
            _uiState.value = state.copy(
                untitled = state.title.isBlank(),
                asked = if (state.title.isBlank() && !closing) state.asked + 1 else state.asked,
                discarding = closing,
            )
            return
        }
        if (state.recurring && state.occurrence > 0) {
            _uiState.value = state.copy(prompt = Prompt.SAVE, closing = closing)
            return
        }
        commit(Scope.ALL, closing)
    }

    /** Leaving the editor: whatever is pending saves first. */
    fun leave() = save(closing = true)

    /** A change that cannot be saved is dropped, and the screen goes. */
    fun discard() {
        _uiState.value = _uiState.value.copy(discarding = false, left = true)
    }

    fun keep() {
        _uiState.value = _uiState.value.copy(discarding = false)
    }

    /** Leaving once the save it waited on has landed. */
    private fun after(closing: Boolean) {
        if (closing) _uiState.value = _uiState.value.copy(left = true)
    }

    /**
     * Makes the new event, a copy as any other, as Create asks; the screen
     * then goes back to the calendar, which says so.
     */
    fun create() {
        val state = _uiState.value
        if (state.event != null || state.isSaving) return
        if (state.title.isBlank()) {
            _uiState.value = state.copy(untitled = true, asked = state.asked + 1)
            return
        }
        if (!state.ordered) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSaving = true, error = null)
            try {
                val made = repository.createEvent(state.calendar, components(form(state), emptyList(), Scope.ALL))
                VisibilityStore.reveal(context, made.calendar)
                remember(state)
                _uiState.value = _uiState.value.copy(isSaving = false, created = true)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isSaving = false, error = e.toMochiError())
            }
        }
    }

    fun scope(scope: Scope) {
        val prompt = _uiState.value.prompt
        val closing = _uiState.value.closing
        _uiState.value = _uiState.value.copy(prompt = null, closing = false)
        when (prompt) {
            Prompt.SAVE -> commit(scope, closing)
            Prompt.DELETE -> erase(scope)
            Prompt.COPY -> clone(scope)
            null -> Unit
        }
    }

    fun dismiss() {
        _uiState.value = _uiState.value.copy(prompt = null, closing = false, confirming = false)
    }

    /** The conflict has been said. */
    fun told() {
        _uiState.value = _uiState.value.copy(changed = false)
    }

    /** The refusal of a move the series' repeat cannot carry has been said. */
    fun warned() {
        _uiState.value = _uiState.value.copy(immovable = false)
    }

    /**
     * Asks for a copy of the open event. A recurring one asks first whether
     * the copy is of the one occurrence or the whole series.
     */
    fun copy() {
        val state = _uiState.value
        if (state.event == null) return
        if (state.recurring && state.occurrence > 0) {
            _uiState.value = state.copy(prompt = Prompt.COPY)
        } else {
            clone(Scope.ALL)
        }
    }

    /**
     * Opens the copy asked for as a new event in this editor, which Create
     * makes, as the web's side panel does: [Scope.ONE] without its repeat,
     * the whole series moved back to its own start. A change not yet saved
     * goes into the copy rather than being dropped, and leaving asks before
     * it is lost. It lands in the event's calendar when that can be written
     * to. A save under way finishes first.
     */
    private fun clone(scope: Scope) {
        pause?.cancel()
        viewModelScope.launch {
            writing.withLock {
                val state = _uiState.value
                val plain = carried?.components?.let { copied(it, state.occurrence, scope, zone, given) }
                val edited = dirty(state)
                // A copy of a series moved so its repeat cannot follow is
                // refused, as a save of it would be, and none opens.
                val form = try {
                    (if (edited) duplicate(whole(state, scope), scope, carried?.components.orEmpty(), zone, given) else plain) ?: return@withLock
                } catch (_: Immovable) {
                    _uiState.value = _uiState.value.copy(immovable = true)
                    return@withLock
                }
                val calendar = state.calendars.firstOrNull { it.id == state.calendar }?.id
                    ?: state.calendars.firstOrNull()?.id.orEmpty()
                open(form, state.calendars, calendar, plain?.takeIf { edited }?.let { it to calendar })
            }
        }
    }

    fun confirm() {
        val state = _uiState.value
        if (state.event == null) return
        if (state.recurring && state.occurrence > 0) {
            _uiState.value = state.copy(prompt = Prompt.DELETE, confirming = false)
        } else {
            _uiState.value = state.copy(confirming = true)
        }
    }

    fun delete() {
        _uiState.value = _uiState.value.copy(confirming = false)
        erase(Scope.ALL)
    }

    private fun commit(scope: Scope, closing: Boolean = false) {
        pause?.cancel()
        viewModelScope.launch {
            writing.withLock {
                val state = _uiState.value
                // A save queued behind one that was refused writes nothing over the change.
                if (refused) {
                    if (closing) _uiState.value = if (dirty(state)) state.copy(discarding = true) else state.copy(left = true)
                    return@withLock
                }
                if (!dirty(state)) {
                    after(closing)
                    return@withLock
                }
                _uiState.value = state.copy(isSaving = true, error = null)
                try {
                    val saved = write(state, scope, state.etag)
                    VisibilityStore.reveal(context, saved.calendar)
                    if (saved.id != state.event) {
                        // The series from this occurrence on, or the occurrence
                        // moved to another calendar, is an event of its own now.
                        _uiState.value = _uiState.value.copy(
                            isSaving = false,
                            left = closing,
                            follow = if (closing) null else Follow(saved.id, listed(state, zone)),
                        )
                        return@withLock
                    }
                    val before = carried
                    // The form as the save wrote it, from an override for
                    // this and future occurrences that governs the
                    // occurrence where it was one ([whole]).
                    val governed = ruling(state, scope)
                    val sent = whole(state, scope)
                    carried = saved
                    // The rule as the save left it, whose weekdays, and week
                    // start, a moved start may have moved ([components]),
                    // where it is not the one the form held, custom settings
                    // included. The series' start, and whether it repeats,
                    // as it is read again ([fill]): a series saved not to
                    // repeat is the one event at its own start, which the
                    // save moved the form onto ([landing]), and the form of
                    // one goes on at the occurrence it was opened on where
                    // the save put that elsewhere ([placing]).
                    val master = saved.master()
                    val rule = master?.value("RRULE")?.takeIf { it.isNotBlank() && it != state.recurrence.rule }
                    val first = master?.property("DTSTART")?.takeIf { !CalendarsMapping.date(it) }?.let { CalendarsMapping.moment(it, zone) / 1000 } ?: 0L
                    val repeat = master?.let { own -> rule?.let { recurrence(it, written(own, zone).start, first) } }
                    val series = master?.property("DTSTART")?.let { CalendarsMapping.moment(it, zone) / 1000 }
                    val recurring = master?.property("RRULE") != null || master?.property("RDATE") != null
                    val old = before?.master()
                    val slot = if (old != null && master != null && recurring) placing(sent, old, master, zone, given) else null
                    // One an override for this and future occurrences
                    // governed is governed still: the save moved that
                    // override with the series, so the form goes on where
                    // the listing draws the occurrence, as far from the
                    // series' place as before, and the next save is made
                    // from that override again, as opening it would make it.
                    // The occurrence of the written series it is: where the
                    // save put it ([placing]), else as far on as the series'
                    // form moved it ([whole]).
                    val place = if (governed != null && recurring) slot?.occurrence ?: sent.start else null
                    val ruler = place?.let { governor(saved.components, it, zone) }
                    val landed = when {
                        !state.recurring || scope == Scope.ONE -> null
                        !recurring -> landing(sent, old, zone, given)
                        governed != null && place != null && ruler != null -> {
                            val at = place + (governed.first.start - governed.second.start)
                            (slot ?: sent).copy(start = at, finish = at + (state.finish - state.start), reading = Reading(), occurrence = place)
                        }
                        else -> slot
                    }
                    if (governed != null) {
                        ruled = if (ruler != null && landed != null && master != null) {
                            governing(ruler, master, landed.occurrence, landed.start, zone) to drafted(master, landed.occurrence, zone)
                        } else {
                            null
                        }
                    }
                    _uiState.value = written(_uiState.value, state, scope, saved.etag, zone, repeat, series, recurring, landed).copy(isSaving = false)
                    after(closing)
                } catch (_: EventChangedException) {
                    // The server's copy moved on since it was read: writing the
                    // form over it would undo that change, so the save is refused
                    // and Reload reads it again, as the web editor does. The
                    // save leaving made asks before the change is dropped.
                    refused = true
                    _uiState.value = _uiState.value.copy(isSaving = false, changed = true, discarding = closing)
                } catch (_: Immovable) {
                    // The series' repeat cannot carry the move: nothing is
                    // written, and the editor stays open on the form as typed;
                    // the save leaving made asks before the change is dropped.
                    _uiState.value = _uiState.value.copy(isSaving = false, immovable = true, discarding = closing)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.value = _uiState.value.copy(isSaving = false, error = e.toMochiError())
                }
            }
        }
    }

    /**
     * Sends the form. This occurrence and the ones after it become a series
     * of their own, starting where this one now falls, in one call that cuts
     * the old series before it; the first occurrence has nothing before it,
     * so that is the whole series.
     */
    private suspend fun write(state: EditorUiState, scope: Scope, etag: String): Event {
        if (state.event == null) return repository.createEvent(state.calendar, components(state, scope))
        // One occurrence taken to another calendar leaves the series behind
        // and becomes an event of its own there.
        val home = carried?.calendar
        if (scope == Scope.ONE && state.recurring && state.occurrence > 0 && home != null && state.calendar != home) {
            return moveOccurrence(
                create = { repository.createEvent(state.calendar, single(form(state), carried?.components.orEmpty(), zone)) },
                exclude = { repository.excludeOccurrence(state.event, state.occurrence, user = zone, given = given) },
                delete = { created -> repository.deleteEvent(created.id, created.etag) },
            )
        }
        if (scope == Scope.FOLLOWING && state.recurring) {
            // Opened where an override for this and future occurrences drew
            // the occurrence, while no override of its own names it.
            val listed = ruled?.first?.start?.takeIf { carried?.overrides()?.none { matches(it, state.occurrence, zone) } == true }
            val halves = split(carried?.components.orEmpty(), form(state), state.occurrence, zone, given, listed)
            if (halves != null) {
                val (before, after) = halves
                return repository.splitEvent(state.event, etag, state.moment, before, after, state.calendar).second
            }
        }
        return repository.updateEvent(state.event, etag, state.calendar, components(state, scope))
    }

    private fun erase(scope: Scope) {
        val state = _uiState.value
        val event = state.event ?: return
        // What Undo puts back, as the web's delete does: the event as it was
        // read, recreated whole, or written back over its series when only
        // an occurrence, or the ones from it on, went.
        val stored = carried
        val whole: suspend () -> Unit = { stored?.let { repository.createEvent(it.calendar, it.components) } }
        val series: (Event) -> (suspend () -> Unit) = { changed ->
            { stored?.let { repository.updateEvent(changed.id, changed.etag, null, it.components) } }
        }
        viewModelScope.launch {
            _uiState.value = state.copy(isDeleting = true, error = null)
            try {
                // Every path writes over the event as it was read, so one
                // that changed elsewhere since is refused rather than deleted.
                val back: suspend () -> Unit = when (scope) {
                    Scope.ALL -> {
                        repository.deleteEvent(event, state.etag)
                        whole
                    }
                    Scope.FOLLOWING -> repository.truncateEvent(event, state.occurrence, stored, zone, given)?.let { series(it) } ?: whole
                    Scope.ONE -> series(repository.excludeOccurrence(event, state.occurrence, stored, zone, given))
                }
                if (stored != null) repository.deleted(back)
                _uiState.value = _uiState.value.copy(isDeleting = false, deleted = true)
            } catch (_: EventChangedException) {
                _uiState.value = _uiState.value.copy(isDeleting = false, changed = true)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isDeleting = false, error = e.toMochiError())
            }
        }
    }

    // ---- the component tree ----

    /** The tree to send, built from the form over what the server holds. */
    fun components(state: EditorUiState, scope: Scope): List<EventComponent> =
        components(whole(state, scope), carried?.components.orEmpty(), scope, zone, given)

    /**
     * The form a save to [scope] writes: the form as it stands, but for the
     * whole series from an occurrence an override for this and future
     * occurrences governs, while no override of its own names it, which goes
     * as the change made to it ([rebased]).
     */
    private fun whole(state: EditorUiState, scope: Scope): EventForm {
        val form = form(state)
        val (opened, beneath) = ruling(state, scope) ?: return form
        return rebased(form, opened, beneath)
    }

    /** [ruled], where a save to [scope] goes onto the series from it ([whole]). */
    private fun ruling(state: EditorUiState, scope: Scope): Pair<EventForm, EventForm>? {
        if (scope != Scope.ALL || carried?.overrides()?.any { matches(it, state.occurrence, zone) } != false) return null
        return ruled
    }

    /** The editor's fields, as the tree builder wants them. */
    private fun form(state: EditorUiState) = form(state, zone)

    /**
     * Where a new event opened with no time at all starts: today's next whole
     * hour, or tomorrow's working [hours] once today has none left.
     */
    private fun opening(hours: Hours): Long =
        starting(java.time.ZonedDateTime.now(runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.systemDefault())), hours)

    /** The day [moment] falls on in the user's zone, at its UTC midnight, which is how an all-day form holds a day. */
    private fun day(moment: Long): Long =
        Instant.ofEpochSecond(moment)
            .atZone(runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.systemDefault()))
            .toLocalDate()
            .atStartOfDay(ZoneOffset.UTC)
            .toEpochSecond()
}

/**
 * Where a new event opened with no time at all starts at [now], the user's
 * own clock: today's next whole hour, or tomorrow's working [hours] once
 * today has none left, placed where the server places it when the clocks
 * skip or read that hour twice ([CalendarsMapping.placed]).
 */
internal fun starting(now: java.time.ZonedDateTime, hours: Hours): Long =
    CalendarsMapping.placed(defaultStart(now.toLocalDate(), now.toLocalDate(), now.toLocalTime(), hours), now.zone)

/**
 * Where the server lists the occurrence [state]'s form starts at: an all-day
 * one at the [user]'s own midnight, placed as the server places it when the
 * clocks skip or read it twice. 0 for an event that does not repeat.
 */
internal fun listed(state: EditorUiState, user: String): Long {
    if (state.recurrence.frequency == Frequency.NEVER) return 0
    if (!state.allday) return state.start
    val id = runCatching { ZoneId.of(user) }.getOrDefault(ZoneId.systemDefault())
    return CalendarsMapping.placed(Instant.ofEpochSecond(state.start).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(), id)
}

/** The component's `VALARM`s. */
fun alarms(component: EventComponent): List<EventComponent> =
    component.components.filter { it.name.equals("VALARM", ignoreCase = true) }

/**
 * The minutes before the start an alarm fires, when the reminder setting can
 * say it: a duration relative to the start, at or before it. An alarm relative
 * to the end, after the start or at a fixed time is null; the editor leaves it
 * as it is.
 */
fun alarmMinutes(alarm: EventComponent): Int? {
    val trigger = alarm.property("TRIGGER") ?: return null
    if (trigger.parameter("RELATED").equals("END", ignoreCase = true)) return null
    if (trigger.parameter("VALUE").equals("DATE-TIME", ignoreCase = true)) return null
    val value = trigger.value.trim()
    if (!value.startsWith("-P") && !value.startsWith("P")) return null
    return minutes(value).takeIf { it >= 0 }
}

/** A `TRIGGER` as minutes before the start, -1 when it says something else. */
fun minutes(trigger: String): Int {
    val value = trigger.trim()
    if (!value.startsWith("-P") && !value.startsWith("P")) return -1
    val seconds = CalendarsMapping.seconds(value.removePrefix("-"))
    if (seconds < 0) return -1
    return if (value.startsWith("-")) (seconds / 60).toInt() else -(seconds / 60).toInt()
}

/**
 * The editor's fields, as the tree builder wants them; a blank zone is the
 * [user]'s. Each timed end carries the reading it shows ([normal]).
 */
internal fun form(state: EditorUiState, user: String) = normal(EventForm(
    title = state.title,
    start = state.start,
    finish = state.finish,
    allday = state.allday,
    zone = Zone(state.zone.start.ifBlank { user }, state.zone.finish.ifBlank { user }),
    reading = state.reading,
    location = state.location,
    colour = state.colour,
    url = state.url,
    tentative = state.tentative,
    description = state.description,
    original = state.original,
    recurrence = state.recurrence,
    reminders = state.reminders,
    occurrence = state.occurrence,
    series = state.series,
    floating = state.floating,
))

/**
 * Whether the form or calendar differs from the one the editor opened, so
 * leaving would drop something; an edit undone by hand is no change, and
 * neither is a reading the form shows alike ([normal]).
 */
internal fun dirty(state: EditorUiState, user: String): Boolean =
    state.opened != null && (form(state, user) to state.calendar) != state.opened.let { (form, calendar) -> normal(form) to calendar }

/**
 * The state once [saved], the form it wrote, has landed under [etag]: that
 * form is what the next change is measured against, while what was typed
 * since stays. A save of the whole series that moved its start moves the
 * occurrence open with it; a save of this occurrence alone leaves it the
 * occurrence its series put there, which its override goes on naming
 * wherever it now starts. [recurrence] is the repeat as the save wrote it
 * where that is not the one the form held, as when the series' start moved
 * to another weekday and its rule's weekdays moved with it: the form takes
 * it, unless its repeat was changed meanwhile, so the next save does not
 * write the old weekdays back. [series] is the series' start as the save
 * wrote it, which a move across a clock change puts where no move by
 * seconds does, and [recurring] whether the event repeats once saved, as
 * reading it again would give it: one the save made a series is open on its
 * first occurrence, its start, and one that no longer repeats on no
 * occurrence. [landed] is the form where the save put it elsewhere than the
 * form had it: the one event a series saved not to repeat became, or the
 * occurrence it was opened on where the save moved that otherwise, which it
 * is then open on. The form takes its times unless they were changed
 * meanwhile.
 */
internal fun written(
    current: EditorUiState,
    saved: EditorUiState,
    scope: Scope,
    etag: String,
    user: String,
    recurrence: Recurrence? = null,
    series: Long? = null,
    recurring: Boolean = saved.recurring,
    landed: EventForm? = null,
): EditorUiState {
    val moved = saved.start - (saved.opened?.first?.start ?: saved.start)
    val shifted = when {
        !saved.recurring || saved.occurrence == 0L || scope == Scope.ONE -> current
        // The occurrence the form is open on is the series' at the form's
        // saved start, where the save put it ([landing]), not the one it was
        // opened on moved by the edit: opened on an override's moved
        // occurrence, that is the slot it replaced, which the series no
        // longer has, and the next save of the series moved it again.
        else -> current.copy(
            occurrence = saved.start,
            moment = listing(saved.start, saved.allday, user),
            series = saved.series + moved,
        )
    }.let { state ->
        // An event the save made repeat is open on its first occurrence, its
        // start, as the listing gives it, so a later save asks which it is
        // for and Reload opens it there.
        val first = series?.takeIf { recurring && !saved.recurring }
        val open = recurring && saved.recurring
        // As the listing gives the occurrence the form is open on once landed.
        val onto = landed?.occurrence?.takeIf { open && it > 0 }
        state.copy(
            series = series ?: state.series,
            recurring = recurring,
            occurrence = first ?: onto ?: if (open) state.occurrence else 0,
            moment = (first ?: onto)?.let { listing(it, saved.allday, user) } ?: if (open) state.moment else 0,
        )
    }
    val times = { state: EditorUiState -> landed?.let { state.copy(start = it.start, finish = it.finish, reading = it.reading) } ?: state }
    val untouched = current.start == saved.start && current.finish == saved.finish && current.reading == saved.reading
    val placed = if (untouched) times(shifted) else shifted
    // What the next change is measured against names the occurrence and
    // series the form now does, at the times the save gave it.
    val wrote = times(recurrence?.let { saved.copy(recurrence = it) } ?: saved).copy(occurrence = placed.occurrence, series = placed.series)
    val kept = if (recurrence != null && current.recurrence == saved.recurrence) placed.copy(recurrence = recurrence) else placed
    return kept.copy(etag = etag, opened = form(wrote, user) to saved.calendar)
}

/** The instant a listing gives the occurrence the tree names at [occurrence]: an all-day one's date at the [user]'s midnight ([named]). */
private fun listing(occurrence: Long, allday: Boolean, user: String): Long {
    if (!allday) return occurrence
    val day = Instant.ofEpochSecond(occurrence).atZone(ZoneOffset.UTC).toLocalDate()
    return CalendarsMapping.placed(day.atStartOfDay(), runCatching { ZoneId.of(user) }.getOrDefault(ZoneOffset.UTC))
}

/**
 * One of the plain repeat choices, which says everything: nothing of a custom
 * rule stays behind it, as the web editor resets to an empty repeat.
 */
internal fun repeated(state: EditorUiState, frequency: Frequency): EditorUiState =
    state.copy(custom = false, recurrence = Recurrence(frequency))

/**
 * The Custom choice: the settings open on the rule as it is, a weekly one for
 * an event that did not repeat, and a rule they could not express is replaced
 * by what they show.
 */
internal fun customised(state: EditorUiState): EditorUiState {
    val recurrence = state.recurrence
    val frequency = if (recurrence.frequency == Frequency.NEVER) Frequency.WEEKLY else recurrence.frequency
    return state.copy(custom = true, recurrence = recurrence.copy(frequency = frequency, rule = null, expressible = true))
}

/**
 * A change in the custom settings, which then say the rule. An end on a day
 * starts four weeks after the event does, on the day it starts in its own
 * zone, a blank one the [user]'s.
 */
internal fun recurred(state: EditorUiState, value: Recurrence, user: String): EditorUiState {
    val until = if (value.ending == Ending.UNTIL && value.until == null) {
        Instant.ofEpochSecond(state.start)
            .atZone(shownIn(state.allday, state.zone.start.ifBlank { user }))
            .toLocalDate()
            .plusDays(28)
    } else {
        value.until
    }
    return state.copy(recurrence = value.copy(until = until, rule = null, expressible = true))
}

/**
 * All day on holds each end's day, the last day included, and keeps the times
 * aside; off puts the times back on whatever days the ends now have, as the
 * web editor keeps its dates and times apart. An event that opened all day
 * comes back at the times [beneath] its first day, from the working [hours]
 * and the default [duration] at [now], the [user]'s own clock, as the web's
 * does. A blank zone is the [user]'s.
 */
internal fun toggled(
    state: EditorUiState,
    value: Boolean,
    user: String,
    hours: Hours = Hours(),
    duration: Int = 60,
    now: LocalDateTime = LocalDateTime.now(shownIn(false, user)),
): EditorUiState {
    if (value == state.allday) return state
    val begins = shownIn(false, state.zone.start.ifBlank { user })
    val ends = shownIn(false, state.zone.finish.ifBlank { state.zone.start.ifBlank { user } })
    if (value) {
        // Each end as its clock reads, a time the clocks skip as typed.
        val first = reading(state.start, state.reading.start, begins)
        val last = reading(state.finish, state.reading.finish, ends)
        return state.copy(
            allday = true,
            start = first.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
            finish = last.toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
            reading = Reading(),
            clock = (first.hour * 60 + first.minute) to (last.hour * 60 + last.minute),
        )
    }
    val first = Instant.ofEpochSecond(state.start).atZone(ZoneOffset.UTC).toLocalDate()
    val last = Instant.ofEpochSecond(state.finish).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)
    val (from, to) = state.clock ?: beneath(first, now.toLocalDate(), now.toLocalTime(), hours, duration)
    // Each time is written as it reads and placed where the server places
    // it, which for one the clocks skip or read twice that day is not the
    // platform's placing.
    val opens = first.atTime(from / 60, from % 60)
    val closes = last.atTime(to / 60, to % 60)
    return state.copy(
        allday = false,
        start = CalendarsMapping.placed(opens, begins),
        finish = CalendarsMapping.placed(closes, ends),
        reading = Reading(opens, closes),
        clock = null,
    )
}

/**
 * The clock reading of a timed end at [instant] in [zone]: its own [typed]
 * reading while that is still the end's ([live]), so a time the clocks skip
 * reads as typed, else its instant's.
 */
private fun reading(instant: Long, typed: LocalDateTime?, zone: ZoneId): LocalDateTime =
    typed?.takeIf { CalendarsMapping.placed(it, zone) == instant }
        ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(instant), zone)

/**
 * The state once the start is picked as [value], on its clock: for an
 * all-day event a day, held at its UTC midnight, the last day moving with
 * it; for a timed one a reading in the start's zone, a blank one the
 * [user]'s, written as it reads and placed where the server places it
 * ([CalendarsMapping.placed]), the end following it by the event's length
 * in elapsed time, as the web editor moves it: across a clock change the
 * end reads otherwise than the clock would move it, and it may land the
 * second time a reading the clocks read twice comes round, an hour from
 * London's first 01:30 on 27 October 2024 ending at its second, where it
 * is held ([CalendarsMapping.held]). The reading the start already shows
 * leaves it where it is, which may be such a second time.
 */
internal fun started(state: EditorUiState, value: LocalDateTime, user: String): EditorUiState {
    if (state.allday) {
        val day = value.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        return state.copy(start = day, finish = day + (state.finish - state.start))
    }
    val begins = shownIn(false, state.zone.start.ifBlank { user })
    val ends = shownIn(false, state.zone.finish.ifBlank { state.zone.start.ifBlank { user } })
    if (value == reading(state.start, state.reading.start, begins)) return state
    val start = CalendarsMapping.placed(value, begins)
    val finish = start + (state.finish - state.start)
    return state.copy(
        start = start,
        finish = finish,
        reading = Reading(value, LocalDateTime.ofInstant(Instant.ofEpochSecond(finish), ends)),
    )
}

/**
 * The state once the end is picked as [value], on its clock, as [started]
 * takes a start: a timed end is written as it reads and placed where the
 * server places it; an all-day end is the day after the last, at its UTC
 * midnight. The reading the end already shows leaves it where it is, which
 * may be the second time a reading the clocks read twice comes round: an
 * hour from London's first 01:30 on 27 October 2024 ends at its second.
 */
internal fun finished(state: EditorUiState, value: LocalDateTime, user: String): EditorUiState {
    if (state.allday) return state.copy(finish = value.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond())
    val ends = shownIn(false, state.zone.finish.ifBlank { state.zone.start.ifBlank { user } })
    if (value == reading(state.finish, state.reading.finish, ends)) return state
    return state.copy(finish = CalendarsMapping.placed(value, ends), reading = state.reading.copy(finish = value))
}

/**
 * The state once the ends' zones are [value]. A time typed is in its own
 * zone, so a start whose zone changes keeps its clock reading, a time the
 * clocks skip included, and its instant moves to where the server places
 * that reading in the new zone; one whose zone stays is left where it was,
 * which may be the second time a reading comes round ([CalendarsMapping.held]).
 * An event in one zone, before and after, keeps its length in elapsed time,
 * its end following the start, which may land it such a second time. An
 * event whose ends are in two zones keeps each end's reading in its own, an
 * end whose zone stays where it was; an end that then falls before the start
 * moves on by whole days until it follows, which is where an eastbound
 * arrival lands anyway. A blank zone is the [user]'s.
 */
internal fun zoned(state: EditorUiState, value: Zone, user: String): EditorUiState {
    // An all-day event's days are dates, held at their UTC midnights.
    if (state.allday) return state.copy(zone = value)
    val starting = shownIn(false, state.zone.start.ifBlank { user })
    val finishing = shownIn(false, state.zone.finish.ifBlank { state.zone.start.ifBlank { user } })
    val opens = reading(state.start, state.reading.start, starting)
    val beginning = shownIn(false, value.start.ifBlank { user })
    val begins = if (Zones.same(starting.id, beginning.id)) state.start else CalendarsMapping.placed(opens, beginning)
    val finishes = shownIn(false, value.finish.ifBlank { value.start.ifBlank { user } })
    if (Zones.same(starting.id, finishing.id) && Zones.same(beginning.id, finishes.id)) {
        val finish = begins + (state.finish - state.start)
        return state.copy(
            zone = value,
            start = begins,
            finish = finish,
            reading = Reading(opens, LocalDateTime.ofInstant(Instant.ofEpochSecond(finish), finishes)),
        )
    }
    val closes = reading(state.finish, state.reading.finish, finishing)
    val ends = if (Zones.same(finishing.id, finishes.id)) state.finish else CalendarsMapping.placed(closes, finishes)
    // Whole days on, by the clock, until the end follows the start.
    val days = (following(begins, ends) - ends) / 86_400
    if (days == 0L) return state.copy(zone = value, start = begins, finish = ends, reading = Reading(opens, closes))
    val later = closes.plusDays(days)
    return state.copy(
        zone = value,
        start = begins,
        finish = CalendarsMapping.placed(later, finishes),
        reading = Reading(opens, later),
    )
}
