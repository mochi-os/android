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
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.Zones
import org.mochios.android.util.catching
import org.mochios.calendars.api.SaveRequest
import org.mochios.calendars.model.Calendar
import org.mochios.calendars.model.Carried
import org.mochios.calendars.model.Event
import org.mochios.calendars.model.EventDraft
import org.mochios.calendars.model.Governing
import org.mochios.calendars.model.Hours
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.OpenResponse
import org.mochios.calendars.model.Preferences
import org.mochios.calendars.model.Zone
import org.mochios.calendars.di.Viewer
import org.mochios.calendars.model.defaultCalendar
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
import java.time.temporal.ChronoUnit
import javax.inject.Inject

/**
 * The event editor. [event] is null for a new event, a copy of another
 * included, which Create makes: [copying] says the form was filled from an
 * original, whose title opens selected to be typed over. [occurrence] is the
 * occurrence the user opened as the listing gives it, the one an override
 * replaces for an override, which a save or delete of part of a series is
 * made from, negative before 1970; 0 for a new event, one that does not
 * repeat, or a series opened on no occurrence. [zone] is the zone each end is
 * typed in, the user's own for a new event. The server reads the event into
 * the form and writes it from it, as an [EventDraft]; the editor only fills
 * the form.
 */
data class EditorUiState(
    val event: String? = null,
    val copying: Boolean = false,
    val occurrence: Long = 0,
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
     * Each timed end as its clock reads, as typed or as the server gave it,
     * which the form shows and sends while it is still the end's own
     * ([live]): a time the clocks skip has no instant that reads it.
     */
    val reading: Reading = Reading(),
    /** The end's day where the editor moved it on by itself; null while the day is the user's own. */
    val pushed: Pushed? = null,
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
    /** Each reminder as the event holds it ([EventForm.held]). */
    val held: List<Double> = emptyList(),
    /**
     * The times of day the ends had, minutes past midnight, while All day is
     * on: turning it off again puts them back. Null for an event that opened
     * all day with no times of its own, which comes back from midnight to the
     * last minute of its day.
     */
    val clock: Pair<Int, Int>? = null,
    /** What the server said of a monthly or yearly series' move, sent back as it is ([EventDraft.carried]). */
    val carried: Carried? = null,
    val etag: String = "",
    val recurring: Boolean = false,
    val prompt: Prompt? = null,
    /** The save the prompt asks about is the one leaving makes: the screen goes once it lands. */
    val closing: Boolean = false,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    /** The save under way, or the last one, leaves this form: see [locked]. */
    val departing: Boolean = false,
    val isDeleting: Boolean = false,
    val confirming: Boolean = false,
    val error: MochiError? = null,
    /** The event, or what the form needs, failed to load: no form is shown, only this and Retry. */
    val failure: MochiError? = null,
    /** A save or delete was refused because the event changed elsewhere; Reload reads it again. */
    val changed: Boolean = false,
    /**
     * The form as the editor opened it, or as the last save left it, which
     * an edit is measured against: leaving with anything different asks
     * first. Its calendar is the one the form was in.
     */
    val base: EventDraft? = null,
    val deleted: Boolean = false,
    /** An event the screen goes on as: the one a save left the occurrence in. */
    val follow: Follow? = null,
    /** A new event was made: the screen goes back to the calendar, which says so. */
    val created: Boolean = false,
    /** Leaving saved what was pending, so the screen can go. */
    val left: Boolean = false,
    /** Leaving with a change that cannot be saved, no title or an end before the start: ask before it is dropped. */
    val discarding: Boolean = false,
) {
    val writable: Boolean get() = calendars.firstOrNull { it.id == calendar }?.readonly != true

    /**
     * Whether the form takes nothing more: the save under way makes the new
     * event, goes on as another one or closes the editor, so what was typed
     * meanwhile would be lost. Any other save leaves the form open, since a
     * field disabled as it is typed in loses the focus and the keyboard.
     */
    val locked: Boolean get() = isSaving && departing

    /** An event in one of the user's own calendars, which Share offers: calendars are private. */
    val shareable: Boolean get() = event != null && calendars.firstOrNull { it.id == calendar }?.kind == Calendar.KIND_OWN

    /**
     * Whether the end follows the start as instants, which Save waits for.
     * A timed event may end as it starts; an all-day one holds the day after
     * its last, so its last day may be its first but no earlier.
     */
    val ordered: Boolean get() = if (allday) finish > start else finish >= start
}

/**
 * An event to go on as: [event] at the occurrence the listing gives at
 * [start], the occurrence of its series it is being [occurrence], and
 * [override] the override for this and future occurrences governing it
 * there, where one does.
 */
data class Follow(val event: String, val start: Long, val occurrence: Long = start, val override: Long? = null)

/** How long typing in a one-time event rests before it is saved. */
private const val PAUSE = 1_000L

/** The label the server refuses a move with that the series' repeat cannot carry. */
private const val UNMOVABLE = "errors.event_unmovable"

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

    /** The event as the server last gave it, whose tree undoing a delete writes back. */
    private var stored: Event? = null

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
     * What the listing gives the occurrence opened, the reading its zone
     * skips or an all-day one's date ([Instance.reading], [Instance.date]),
     * which names it to the server; null for none. Gone once a save moves
     * the occurrence, which the listing then gives afresh.
     */
    private var given: String? = handle.get<String>("given")?.takeIf { it.isNotBlank() }

    /**
     * Where the listing gives the occurrence opened, its own start, which a
     * save that moves it changes ([Follow]).
     */
    private var listed: Long = handle.get<String>("listed")?.toLongOrNull() ?: 0

    /**
     * The override for this and future occurrences that governs the
     * occurrence opened ([Instance.governor]), which the server opens and
     * writes it from; null for none.
     */
    private var governing: Governing? = handle.get<String>("override")?.toLongOrNull()?.let { Governing(it, listed) }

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
            occurrence = occurrence,
        )
        opening = {
            if (source == "occurrence") copy(instance) else load(event, start, allday, instance.finish)
        }
        opening()
    }

    /** Saves, and everything that writes the event, go one at a time. */
    private val writing = Mutex()
    private var pause: Job? = null

    /** The form the save under way, or the last one, is writing. */
    private var sending: EventDraft? = null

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
                fill(open(event, state.occurrence), state.occurrence, state.calendars)
                refused = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** The form [event] opens on at [occurrence], as the server reads it. */
    private suspend fun open(event: String, occurrence: Long): OpenResponse =
        repository.openEvent(event, zone, occurrence.takeIf { it != 0L }, given, governing)

    /**
     * Opens the stored [event], or a new one at [start] when it names none:
     * over [finish] when a span was marked out on the grid, all day across
     * the days from [start] to [finish] when a run of days was picked, and
     * for the default length otherwise.
     */
    private fun load(event: String?, start: Long, allday: Boolean?, finish: Long) {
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
            val occurrence = _uiState.value.occurrence
            try {
                val answer = open(event, occurrence)
                preferring.await()
                fill(answer, occurrence, calendars)
            } catch (e: CancellationException) {
                throw e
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
            val calendar = preferred(calendars, preferences?.calendar.orEmpty())
            open(draft(copied(instance, zone, preferences?.reminder ?: 15), calendar, zone), calendars, calendar)
        }
    }

    /**
     * The editor on a copy's [draft], in [calendar]: a new event, which
     * Create makes. [baseline] is what closing measures edits against when
     * the copy already carries some: the copy as the stored event gives it.
     */
    private fun open(
        draft: EventDraft,
        calendars: List<Calendar>,
        calendar: String,
        baseline: EventDraft? = null,
    ) {
        val state = applied(EditorUiState(copying = true, calendars = calendars, isLoading = false), draft.copy(calendar = calendar))
        _uiState.value = state.copy(custom = !state.recurrence.plain)
        settled()
        if (baseline != null) {
            _uiState.value = _uiState.value.copy(base = draft(applied(_uiState.value, baseline.copy(calendar = calendar)), zone))
        }
    }

    /** The calendars the editor offers, the default first; null once a failure to list them is shown. */
    private suspend fun calendars(): List<Calendar>? = try {
        repository.listCalendars()
            .filterNot { it.readonly }
            .sortedWith(compareByDescending<Calendar> { it.default }.thenBy(NaturalCompare) { it.name })
    } catch (e: CancellationException) {
        throw e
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
        MemoryStore.memory(context, Memory(allday = state.allday, zone = form(state, zone).zone))
    }

    /**
     * The calendar a new event lands in, of [calendars], those it can be
     * written to: the one viewed on its own that the editor was opened from,
     * else the one the preferences name, else the built-in default.
     */
    private fun preferred(calendars: List<Calendar>, preference: String): String =
        calendars.firstOrNull { it.id == chosen }?.id ?: defaultCalendar(calendars, preference)

    /** The form the server opened the event on, at the [occurrence] the listing gives. */
    private fun fill(answer: OpenResponse, occurrence: Long, calendars: List<Calendar>) {
        stored = answer.event
        val opened = EditorUiState(
            event = answer.event.id,
            occurrence = occurrence,
            calendars = calendars,
            etag = answer.event.etag,
            recurring = answer.event.recurring,
            isLoading = false,
        )
        val state = applied(opened, answer.draft.copy(calendar = answer.draft.calendar.ifBlank { answer.event.calendar }))
        _uiState.value = state.copy(custom = !state.recurrence.plain)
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
        _uiState.value = state.copy(base = draft(state, zone))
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
     * once when nothing was. A form that still says what the save under way
     * is writing has nothing more to save, so a series does not ask again.
     */
    fun save(closing: Boolean = false) {
        pause?.cancel()
        val state = _uiState.value
        if (state.event == null || state.prompt != null) return
        if (state.isSaving && !closing && draft(state, zone) == sending) return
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
        if (state.recurring && state.occurrence != 0L) {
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
     * Makes the new event, a copy as any other, as Create asks: the server
     * writes it from the form. The screen then goes back to the calendar,
     * which says so.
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
            _uiState.value = _uiState.value.copy(isSaving = true, departing = true, error = null)
            try {
                val answer = repository.saveEvent(SaveRequest(calendar = state.calendar, draft = draft(state, zone), timezone = zone))
                VisibilityStore.reveal(context, answer.event.calendar.ifBlank { state.calendar })
                remember(state)
                _uiState.value = _uiState.value.copy(isSaving = false, created = true)
            } catch (e: CancellationException) {
                throw e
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

    /**
     * Asks for a copy of the open event. A recurring one asks first whether
     * the copy is of the one occurrence or the whole series.
     */
    fun copy() {
        val state = _uiState.value
        if (state.event == null) return
        if (state.recurring && state.occurrence != 0L) {
            _uiState.value = state.copy(prompt = Prompt.COPY)
        } else {
            clone(Scope.ALL)
        }
    }

    /**
     * Opens the copy asked for as a new event in this editor, which Create
     * makes, as the web's side panel does: the server gives the form it
     * opens on, [Scope.ONE] the occurrence alone without its repeat, any
     * other the whole series, an event that does not repeat the whole of it.
     * A change not yet saved goes into the copy rather than being dropped,
     * and leaving asks before it is lost: the form as it stands, without its
     * repeat for the one occurrence, and for the whole series the series
     * that form would save, which the server works out. It lands in the
     * event's calendar when that can be written to. A save under way
     * finishes first.
     */
    private fun clone(scope: Scope) {
        pause?.cancel()
        viewModelScope.launch {
            writing.withLock {
                val state = _uiState.value
                val event = state.event ?: return@withLock
                val one = scope == Scope.ONE && state.recurring && state.occurrence != 0L
                val occurrence = state.occurrence.takeIf { it != 0L }
                val edited = dirty(state)
                try {
                    // An occurrence an override for this and future
                    // occurrences governs is copied as it shows, from that
                    // override.
                    val plain = repository.openEvent(
                        event,
                        zone,
                        occurrence = occurrence,
                        given = given.takeIf { occurrence != null },
                        governing = governing.takeIf { occurrence != null },
                        copy = if (one) "one" else "all",
                    ).draft
                    val form = draft(state, zone)
                    val copied = when {
                        !edited -> plain
                        !state.recurring -> form
                        one -> lone(form)
                        else -> repository.copyEvent(event, zone, form, occurrence, given.takeIf { occurrence != null }).draft
                    }
                    val calendar = state.calendars.firstOrNull { it.id == state.calendar }?.id
                        ?: state.calendars.firstOrNull()?.id.orEmpty()
                    open(copied, state.calendars, calendar, plain.takeIf { edited })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A copy of a series moved so its repeat cannot follow is
                    // refused, as a save of it would be, and none opens.
                    _uiState.value = _uiState.value.copy(error = e.toMochiError())
                }
            }
        }
    }

    fun confirm() {
        val state = _uiState.value
        if (state.event == null) return
        if (state.recurring && state.occurrence != 0L) {
            _uiState.value = state.copy(prompt = Prompt.DELETE, confirming = false)
        } else {
            _uiState.value = state.copy(confirming = true)
        }
    }

    fun delete() {
        _uiState.value = _uiState.value.copy(confirming = false)
        erase(Scope.ALL)
    }

    /**
     * Saves the form for [scope], as the web editor's write does: the server
     * writes it over the event as read, for one occurrence of a series, it
     * and those after it, or the whole series, and answers where the
     * occurrence went. The series from this occurrence on, or the occurrence
     * moved to another calendar, is an event of its own then, which the
     * editor goes on as. Otherwise the form goes on as the server says, a
     * field typed into meanwhile keeping what was typed, open on the
     * occurrence where the save left it.
     */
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
                val event = state.event ?: return@withLock
                val sent = draft(state, zone)
                sending = sent
                val part = state.recurring && state.occurrence != 0L
                // The series from this occurrence on, or the occurrence alone
                // taken to another calendar, goes on as an event of its own.
                val parting = part &&
                    (scope == Scope.FOLLOWING || (scope == Scope.ONE && state.calendar != state.base?.calendar))
                _uiState.value = state.copy(isSaving = true, departing = closing || parting, error = null)
                try {
                    val answer = repository.saveEvent(
                        SaveRequest(
                            event = event,
                            etag = state.etag,
                            calendar = state.calendar,
                            draft = sent,
                            scope = (if (state.recurring) scope else Scope.ALL).value,
                            occurrence = state.occurrence.takeIf { part },
                            given = given.takeIf { part },
                            governing = governing.takeIf { part },
                            timezone = zone,
                        ),
                    )
                    VisibilityStore.reveal(context, state.calendar)
                    // The series from this occurrence on, or the occurrence
                    // alone taken to another calendar, is an event of its own
                    // now, which the editor goes on as, where the occurrence
                    // starts, as the web's goes on.
                    val own = (answer.following ?: answer.event).takeIf { it.id.isNotEmpty() && it.id != event }
                    if (own != null) {
                        val start = answer.start ?: listed
                        _uiState.value = _uiState.value.copy(
                            isSaving = false,
                            left = closing,
                            follow = if (closing) null else Follow(own.id, start),
                        )
                        return@withLock
                    }
                    stored = answer.event
                    // The form the save goes on as, as the server read what
                    // it wrote; a field typed into meanwhile keeps what was
                    // typed, and what the next change is measured against is
                    // the form as the server left it.
                    val next = answer.draft ?: sent
                    val current = _uiState.value
                    val now = draft(current, zone)
                    val merged = kept(now, sent, next)
                    val placed = if (merged == now) current else applied(current, merged)
                    // Moved, the occurrence is the one the listing gives where
                    // the save left it, as reading the event again opens it.
                    val start = answer.start
                    val moved = start != null && start != listed
                    if (moved) {
                        listed = start
                        given = null
                        governing = answer.override?.let { Governing(it, start) }
                    }
                    // An event opened as one-time and made to repeat is open
                    // on its series' first occurrence, where the save left
                    // it: its later saves, copies and deletions name that
                    // occurrence, and ask which occurrences they are for.
                    val first = answer.event.recurring && current.occurrence == 0L
                    _uiState.value = placed.copy(
                        isSaving = false,
                        etag = answer.event.etag.ifEmpty { current.etag },
                        recurring = answer.event.recurring,
                        occurrence = when {
                            moved -> answer.occurrence ?: start
                            first -> answer.occurrence ?: start ?: listed
                            else -> current.occurrence
                        },
                        base = draft(applied(current, next), zone),
                    )
                    after(closing)
                } catch (_: EventChangedException) {
                    // The server's copy moved on since it was read: writing the
                    // form over it would undo that change, so the save is refused
                    // and Reload reads it again, as the web editor does. The
                    // save leaving made asks before the change is dropped.
                    refused = true
                    _uiState.value = _uiState.value.copy(isSaving = false, changed = true, discarding = closing)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The server's own message says why. A move the series'
                    // repeat cannot carry writes nothing, and the editor stays
                    // open on the form as typed; the save leaving made asks
                    // before the change is dropped.
                    val error = e.toMochiError()
                    val unmovable = (error as? MochiError.Unknown)?.label == UNMOVABLE
                    _uiState.value = _uiState.value.copy(isSaving = false, error = error, discarding = closing && unmovable)
                }
            }
        }
    }

    /**
     * Deletes the event, or for [Scope.ONE] the occurrence open alone and for
     * [Scope.FOLLOWING] it and every one after it, which the server cuts
     * from the series. Undo puts back what went, as the web's delete does:
     * the event as it was read, made again whole, or written back over its
     * series when part of it went.
     */
    private fun erase(scope: Scope) {
        val state = _uiState.value
        val event = state.event ?: return
        val kept = stored
        val part = state.recurring && state.occurrence != 0L && scope != Scope.ALL
        viewModelScope.launch {
            _uiState.value = state.copy(isDeleting = true, error = null)
            try {
                // Over the event as it was read, so one that changed
                // elsewhere since is refused rather than deleted. The server
                // answers the series it left, and nothing where the whole
                // event went, as one cut at its first occurrence does.
                val rewritten = repository.deleteEvent(
                    event,
                    state.etag,
                    scope = scope.value.takeIf { part },
                    occurrence = state.occurrence.takeIf { part },
                    given = given.takeIf { part },
                    timezone = zone.takeIf { part },
                )
                if (kept != null) {
                    repository.deleted {
                        if (rewritten != null) {
                            repository.updateEvent(rewritten.id, rewritten.etag, null, kept.components)
                        } else {
                            repository.createEvent(kept.calendar, kept.components)
                        }
                    }
                }
                _uiState.value = _uiState.value.copy(isDeleting = false, deleted = true)
            } catch (_: EventChangedException) {
                _uiState.value = _uiState.value.copy(isDeleting = false, changed = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isDeleting = false, error = e.toMochiError())
            }
        }
    }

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

/** The editor's fields as a form; a blank zone is the [user]'s. */
internal fun form(state: EditorUiState, user: String) = EventForm(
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
    held = state.held,
    floating = state.floating,
    carried = state.carried,
)

/** The form [state] holds as the draft the server reads, in its calendar ([draft]). */
internal fun draft(state: EditorUiState, user: String): EventDraft = draft(form(state, user), state.calendar, user)

/**
 * [state] with the form [draft] the server gave, in the draft's calendar.
 * The times turning all day off gives back are kept while the form stays all
 * day, as they are the phone's own.
 */
internal fun applied(state: EditorUiState, draft: EventDraft): EditorUiState {
    val form = form(draft)
    return state.copy(
        calendar = draft.calendar.ifBlank { state.calendar },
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
        reminders = form.reminders,
        held = form.held,
        carried = form.carried,
        clock = state.clock.takeIf { form.allday && state.allday },
    )
}

/**
 * Whether the form or calendar differs from the one the editor opened, so
 * leaving would drop something; an edit undone by hand is no change, and
 * neither is a reading the form shows alike.
 */
internal fun dirty(state: EditorUiState, user: String): Boolean =
    state.base != null && draft(state, user) != state.base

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
 * An end day the editor moved on by itself, as the web editor notes it: how
 * many [days] after the start's it was before, which is where it goes back to
 * once the end fits there.
 */
data class Pushed(
    val days: Long,
    /** A zone change moved it, so the next one may take it back. */
    val zone: Boolean,
)

/** The days from the day the start reads on its clock to the day the end does. */
private fun span(opens: LocalDateTime, closes: LocalDateTime): Long =
    ChronoUnit.DAYS.between(opens.toLocalDate(), closes.toLocalDate())

/**
 * [pushed] once the end went from [before] days after the start to [after],
 * moved by a [zone] change or by the start; null once it is no later than the
 * day it was.
 */
private fun noted(pushed: Pushed?, before: Long, after: Long, zone: Boolean): Pushed? {
    val days = pushed?.days ?: before
    if (after <= days) return null
    return Pushed(days, zone || pushed?.zone == true && before > days)
}

/** [closes] in [zone], moved on by whole days, by the clock, until it is no earlier than [begins]. */
private fun following(begins: Long, closes: LocalDateTime, zone: ZoneId): LocalDateTime {
    val ends = CalendarsMapping.placed(closes, zone)
    return closes.plusDays((following(begins, ends) - ends) / 86_400)
}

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
    val opens = reading(state.start, state.reading.start, begins)
    if (value == opens) return state
    val start = CalendarsMapping.placed(value, begins)
    val finish = start + (state.finish - state.start)
    val closes = LocalDateTime.ofInstant(Instant.ofEpochSecond(finish), ends)
    val before = span(opens, reading(state.finish, state.reading.finish, ends))
    return state.copy(
        start = start,
        finish = finish,
        reading = Reading(value, closes),
        pushed = noted(state.pushed, before, span(value, closes), zone = false),
    )
}

/**
 * The state once the end is picked as [value], on its clock, as [started]
 * takes a start: a timed end is written as it reads and placed where the
 * server places it; an all-day end is the day after the last, at its UTC
 * midnight. The reading the end already shows leaves it where it is, which
 * may be the second time a reading the clocks read twice comes round: an
 * hour from London's first 01:30 on 27 October 2024 ends at its second.
 *
 * A day picked is the user's own and stays. A time picked, on a day the
 * editor moved on by itself ([Pushed]), takes the end back to the day it was,
 * or to the first after it that follows the start: an event set to end at
 * 22:00 and then to start at 21:30 ends the next morning, its length kept,
 * and its end set to 22:00 again is that evening.
 */
internal fun finished(state: EditorUiState, value: LocalDateTime, user: String): EditorUiState {
    if (state.allday) {
        return state.copy(finish = value.toLocalDate().atStartOfDay(ZoneOffset.UTC).toEpochSecond(), pushed = null)
    }
    val ends = shownIn(false, state.zone.finish.ifBlank { state.zone.start.ifBlank { user } })
    val closes = reading(state.finish, state.reading.finish, ends)
    if (value == closes) return state
    val pushed = state.pushed?.takeIf { value.toLocalDate() == closes.toLocalDate() }
    val picked = if (pushed == null) {
        value
    } else {
        val opens = reading(state.start, state.reading.start, shownIn(false, state.zone.start.ifBlank { user }))
        following(state.start, opens.toLocalDate().plusDays(pushed.days).atTime(value.toLocalTime()), ends)
    }
    return state.copy(
        finish = CalendarsMapping.placed(picked, ends),
        reading = state.reading.copy(finish = picked),
        pushed = pushed,
    )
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
 * arrival lands anyway. One an earlier zone moved on so ([Pushed]) is placed
 * from the day it was, so both ends moved from one zone to another, the end's
 * first, are on the days they were. A blank zone is the [user]'s.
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
    val closes = reading(state.finish, state.reading.finish, finishing)
    val before = span(opens, closes)
    if (Zones.same(starting.id, finishing.id) && Zones.same(beginning.id, finishes.id)) {
        val finish = begins + (state.finish - state.start)
        val follows = LocalDateTime.ofInstant(Instant.ofEpochSecond(finish), finishes)
        return state.copy(
            zone = value,
            start = begins,
            finish = finish,
            reading = Reading(opens, follows),
            pushed = noted(state.pushed, before, span(opens, follows), zone = false),
        )
    }
    val own = state.pushed?.takeIf { it.zone }?.let { opens.toLocalDate().plusDays(it.days).atTime(closes.toLocalTime()) } ?: closes
    val ends = if (own == closes && Zones.same(finishing.id, finishes.id)) state.finish else CalendarsMapping.placed(own, finishes)
    // Whole days on, by the clock, until the end follows the start.
    val later = own.plusDays((following(begins, ends) - ends) / 86_400)
    val after = span(opens, later)
    return state.copy(
        zone = value,
        start = begins,
        finish = if (later == own) ends else CalendarsMapping.placed(later, finishes),
        reading = Reading(opens, later),
        pushed = noted(state.pushed, before, after, zone = after > before),
    )
}
