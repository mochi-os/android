// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.ui.calendar

import android.content.Context
import androidx.annotation.StringRes
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.sync.CalendarsMapping
import org.mochios.android.sync.EventComponent
import org.mochios.android.files.Upload
import org.mochios.android.files.UploadTracker
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.Zones
import org.mochios.android.util.catching
import org.mochios.android.files.PendingExport
import org.mochios.calendars.R
import org.mochios.calendars.di.Viewer
import org.mochios.calendars.model.Calendar
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.Preferences
import org.mochios.calendars.model.regional
import org.mochios.calendars.model.tint
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.repository.EventChangedException
import org.mochios.calendars.storage.VisibilityStore
import org.mochios.calendars.ui.editor.EventForm
import org.mochios.calendars.ui.editor.Immovable
import org.mochios.calendars.ui.editor.Scope
import org.mochios.calendars.ui.editor.Span
import org.mochios.calendars.ui.editor.advanced
import org.mochios.calendars.ui.editor.components
import org.mochios.calendars.ui.editor.defaultStart
import org.mochios.calendars.ui.editor.draft
import org.mochios.calendars.ui.editor.drafted
import org.mochios.calendars.ui.editor.dropped
import org.mochios.calendars.ui.editor.governing
import org.mochios.calendars.ui.editor.instant
import org.mochios.calendars.ui.editor.landings
import org.mochios.calendars.ui.editor.matches
import org.mochios.calendars.ui.editor.monthly
import org.mochios.calendars.ui.editor.named
import org.mochios.calendars.ui.editor.opening
import org.mochios.calendars.ui.editor.origin
import org.mochios.calendars.ui.editor.split
import org.mochios.calendars.ui.editor.stated
import org.mochios.calendars.ui.router.CALENDARS_FEATURE
import org.mochios.calendars.ui.router.CalendarsSection
import org.mochios.calendars.ui.router.calendarsView
import org.mochios.calendars.ui.router.sharedView
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import javax.inject.Inject

/**
 * The calendar screen. [anchor] is the date the view is built around,
 * [focus] the day the user last chose, which the date panel circles and a new
 * event lands on while the view does not show today, [listed] the day atop
 * the list view as it scrolls, which
 * its title names and a new event there lands on instead, until the anchor
 * changes, and [hidden] the calendars this device does not show,
 * which is a viewing choice and never leaves the phone. [sole] is a calendar
 * shown on its own for this visit, as a shortcut to it opens, when [hidden]
 * is every other calendar and the saved choice is left as it was. [instances] is
 * everything the server returned for the range, unfiltered, so flipping a
 * checkbox redraws without a fetch.
 */
data class CalendarUiState(
    val view: String = CalendarsSection.MONTH,
    val anchor: LocalDate = LocalDate.now(),
    val focus: LocalDate = LocalDate.now(),
    val listed: LocalDate? = null,
    val calendars: List<Calendar> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val sole: String? = null,
    val instances: List<Instance> = emptyList(),
    val truncated: Boolean = false,
    val preferences: Preferences = Preferences(),
    val workweek: Boolean = false,
    val search: String = "",
    /** How many times search was asked for from the toolbar; each puts the cursor in the list's box. */
    val seeking: Int = 0,
    /** How many times the list view was sent to the anchor it already had; each scrolls it back there. */
    val returning: Int = 0,
    /** Where the visible calendars' events begin and end, for the list view. */
    val bounds: Bounds = Bounds(),
    /** The pages the list view holds, as offsets from the anchor day. */
    val earliest: Int = 0,
    val latest: Int = 0,
    /** Whether a further page of the list view is on its way. */
    val paging: Boolean = false,
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val error: MochiError? = null,
    /**
     * The anchor the list view's pages were last read around, null until
     * they have been, and while another view's range is held; while it
     * differs from [anchor] the list holds the range before.
     */
    val fetched: LocalDate? = null,
    /** A refresh failed with events already on screen, which stay; said once with Retry. */
    val stale: MochiError? = null,
    /** A list page failed to load; the list stops paging on its own and offers Retry. */
    val stalled: Stalled? = null,
) {
    /** How many pages the list view is holding. */
    val pages: Int get() = latest - earliest + 1
    /** The occurrences the views draw. */
    val visible: List<Instance> get() = instances.filterNot { it.calendar in hidden }
}

/** A list page that failed: why, and whether it was the next page or the one before. */
data class Stalled(val error: MochiError, val forward: Boolean)

/**
 * The calendar's ICS address while its dialog is open. [url] is set once,
 * when the address is minted; [exists] says one is already out there.
 */
data class LinkState(
    val calendar: String = "",
    val url: String? = null,
    val exists: Boolean = false,
    val busy: Boolean = false,
)

/** Something the screen has to say once rather than hold in its state. */
sealed class CalendarEvent {
    data class Failed(val error: MochiError) : CalendarEvent()
    /** A manual poll finished; a linked calendar's is a two-way sync, and says so. */
    data class Polled(val linked: Boolean) : CalendarEvent()

    /** An occurrence was moved, and [CalendarViewModel.undo] puts it back. */
    data object Moved : CalendarEvent()

    /** The event changed elsewhere since it was read, so nothing was written. */
    data object Changed : CalendarEvent()

    /** A series was dragged in a way its repeat cannot carry, so nothing was written. */
    data object Refused : CalendarEvent()

    /** The file picked to import could not be read. */
    data object Unreadable : CalendarEvent()

    /** A calendar's export is fetched: ask where to save it, offering [name]. */
    data class Save(val name: String) : CalendarEvent()

    /** An export was written where the user chose, or [saved] says it was not. */
    data class Exported(val saved: Boolean) : CalendarEvent()

    /** A reminder's occurrence has loaded: open it as a tap on it would. */
    data class Open(val instance: Instance) : CalendarEvent()

    /** A calendar action succeeded, which [message] says, as the web's toast does. */
    data class Done(@param:StringRes val message: Int) : CalendarEvent()
}

/**
 * A move drawn where it put its occurrences, laid over every listing that
 * lands until its write settles: [covers] picks the listed occurrences it
 * replaces and [placed] is what it draws instead of those held at the drop.
 * A move of a whole series, or of an occurrence and those after it, covers
 * occurrences no listing held then too, such as those of a month paged to
 * while it is written: [place] draws each where the move leaves it, unless
 * [known], the occurrences of the series by event that [placed] was made
 * from or draws, has it already. [hides] is what the moves the drag started
 * from covered, which stays hidden if they let go first. [since] is how many
 * listings had been asked for when the server answered its write, and
 * [written] says the write was answered; a listing asked for after both
 * holds the move itself, and the preview goes. [made] is the events the
 * answer says the write made of what the move covers, as "This and
 * following" makes the series from the moved occurrence on: what [placed]
 * draws, so a listing that holds them before the preview goes draws them
 * once.
 */
internal class Preview(
    val covers: (Instance) -> Boolean,
    var placed: List<Instance>,
    val place: ((Instance) -> Instance?)?,
    var known: Set<Pair<String, Long>>,
    val hides: (Instance) -> Boolean,
) {
    var since = Int.MAX_VALUE
    var written = false
    var made: Set<String> = emptySet()

    /**
     * Gives, once the stored event is read, where the move puts each
     * occurrence it covers, from the occurrence and where it was drawn: where
     * it was drawn unless the write puts it elsewhere, or null where the
     * write leaves it none. Each is drawn there.
     */
    var land: ((Instance, Instance) -> Instance?) -> Unit = {}

    /** [shown] as this move leaves it. */
    fun over(shown: List<Instance>): List<Instance> {
        val beyond = place?.let { moved ->
            shown.filter { occurrence -> covers(occurrence) && (occurrence.event to occurrence.occurrence) !in known }.mapNotNull(moved)
        }.orEmpty()
        return shown.filterNot { occurrence -> covers(occurrence) || hides(occurrence) || occurrence.event in made } + placed + beyond
    }
}

@HiltViewModel
class CalendarViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: CalendarsRepository,
    private val viewer: Viewer,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        CalendarUiState(hidden = VisibilityStore.hidden(context), workweek = VisibilityStore.workweek(context)),
    )
    val uiState: StateFlow<CalendarUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<CalendarEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<CalendarEvent> = _events.asSharedFlow()

    private var loading: Job? = null

    /** The calendars and preferences being read again, which a newer read replaces. */
    private var reading: Job? = null

    /** True once the calendars and preferences have been read, so a range can be fetched. */
    private var ready = false

    /** Set while another screen, the editor most often, covers this one. */
    private var covered = false

    /** Set when the calendars or events changed while [covered], for [revisit] to read. */
    private var missed = false

    /** The zone every range is measured in: the user's, not the device's. */
    private val zone: ZoneId
        get() = runCatching { ZoneId.of(viewer.zone()) }.getOrDefault(ZoneId.systemDefault())

    /** The first day of a week for this user: 0 Sunday, 1 Monday, 6 Saturday. */
    private val weekStart: Int get() = viewer.week()

    /** Whether the views show each event at its own wall-clock time, in its own zones. */
    private val zones: Boolean get() = _uiState.value.preferences.zones

    /** True until the user has picked a view on this device. */
    private var untouched = LastViewedStore.get(context, CALENDARS_FEATURE).isNullOrBlank()

    // Redraws whenever the calendars shown change: from the drawer, or from
    // the editor showing a hidden calendar an event was just saved into.
    private val unwatch = VisibilityStore.watch(context) { shade() }

    /**
     * Today as of the last look, where the user is, as every view measures
     * it, not where the phone's clock is set; a view left on it moves on with
     * the date.
     */
    private var current: LocalDate = LocalDate.now(zone)

    init {
        val view = calendarsView(LastViewedStore.get(context, CALENDARS_FEATURE).orEmpty())
        _uiState.value = _uiState.value.copy(view = view, anchor = current, focus = current)
        viewModelScope.launch {
            repository.calendarsChanged.collect {
                if (covered) {
                    missed = true
                } else {
                    reload()
                }
            }
        }
        viewModelScope.launch {
            // An edit must not throw the reader back to the anchor day.
            repository.eventsChanged.collect {
                if (covered) {
                    missed = true
                } else {
                    load(reset = false)
                }
            }
        }
        viewModelScope.launch {
            // An event saved into another calendar would vanish from a
            // calendar viewed on its own, so the view widens to show it.
            VisibilityStore.revealed.collect { calendar ->
                val sole = _uiState.value.sole
                if (sole != null && calendar != sole) whole()
            }
        }
        viewModelScope.launch {
            // The user's zone or first day changed, on the web or in settings:
            // every range is measured again in it. A read under way measures
            // its range once the calendars are in, so it is in the new one.
            viewer.changes().collect { revisit() }
        }
        reload()
    }

    /**
     * The calendars, the preferences and the range, from cold. [refreshing]
     * only for the reader's own pull, which shows the pull's spinner; every
     * other reload is silent, and shows the full loader only the first time,
     * before any calendar is known. [reset] as [load] takes it. A reload
     * replaces one still under way.
     *
     * The calendars and the preferences are read together. With [held], a
     * return to the screen once they are known, the range is read at once for
     * the calendars and preferences already held, beside their own reads, and
     * read again only if either has changed; otherwise it waits for them, as
     * it is measured by them.
     */
    fun reload(refreshing: Boolean = false, reset: Boolean = true, held: Boolean = false) {
        reading?.cancel()
        reading = viewModelScope.launch {
            val state = _uiState.value
            _uiState.value = state.copy(
                isLoading = !refreshing && state.instances.isEmpty() && state.calendars.isEmpty(),
                isRefreshing = refreshing,
                error = null,
            )
            val early = held && ready
            if (early) load(refreshing = refreshing, reset = reset)
            try {
                val (calendars, preferences) = coroutineScope {
                    val calendars = async {
                        repository.listCalendars()
                            .sortedWith(compareByDescending<Calendar> { it.default }.thenBy(NaturalCompare) { it.name })
                    }
                    val preferences = async { repository.getPreferences() }
                    calendars.await() to preferences.await()
                }
                val before = _uiState.value
                // A calendar viewed on its own that has gone ends that view.
                val sole = before.sole?.takeIf { id -> calendars.any { it.id == id } }
                // On a device that has not been used yet, open on the view
                // the user chose in the web, which is the same preference.
                val view = if (untouched) calendarsView(preferences.view) else before.view
                val same = calendars == before.calendars && preferences == before.preferences &&
                    sole == before.sole && view == before.view
                _uiState.value = before.copy(
                    calendars = calendars,
                    preferences = preferences,
                    sole = sole,
                    hidden = concealed(calendars, sole),
                    view = view,
                )
                ready = true
                if (early && same) return@launch
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, isRefreshing = false, error = e.toMochiError())
                return@launch
            }
            load(refreshing = refreshing, reset = reset)
        }
    }

    /**
     * The occurrences the current view covers. [reset] is false for a refresh
     * that must not move the reader — coming back from the editor, or the
     * screen resuming — which in the list view keeps the pages already
     * scrolled to rather than dropping back to the anchor day. Until the first
     * [reload] has read the calendars and preferences there is nothing to
     * fetch by, so the call is skipped and that reload loads the range itself.
     */
    fun load(refreshing: Boolean = false, reset: Boolean = true) {
        if (!ready) {
            return
        }
        loading?.cancel()
        val read = ++reads
        loading = viewModelScope.launch {
            val state = _uiState.value
            _uiState.value = state.copy(
                isRefreshing = refreshing,
                isLoading = state.isLoading && state.instances.isEmpty(),
                error = null,
                stalled = null,
            )
            try {
                val shown = shown()
                if (shown.isEmpty()) {
                    // With every calendar hidden there is nothing to fetch,
                    // and nothing can be too many. The list holds its empty
                    // page around the anchor, so it says "No events" rather
                    // than waiting on a read that never comes.
                    _uiState.value = _uiState.value.copy(
                        instances = land(emptyList(), read),
                        truncated = false,
                        bounds = Bounds(),
                        earliest = 0,
                        latest = 0,
                        paging = false,
                        isLoading = false,
                        isRefreshing = false,
                        fetched = state.anchor.takeIf { state.view == CalendarsSection.LIST },
                    )
                } else if (state.view == CalendarsSection.LIST) {
                    pages(state, reset, shown, read)
                } else {
                    periods(state, shown, read)
                }
                answer()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Events already on screen stay, and the failure is said with
                // Retry; with none, the error takes the view's place.
                val current = _uiState.value
                _uiState.value = if (current.instances.isEmpty()) {
                    current.copy(isLoading = false, isRefreshing = false, error = e.toMochiError())
                } else {
                    current.copy(isLoading = false, isRefreshing = false, stale = e.toMochiError())
                }
            }
        }
    }

    /** A reminder's link waiting for its occurrence to load: its event and its place in the series. */
    private var pending: Pair<String, Long>? = null

    /** The pending reminder's calendar has already been shown once for it. */
    private var revealed = false

    /**
     * Opens a reminder's link as the web does: the day view on the day it
     * falls on, then, once the occurrence has loaded, the occurrence as a tap
     * on it would open it. A link from before the day was written keeps the
     * day the screen is on.
     */
    fun remind(event: String, occurrence: Long, date: LocalDate?) {
        pending = event to occurrence
        revealed = false
        // The link chose the view, so the one the web saved does not replace it.
        untouched = false
        _uiState.value = _uiState.value.copy(
            sole = null,
            hidden = VisibilityStore.hidden(context),
            view = CalendarsSection.DAY,
            anchor = date ?: _uiState.value.anchor,
            focus = date ?: _uiState.value.focus,
            search = "",
        )
        if (_uiState.value.calendars.isNotEmpty()) load()
    }

    /**
     * Settles a waiting reminder once a range has loaded. Its occurrence
     * there opens. Not there, its calendar may be hidden, since only shown
     * calendars are fetched: that calendar is shown once, which loads again.
     * Its calendar already shown, the occurrence has gone and the link is
     * dropped.
     */
    private fun answer() {
        val (event, occurrence) = pending ?: return
        val found = reminded(_uiState.value.instances, event, occurrence)
        if (found != null) {
            pending = null
            _events.tryEmit(CalendarEvent.Open(found))
            return
        }
        if (revealed) {
            pending = null
            return
        }
        viewModelScope.launch {
            val stored = catching { repository.getEvent(event) }.getOrNull()
            if (stored == null || stored.calendar !in _uiState.value.hidden) {
                pending = null
                return@launch
            }
            revealed = true
            VisibilityStore.reveal(context, stored.calendar)
        }
    }

    /** The stale refresh has been said. */
    fun told() {
        _uiState.value = _uiState.value.copy(stale = null)
    }

    /**
     * The occurrences a calendar view shows, and the periods either side of
     * it, so a swipe brings its neighbour in already drawn. Each period is its
     * own request, so the server's cap and its "not all shown" flag are the
     * shown period's alone, as on the web. The shown period is drawn as soon
     * as it is read, keeping what was held either side of it until the
     * neighbours arrive; a neighbour that fails to load is read again when it
     * is paged to, and never turns the view into an error. Only [calendars],
     * the ones shown, are read, so hidden ones never take a share of the most
     * the server will list. [read] is the listing this is, which lets go of
     * the moves answered before it was asked for as soon as the shown period
     * is in: that period holds them, and drawn over it too they would show
     * twice.
     */
    private suspend fun periods(state: CalendarUiState, calendars: List<String>, read: Int) {
        // With events shown in their own zones, a day's occurrences can
        // begin or end up to a day away by the user's clock, so each range
        // reaches a day each side.
        val margin = if (state.preferences.zones) 86_400L else 0L
        val (start, finish) = range(state)
        val (shown, truncated) =
            repository.listEvents(start - margin, finish + margin, calendars, zone.id)
        val kept = arrived.filter { instance ->
            instance.finish <= start - margin || instance.start >= finish + margin
        }
        // The shown period, read after a move was answered, holds it: the
        // move lets go here, not once the neighbours are in as well.
        _uiState.value = _uiState.value.copy(
            instances = land(distinct(shown + kept), read),
            truncated = truncated,
            bounds = Bounds(),
            earliest = 0,
            latest = 0,
            paging = false,
            isLoading = false,
            isRefreshing = false,
            fetched = null,
        )
        val around = coroutineScope {
            listOf(-1, 1).map { direction ->
                async {
                    val anchor = step(state.view, state.anchor, direction)
                    val (from, to) = range(state.copy(anchor = anchor))
                    try {
                        repository
                            .listEvents(from - margin, to + margin, calendars, zone.id)
                            .first
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll()
        }
        // Both read: they replace what was kept. One failed: what was kept
        // stays, with whichever did arrive added.
        val neighbours = around.filterNotNull().flatten()
        val instances = if (around.all { neighbour -> neighbour != null }) {
            shown + neighbours
        } else {
            shown + kept + neighbours
        }
        _uiState.value = _uiState.value.copy(instances = land(distinct(instances), read))
    }

    /** [instances] with each occurrence once, as overlapping reads list it in each. */
    private fun distinct(instances: List<Instance>) =
        instances.distinctBy { instance -> instance.identity }

    /**
     * The list view's pages: how far the shown calendars reach, and each page
     * held, all asked for at once rather than one after another, so a new
     * day waits on one round trip. A page is a quarter, so even the whole cap's worth is read a
     * page at a time — the server lists at most a year in one call. The list
     * has no shorter range for the reader to choose, so a page the server cut
     * is asked for again in parts ([CalendarsRepository.wholeEvents]), as the
     * web's list does. [read] is the listing this is, as [periods] takes it.
     */
    private suspend fun pages(
        state: CalendarUiState,
        reset: Boolean,
        shown: List<String>,
        read: Int,
    ) = coroutineScope {
        val first = if (reset) 0 else state.earliest
        val last = if (reset) 0 else state.latest
        val bounding = async {
            catching { repository.eventBounds(shown) }.getOrDefault(Bounds())
        }
        val requests = (first..last).map { index ->
            async {
                val span = page(state.anchor, index, zone)
                repository.wholeEvents(span.start, span.finish, shown, zone.id)
            }
        }
        val answers = requests.awaitAll()
        val bounds = bounding.await()
        val gathered = answers.flatMap { (instances, _) -> instances }
        val truncated = answers.any { (_, cut) -> cut }
        _uiState.value = _uiState.value.copy(
            instances = land(gathered.distinctBy { it.identity }, read),
            truncated = truncated,
            bounds = bounds,
            earliest = first,
            latest = last,
            paging = false,
            isLoading = false,
            isRefreshing = false,
            fetched = state.anchor,
        )
    }

    /**
     * The page before the earliest held, from a pull or a scroll to the top
     * of the list view. Nothing happens once the held pages reach back past
     * the first event there is.
     */
    fun earlier() = paginate(forward = false)

    /**
     * The page after the latest held, as the foot of the list view comes into
     * view. A calendar that recurs without end pages on to the cap.
     */
    fun later() = paginate(forward = true)

    /**
     * Whether the list view already holds [day]: the pages read around the
     * anchor they were [CalendarUiState.fetched] for reach it, so what they
     * say of it, even that it is empty, stands while a new read is on its way.
     */
    fun holds(day: LocalDate, state: CalendarUiState = _uiState.value): Boolean {
        val around = state.fetched ?: return false
        val moment = CalendarsMapping.placed(day.atStartOfDay(), zone)
        return moment >= page(around, state.earliest, zone).start &&
            moment < page(around, state.latest, zone).finish
    }

    /** Whether the list view has a page to load in either direction. */
    fun hasEarlier(state: CalendarUiState = _uiState.value): Boolean =
        earlier(state.anchor, state.earliest, state.bounds, zone)

    fun hasLater(state: CalendarUiState = _uiState.value): Boolean =
        later(state.anchor, state.latest, state.bounds, zone)

    /**
     * Loads the next page, or the one before. An earlier page with nothing
     * new on it would leave nothing to see, so the search carries on back
     * until something lands or the first event is reached, as the web's list
     * does. A page that fails stops the list paging on its own until Retry,
     * unless the list has [moved] on from it while it was read.
     */
    private fun paginate(forward: Boolean) {
        val state = _uiState.value
        if (state.paging || state.isLoading || state.stalled != null) return
        if (if (forward) !hasLater(state) else !hasEarlier(state)) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(paging = true)
            // The state the page in hand was asked for in, and how many
            // listings of the range had been asked for by then.
            var current = _uiState.value
            val asked = reads
            try {
                do {
                    val index = if (forward) current.latest + 1 else current.earliest - 1
                    val span = page(current.anchor, index, zone)
                    val (instances, truncated) = repository.wholeEvents(span.start, span.finish, shown(), zone.id)
                    // The page lands in the state as it is now, so whatever
                    // changed while it was read stands, unless the list has
                    // moved on from it.
                    val now = _uiState.value
                    if (moved(current, now, asked)) {
                        break
                    }
                    // Merged rather than appended: a multi-day occurrence
                    // reaches into both pages and the server lists it in each.
                    val merged = (arrived + instances).distinctBy { it.identity }
                    val grew = merged.size > arrived.size
                    _uiState.value = now.copy(
                        instances = land(merged),
                        truncated = now.truncated || truncated,
                        earliest = if (forward) now.earliest else index,
                        latest = if (forward) index else now.latest,
                    )
                    current = _uiState.value
                } while (!forward && !grew && hasEarlier(current))
                _uiState.value = _uiState.value.copy(paging = false)
            } catch (e: Exception) {
                val now = _uiState.value
                _uiState.value = if (moved(current, now, asked)) {
                    now.copy(paging = false)
                } else {
                    now.copy(paging = false, stalled = Stalled(e.toMochiError(), forward))
                }
            }
        }
    }

    /**
     * Whether the list moved on from [then], when a page was asked for after
     * [asked] listings of the range, by [now]: pages read again for another
     * day or range leave the page no place, nor does a list being read again,
     * whose reading replaces what it holds though it has yet to land, nor one
     * sent back to its anchor, which an earlier page landing would pull away
     * again.
     */
    private fun moved(then: CalendarUiState, now: CalendarUiState, asked: Int): Boolean =
        reads != asked || now.anchor != then.anchor || now.fetched != then.fetched ||
            now.earliest != then.earliest || now.latest != then.latest ||
            now.returning != then.returning

    /** Tries the list page that failed again. */
    fun resume() {
        val stalled = _uiState.value.stalled ?: return
        _uiState.value = _uiState.value.copy(stalled = null)
        paginate(stalled.forward)
    }

    /**
     * Occurrences in the order every view draws them, each in the colour it
     * is drawn in: its event's own, or its calendar's when it has none or
     * one that will not parse.
     */
    private fun ordered(instances: List<Instance>): List<Instance> {
        val colours = _uiState.value.calendars.associate { it.id to it.colour }
        return instances
            .map { it.copy(colour = tint(it.colour, colours[it.calendar])) }
            .sortedWith(compareBy<Instance> { it.start }.thenByDescending { it.allday }.thenBy(NaturalCompare) { it.summary })
    }

    // ---- the toolbar ----

    fun view(value: String) {
        if (value == _uiState.value.view) return
        // A search belongs to the list; leaving it lets it go, as the web does.
        _uiState.value = _uiState.value.copy(
            view = value,
            search = if (value == CalendarsSection.LIST) _uiState.value.search else "",
        )
        remember(value)
        share(value)
        load()
    }

    /** Search from the toolbar: the list, where results are, with the cursor in its box. */
    fun seek() {
        view(CalendarsSection.LIST)
        _uiState.value = _uiState.value.copy(seeking = _uiState.value.seeking + 1)
    }

    /**
     * Saves the view as the one a new browser or device opens on. This
     * device keeps its own either way, so a failure changes nothing it shows.
     */
    private fun share(view: String) {
        val request = sharedView(view, _uiState.value.preferences.view) ?: return
        viewModelScope.launch {
            try {
                // Read before the state is: a copy taken first would write
                // back whatever was on screen when the request went out.
                val saved = repository.setPreferences(request)
                _uiState.value = _uiState.value.copy(preferences = saved)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /** Records the view so the next launch on this device opens on it. */
    private fun remember(view: String) {
        untouched = false
        LastViewedStore.set(context, CALENDARS_FEATURE, view)
    }

    fun today() {
        anchor(LocalDate.now(zone))
    }

    /**
     * Back on screen: reads the calendars, the preferences and the range
     * again, as the web's reads them when its tab regains focus, so a
     * preference changed on the web or another device applies here; the
     * range goes out with the other two, for what is held, and is read again
     * only for a change. A read already under way is left to finish. A view left on today first moves
     * to the new today when the date has changed since, as the web's follows
     * today until another day is chosen.
     */
    fun revisit(today: LocalDate = LocalDate.now(zone)) {
        val past = current
        current = today
        val changed = missed
        missed = false
        if (today != past && _uiState.value.anchor == past) {
            _uiState.value = _uiState.value.copy(anchor = today, focus = today, listed = null)
            reload(held = true)
        } else if (changed || reading?.isActive != true) {
            reload(reset = false, held = true)
        }
    }

    /**
     * The screen's ON_PAUSE: the editor or another screen opens over it.
     * Changes saved meanwhile wait for [onScreenResumed], whose read takes them in, so
     * the range is not read once behind the editor and again on the way back.
     */
    fun onScreenPaused() {
        covered = true
    }

    /** The screen's ON_RESUME: back in view, it reads everything again, as [revisit] does. */
    fun onScreenResumed() {
        covered = false
        revisit()
    }

    /** Moves the view back one period: a day, week, multiweek or month. */
    fun previous() = anchor(step(_uiState.value.view, _uiState.value.anchor, -1))

    /** Moves the view on one period. */
    fun next() = anchor(step(_uiState.value.view, _uiState.value.anchor, 1))

    fun anchor(date: LocalDate) {
        if (date == _uiState.value.anchor) {
            focus(date)
            // The list scrolls without moving its anchor, so the day asked
            // for may be far from the one in view: the list goes back to it.
            if (_uiState.value.view == CalendarsSection.LIST) {
                _uiState.value = _uiState.value.copy(returning = _uiState.value.returning + 1)
            }
            return
        }
        _uiState.value = _uiState.value.copy(anchor = date, focus = date, listed = null)
        load()
    }

    /** The day atop the list view as it scrolls, which the list tells as it is drawn. */
    fun listed(day: LocalDate) {
        if (day == _uiState.value.listed) return
        _uiState.value = _uiState.value.copy(listed = day)
    }

    /** Chooses a day the view already shows, without moving the view. */
    fun focus(date: LocalDate) {
        if (date == _uiState.value.focus) return
        _uiState.value = _uiState.value.copy(focus = date)
    }

    fun workweek(value: Boolean) {
        VisibilityStore.workweek(context, value)
        _uiState.value = _uiState.value.copy(workweek = value)
    }

    fun search(value: String) {
        _uiState.value = _uiState.value.copy(search = value)
    }

    // ---- the drawer ----

    fun toggle(calendar: String) {
        VisibilityStore.toggle(context, calendar)
    }

    fun only(calendar: String) {
        VisibilityStore.only(context, calendar, _uiState.value.calendars.map { it.id })
    }

    /**
     * Shows [calendar] on its own for this visit, as a shortcut to it on the
     * home screen opens, leaving the calendars the device shows as they were
     * for [whole] to come back to.
     */
    fun sole(calendar: String) {
        val state = _uiState.value
        _uiState.value = state.copy(sole = calendar, hidden = concealed(state.calendars, calendar))
        load(reset = false)
    }

    /** Ends a calendar viewed on its own, back to the calendars the device shows. */
    fun whole() {
        if (_uiState.value.sole == null) return
        _uiState.value = _uiState.value.copy(sole = null, hidden = VisibilityStore.hidden(context))
        load(reset = false)
    }

    /**
     * The calendars not drawn: every one of [calendars] but [sole] while it
     * is viewed on its own, else those the device hides.
     */
    private fun concealed(calendars: List<Calendar>, sole: String?): Set<String> =
        if (sole == null) VisibilityStore.hidden(context) else calendars.map { it.id }.filterNot { it == sole }.toSet()

    override fun onCleared() {
        unwatch()
        retained?.delete()
    }

    /**
     * Redraws for the calendars now shown. Only shown calendars are fetched,
     * so a calendar shown again is fetched now, where the list keeps the
     * pages already scrolled to; what is loaded is filtered meanwhile, so a
     * hidden calendar leaves at once.
     */
    private fun shade() {
        val state = _uiState.value
        _uiState.value = state.copy(hidden = concealed(state.calendars, state.sole))
        load(reset = false)
    }

    /** The calendars the views are drawing, for the actions that take a list. */
    private fun shown(): List<String> {
        val state = _uiState.value
        return state.calendars.map { it.id }.filterNot { it in state.hidden }
    }

    /** Another server's changes, pulled in as the screen comes into view. */
    fun refresh() {
        viewModelScope.launch {
            try {
                repository.refreshCalendars()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The scheduled poll carries on; nothing to tell the user.
            }
        }
    }

    /**
     * Fetches a subscription now. A fetch that fails is still a successful
     * poll — the server records why on the calendar rather than refusing the
     * call — so the drawer's line under the calendar is only right once the
     * list has been read again, which the repository's own announcement does.
     */
    fun poll(calendar: String) {
        viewModelScope.launch {
            try {
                _events.tryEmit(CalendarEvent.Polled(repository.pollCalendar(calendar).calendar.linked))
            } catch (e: Exception) {
                _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
            }
        }
    }

    /** Renames a calendar; [done] runs once it is renamed, which closes its dialog. */
    fun rename(calendar: String, name: String, done: () -> Unit = {}) = act(done) {
        repository.renameCalendar(calendar, name)
        R.string.calendars_renamed
    }

    fun recolour(calendar: String, colour: String, done: () -> Unit = {}) = act(done) {
        repository.recolourCalendar(calendar, colour)
        R.string.calendars_colour_saved
    }

    /** Deletes a calendar, or removes a subscription or linked one, whose events stay at their source. */
    fun remove(calendar: Calendar, done: () -> Unit = {}) = act(done) {
        repository.deleteCalendar(calendar.id)
        if (calendar.linked || calendar.subscription) R.string.calendars_removed else R.string.calendars_deleted
    }

    // ---- moving an occurrence ----

    /** How to put the last move back, until another move replaces it. */
    private var undo: (suspend () -> Unit)? = null

    /**
     * Moves, and their undoing, one at a time: each reads the event and writes
     * it back, so a second started while the first is saving would read the
     * copy the first is replacing and be refused as changed elsewhere. The
     * web queues them the same way.
     */
    private val writing = Mutex()

    /**
     * A block dragged or resized in the day and week views: the occurrence
     * now runs from [start] to [finish], epoch seconds, its start at the
     * clock [reading] the drop was made at in the zone the views draw its
     * start in, where the grid gives it. The stored event moves by as far
     * as the occurrence did, so a whole series shifts rather than jumping
     * onto the occurrence; one occurrence alone takes the new length, and a
     * series keeps its own, changed by as much as a resize changed the
     * occurrence's. A start that is the occurrence's own is a resize, which
     * moves the end alone.
     */
    fun move(instance: Instance, start: Long, finish: Long, scope: Scope, reading: LocalDateTime? = null) {
        val resize = start == instance.start
        // The zone the views drew the start in, which the drop's reading is on.
        val drawn = if (zones) zoneOf(regional(instance.zone?.start), zone) else zone
        val dropping = reading?.takeIf { !resize }
        // A start the drop did not land on moves by as far by the clock
        // (slid), so a series shifted across a clock change keeps its time
        // of day there, each read from the reading the listing gives it
        // where its zone skips the one its instant reads, as the write does,
        // from the first frame, to the reading the drop was made at.
        // All events, and this and following, keep the series' own length,
        // changed by as much as a resize changed the occurrence's, and leave
        // every override's own: one dragged moves with the series, one
        // resized stays as it was.
        val whole = scope != Scope.ONE && instance.recurring
        // A series moves on its own clock, never the one an override dragged
        // is written on ([repeating]), the dragged one's where none of its
        // plain occurrences is listed, until the stored event, read, names it;
        // one occurrence alone on its own.
        val own = zoneOf(instance.zone?.start, zone)
        var clock = if (whole) repeating(instance) ?: own else own
        // A reading the listing gives is on its occurrence's own clock.
        val given = { occurrence: Instance -> occurrence.reading?.takeIf { Zones.same(zoneOf(occurrence.zone?.start, zone).id, clock.id) } }
        val stretch = (finish - start) - (instance.finish - instance.start)
        val shown = preview(instance, scope) { occurrence ->
            if (whole && resize && occurrence.exception) return@preview occurrence
            val landed = dropping?.takeIf { Zones.same(drawn.id, clock.id) }
            // An all-day override stays all day, as the write keeps it, and
            // moves by the whole days the day of the occurrence it replaces
            // moves on the series' clock.
            val replaced = occurrence.replaced?.takeIf { whole && occurrence.exception && occurrence.allday }
            if (replaced != null) {
                val moved = slid(replaced, instance.start, start, clock, null, given(instance), landed)
                val days = ChronoUnit.DAYS.between(day(replaced, clock.id), day(moved, clock.id))
                return@preview shifted(occurrence, days).copy(replaced = moved)
            }
            val begins = slid(occurrence.start, instance.start, start, clock, given(occurrence), given(instance), landed)
            val length = when {
                !whole -> finish - start
                occurrence.exception -> occurrence.finish - occurrence.start
                else -> occurrence.finish - occurrence.start + stretch
            }
            occurrence.copy(start = begins, finish = begins + length, allday = false, date = null)
        }
        val single = alone(instance, scope)
        rewrite(instance, scope, shown) { form, opened ->
            // The clock the series repeats on, its start's own zone, the
            // user's for one all day, never the override dragged: the preview
            // moves on it from now.
            val series = if (form.allday) zone else zoneOf(form.zone.start, zone)
            if (whole && !Zones.same(series.id, clock.id)) {
                clock = series
                shown.land { _, moved -> moved }
            }
            // A series moves by the days and time of day the clock moved the
            // occurrence dragged, from its reading in the series, as the
            // editor opens it, to the one it was dropped at, in the zone the
            // series is written in (dropped): one written at a time the
            // clocks skip, such as 02:30 on New York's 10 March 2024, which
            // is drawn at 03:30 in summer time, moves from 02:30, and one
            // dropped on 02:30 there moves to 02:30. A resize keeps the
            // series' start as written.
            if (!single && !form.allday && !opened.allday) {
                val landed = dropping?.takeIf { Zones.same(drawn.id, form.zone.start.ifBlank { CalendarsMapping.UTC }) }
                val length = if (whole) form.finish - form.start + stretch else finish - start
                return@rewrite dropped(form, opened, start, length, landed, resize)
            }
            // The series moves by the clock it repeats on and keeps its own
            // length, a day for one all day, dragged by an occurrence it is
            // not all day or timed as.
            if (single) return@rewrite form.copy(allday = false, start = start, finish = finish)
            val begins = slid(instant(form, zone.id), instance.start, start, series)
            // A monthly or yearly series moves by months as the occurrence
            // did ([monthly]), by the days the drag took its start's day: its
            // start on its first occurrence's image, at the time of day the
            // drag gives it.
            val days = ChronoUnit.DAYS.between(day(instant(form, zone.id), series.id), day(begins, series.id))
            val months = monthly(form, opened, days).takeIf { it.span != null }
            val time = LocalDateTime.ofInstant(Instant.ofEpochSecond(begins), series).toLocalTime()
            val opens = months?.let { moved ->
                val first = Instant.ofEpochSecond(moved.start).atZone(if (moved.allday) ZoneOffset.UTC else series).toLocalDate()
                CalendarsMapping.placed(first.atTime(time), series)
            } ?: begins
            // The occurrence lands at the time of day the drag gives too.
            val span = months?.span?.let { Span(it.from, it.to.toLocalDate().atTime(time)) }
            form.copy(allday = false, start = opens, finish = opens + if (whole) form.finish - form.start + stretch else finish - start, span = span)
        }
    }

    /**
     * Whether a move takes one occurrence alone: an event that does not
     * repeat, or "This event". That one is written where it was dropped,
     * wherever the stored event now has it, rather than moved by as far as
     * the drag went: a drag queued behind a move whose write then failed was
     * made from where that move drew it, not from where the server holds it.
     */
    private fun alone(instance: Instance, scope: Scope) = !instance.recurring || scope == Scope.ONE

    /**
     * The clock [instance]'s series repeats on, which a move of the series
     * moves each occurrence on: its plain occurrences' zone, its own where it
     * is one, never an override's, which may be written on another, and the
     * user's for a series all day, whose timed overrides the write reads on
     * it. Null where the listing holds none of its plain occurrences.
     */
    private fun repeating(instance: Instance): ZoneId? {
        val plain = instance.takeIf { !it.exception } ?: _uiState.value.instances.firstOrNull { it.event == instance.event && !it.exception } ?: return null
        return if (plain.allday) zone else zoneOf(plain.zone?.start, zone)
    }

    /** The day [form] begins on read in [zone], an all-day form's own date, as [whole] and [clocked] read it. */
    private fun opens(form: EventForm, zone: ZoneId): LocalDate =
        Instant.ofEpochSecond(form.start).atZone(if (form.allday) ZoneOffset.UTC else zone).toLocalDate()

    /**
     * A chip dragged onto another day in the month and multiweek views: the
     * occurrence's first day is now [day], and the stored event moves by as
     * many days by its own clock as put the occurrence there ([spaced]), its
     * start keeping its clock reading.
     */
    fun move(instance: Instance, day: LocalDate, scope: Scope) {
        val single = alone(instance, scope)
        // A series moves its occurrences from the readings the listing gives
        // them where their zone skips the one their instants read, as the
        // write does, from the first frame, and by the clock it repeats on,
        // an override written on another too ([repeating]), until the stored
        // event, read, names it; one occurrence alone moves as it is drawn
        // ([shifted]).
        var clock = repeating(instance)
        val days = spaced(ChronoUnit.DAYS.between(day(instance), day), day) { day(shifted(instance, it, !single, clock)) }
        val shown = if (days != 0L) preview(instance, scope) { occurrence -> shifted(occurrence, days, !single, clock) } else null
        rewrite(instance, scope, shown) { form, opened ->
            val series = if (form.allday) zone else zoneOf(form.zone.start, zone)
            if (!single && shown != null && clock?.let { Zones.same(it.id, series.id) } != true) {
                clock = series
                shown.land { _, moved -> moved }
            }
            // A monthly or yearly series dropped by a later occurrence on
            // another month's day moves by months, as the editor moves it
            // ([monthly]).
            if (!single) return@rewrite monthly(form, opened, days)
            // One occurrence alone written in UTC moves by the user's clock,
            // keeping the time of day it is drawn at across a change of
            // clocks. The form's first day is read where the views draw it,
            // as day() reads the occurrence's.
            val drawn = if (zones) zoneOf(regional(form.zone.start), zone) else zone
            val ahead = ChronoUnit.DAYS.between(opens(form, drawn), day)
            advanced(form, spaced(ahead, day) { opens(advanced(form, it, zone.id), drawn) }, zone.id)
        }
    }

    /**
     * How many days an occurrence moves by the clock it is written on to be
     * drawn on [day], [moved] days on from the day it is drawn on: [lands]
     * gives the day it is then drawn on, a number of days on. They are not
     * always [moved]. One written at a reading the clocks skip may be drawn
     * the day after it: Dhaka's 23:30 on 19 June 2009 is 00:30 on the 20th.
     * And a change of its zone's clocks may carry it across midnight on the
     * clock the views draw it on. Where no number lands it on [day], which
     * its clocks skip for it, the first that lands it after.
     */
    private fun spaced(moved: Long, day: LocalDate, lands: (Long) -> LocalDate): Long {
        if (moved == 0L) return 0
        val near = listOf(moved, moved - 1, moved + 1)
        return near.firstOrNull { lands(it) == day } ?: near.sorted().firstOrNull { lands(it) >= day } ?: moved
    }

    /**
     * Where a drag in the day and week views put an occurrence: a block to a
     * new time, a bar to another day, a block into the all-day band, where
     * it becomes all day over as many days as it covered, or a bar into the
     * grid, where it becomes timed and as long as a new event.
     */
    fun move(instance: Instance, moved: Moved, scope: Scope) {
        val first = day(instance)
        when (moved) {
            is Moved.Time -> move(instance, moved.start, moved.finish, scope, moved.reading)
            is Moved.Days -> move(instance, moved.first, scope)
            is Moved.Whole -> {
                val days = ChronoUnit.DAYS.between(first, moved.first)
                val span = ChronoUnit.DAYS.between(first, finish(instance)) + 1
                val single = alone(instance, scope)
                // A series dragged by an override, whose own days are not
                // the series', keeps its own days, as each occurrence does.
                val aside = !single && instance.exception
                // A series moves on one clock, its own ([repeating]), the
                // user's where none is listed, on which each occurrence's day
                // is read as the listing gives its reading: from the dragged
                // one's day there to the day it was dropped on, or, dragged by
                // an override, as many days as the override's own day moved.
                val clock = repeating(instance) ?: zone
                val own = { occurrence: Instance ->
                    if (occurrence.allday) {
                        day(occurrence)
                    } else {
                        val zoned = zoneOf(occurrence.zone?.start, zone)
                        stated(occurrence.reading)?.takeIf { CalendarsMapping.placed(it, zoned) == occurrence.start }?.toLocalDate()
                            ?: day(occurrence.start, zoned.id)
                    }
                }
                val along = if (aside) days else ChronoUnit.DAYS.between(own(instance), moved.first)
                val shown = preview(instance, scope) { occurrence ->
                    // A series' override keeps its own form (beside).
                    if (!single && occurrence.exception) return@preview beside(occurrence, along, null, clock)
                    val opens = if (single) day(occurrence).plusDays(days) else own(occurrence).plusDays(along)
                    val begins = CalendarsMapping.placed(opens.atStartOfDay(), zone)
                    val covers = if (aside) ChronoUnit.DAYS.between(day(occurrence), finish(occurrence)) + 1 else span
                    occurrence.copy(allday = true, date = opens.toString(), start = begins, finish = begins + covers * 86_400, zone = null)
                }
                rewrite(instance, scope, shown) { form, opened ->
                    // The form's first day read in the zone the views put the
                    // occurrence on its days in, so the shift lands where it was dropped.
                    val zone = if (zones) zoneOf(form.zone.start, this.zone) else this.zone
                    val covers = if (aside) covered(form, zone) else span
                    if (single) return@rewrite whole(form, ChronoUnit.DAYS.between(opens(form, zone), moved.first), covers, zone)
                    // The series' clock, on which the occurrence moves from its
                    // day to the one it lands on, by months for a monthly or
                    // yearly series as a drag between days moves it ([monthly]),
                    // and its start's day is read.
                    val series = if (form.allday) ZoneOffset.UTC else zoneOf(form.zone.start.ifBlank { CalendarsMapping.UTC }, this.zone)
                    val was = origin(form, opened).toLocalDate()
                    val now = if (aside) was.plusDays(days) else moved.first
                    whole(monthly(form, opened, ChronoUnit.DAYS.between(was, now)), 0, covers, series)
                }
            }
            is Moved.Timed -> {
                val days = ChronoUnit.DAYS.between(first, moved.day)
                val length = 60L * maxOf(15, _uiState.value.preferences.duration)
                val single = alone(instance, scope)
                // A timed series dragged by an all-day override keeps its own
                // length, as each of its occurrences does.
                val aside = !single && instance.exception
                val shown = preview(instance, scope) { occurrence ->
                    // A series' override keeps its own form (beside).
                    if (!single && occurrence.exception) return@preview beside(occurrence, days, moved.hours)
                    // By the clock, as the write reads the hours, so a day
                    // the clocks change on draws it where it will land; a
                    // timed series' own seconds kept.
                    val timed = aside && !occurrence.allday
                    val second = if (timed) Instant.ofEpochSecond(occurrence.start).atZone(zone).second else 0
                    val begins = at(day(occurrence).plusDays(days), moved.hours, zone, second)
                    val lasts = if (timed) occurrence.finish - occurrence.start else length
                    occurrence.copy(allday = false, date = null, start = begins, finish = begins + lasts)
                }
                rewrite(instance, scope, shown) { form, opened ->
                    // A timed series keeps its own length and its start's
                    // seconds, which the grid's hours do not give.
                    val timed = aside && !form.allday
                    val lasts = if (timed) form.finish - form.start else length
                    val second = if (timed) Instant.ofEpochSecond(form.start).atZone(zoneOf(form.zone.start, zone)).second else 0
                    if (single) return@rewrite clocked(form, ChronoUnit.DAYS.between(opens(form, zone), moved.day), moved.hours, lasts, zone)
                    // Where the drop puts the series' start; a monthly or
                    // yearly series moves by months as the occurrence did
                    // ([monthly]), by the days that start's day moved on the
                    // series' own clock, at the time of day the drop gives it,
                    // so its start and its rule's days move on one clock.
                    val put = clocked(form, days, moved.hours, lasts, zone, second)
                    val series = if (form.allday) zone else zoneOf(form.zone.start, zone)
                    val was = Instant.ofEpochSecond(form.start).atZone(if (form.allday) ZoneOffset.UTC else series).toLocalDate()
                    val lands = Instant.ofEpochSecond(put.start).atZone(series)
                    val months = monthly(form, opened, ChronoUnit.DAYS.between(was, lands.toLocalDate())).takeIf { it.span != null } ?: return@rewrite put
                    val day = Instant.ofEpochSecond(months.start).atZone(if (months.allday) ZoneOffset.UTC else series).toLocalDate()
                    val begins = CalendarsMapping.placed(day.atTime(lands.toLocalTime()), series)
                    // The occurrence lands at the time of day dropped on too.
                    val span = months.span?.let { Span(it.from, it.to.toLocalDate().atTime(lands.toLocalTime())) }
                    put.copy(start = begins, finish = begins + lasts, span = span)
                }
            }
        }
    }

    /**
     * How many days [form] covers, read in [zone]: an all-day form's own, a
     * timed one's from the day it starts to the day it ends, as a chip
     * stretched across them is drawn.
     */
    private fun covered(form: EventForm, zone: ZoneId): Long {
        if (form.allday) return maxOf(1L, Math.round((form.finish - form.start) / 86_400.0))
        val first = Instant.ofEpochSecond(form.start).atZone(zone).toLocalDate()
        val last = Instant.ofEpochSecond(maxOf(form.start, form.finish - 1)).atZone(zone).toLocalDate()
        return ChronoUnit.DAYS.between(first, last) + 1
    }

    /**
     * A series' override where a move that makes the series all day, or
     * timed at [hours], puts it: in its own form, as the write keeps it
     * ([components]). The occurrence it replaces lands on its day on the
     * series' [clock] [days] on, at midnight or at [hours] on the user's
     * clock; an all-day override moves by as many whole days, and a timed one
     * as far as its occurrence, its length kept.
     */
    private fun beside(occurrence: Instance, days: Long, hours: Float?, clock: ZoneId = zone): Instance {
        val replaced = occurrence.replaced ?: return shifted(occurrence, days, true)
        val was = LocalDateTime.ofInstant(Instant.ofEpochSecond(replaced), zone)
        val day = Instant.ofEpochSecond(replaced).atZone(clock).toLocalDate().plusDays(days)
        val now = if (hours == null) day.atStartOfDay() else reading(day, hours)
        val named = CalendarsMapping.placed(now, zone)
        if (occurrence.allday) return shifted(occurrence, days, true).copy(replaced = named)
        val own = LocalDateTime.ofInstant(Instant.ofEpochSecond(occurrence.start), zone)
        val begins = CalendarsMapping.placed(own.plusSeconds(ChronoUnit.SECONDS.between(was, now)), zone)
        return occurrence.copy(start = begins, finish = begins + occurrence.finish - occurrence.start, replaced = named)
    }

    /** How many series moves have been drawn, which gives each its own [Instance.mark]. */
    private var marks = 0

    /** The moves being written, in the order they were made. */
    private val previews = mutableListOf<Preview>()

    /** The occurrences as the server last listed them, before [previews] are laid over them. */
    private var arrived: List<Instance> = emptyList()

    /** How many listings of the range have been asked for. */
    private var reads = 0

    /** [instances] with every move still being written laid over them, in drawing order. */
    private fun overlaid(instances: List<Instance>): List<Instance> =
        ordered(distinct(previews.fold(instances) { shown, preview -> preview.over(shown) }))

    /**
     * A listing has landed: what the server listed, with the moves still
     * being written drawn over it. With [read], the listing it was, a move
     * written before that listing was asked for is in it, and lets go.
     */
    private fun land(instances: List<Instance>, read: Int? = null): List<Instance> {
        arrived = instances
        if (read != null) previews.removeAll { preview -> preview.written && read > preview.since }
        return overlaid(instances)
    }

    /**
     * The occurrences a move covers drawn where it puts them, from the drop,
     * until its write settles: the grid lets go of the dragged block there,
     * and [rewriting] reads the stored event before it writes, so until the
     * range is read again the old place would show. [place] gives an
     * occurrence as the move leaves it. Each carries the identity the server
     * will give it, so a second drag before the range is read again finds it:
     * "This event" on a series makes an override of the occurrence it was,
     * and "This and following" and "All events" give the occurrences a place
     * in the series that only a fresh listing names, so they are read-only
     * until it comes. Those carry the place the save gives them, an
     * override's moved by as far as its start moved, as the save moves its
     * `RECURRENCE-ID`, and a [Instance.mark] of the move's own, so none is
     * taken for an occurrence the move leaves, such as one before a cut that
     * holds the place it moves onto.
     */
    private fun preview(instance: Instance, scope: Scope, place: (Instance) -> Instance): Preview {
        val covers = { occurrence: Instance -> takes(instance, scope, occurrence) }
        val state = _uiState.value
        val mark = "${instance.event}:moved:${++marks}"
        // The reading the listing gives is of the start it lists, which one
        // moved off it no longer has, nor one of a series' taken on its own,
        // which is written where it is drawn.
        val put = { occurrence: Instance ->
            place(occurrence).let { moved ->
                val stays = moved.start == occurrence.start && (occurrence.exception || !occurrence.recurring)
                if (stays) moved else moved.copy(reading = null)
            }
        }
        // Where the write puts an occurrence the move does not draw there, or
        // none, once the stored event is read (land).
        var landing: ((Instance, Instance) -> Instance?)? = null
        val carried = { occurrence: Instance ->
            val drawn = put(occurrence).let { moved ->
                moved.copy(
                    readonly = true,
                    mark = mark,
                    // Where its place names its occurrence anew ([beside]), as named.
                    replaced = occurrence.replaced?.let { key -> if (moved.replaced != key) moved.replaced else key + moved.start - occurrence.start },
                )
            }
            landing.let { if (it == null) drawn else it(occurrence, drawn) }
        }
        // An event that does not repeat has the one occurrence, which moves.
        val moving = if (instance.recurring) (state.instances.filter(covers) + instance).distinctBy { it.occurrence } else listOf(instance)
        val draw = {
            moving.mapNotNull { occurrence ->
                when {
                    !instance.recurring -> put(occurrence)
                    scope == Scope.ONE -> put(occurrence).copy(exception = true, replaced = occurrence.occurrence)
                    else -> carried(occurrence)
                }
            }
        }
        val placed = draw()
        // A drag of an occurrence an earlier move drew goes on hiding what
        // that move covered, which shows again if that move fails first. The
        // occurrence is known by its identity: "This event" may have drawn
        // one onto another occurrence's start, which is not the one it drew.
        val earlier = previews.filter { preview ->
            preview.placed.any { drawn -> drawn.identity == instance.identity }
        }
        val shown = Preview(
            covers = covers,
            placed = placed,
            // The whole series, or this occurrence and those after it, moves
            // the occurrences no listing held at the drop as well.
            place = if (instance.recurring && scope != Scope.ONE) carried else null,
            known = (moving + placed).map { occurrence -> occurrence.event to occurrence.occurrence }.toSet(),
            hides = { occurrence -> earlier.any { preview -> preview.covers(occurrence) || preview.hides(occurrence) } },
        )
        shown.land = { next ->
            landing = next
            shown.placed = draw()
            shown.known += shown.placed.map { occurrence -> occurrence.event to occurrence.occurrence }
            _uiState.value = _uiState.value.copy(instances = overlaid(arrived))
        }
        previews += shown
        _uiState.value = state.copy(instances = overlaid(arrived))
        return shown
    }

    /**
     * An occurrence moved [days] days: an all-day one by whole days, a timed
     * one by its wall-clock days in the zone each end was written in, but for
     * one written in UTC, which moves by the user's clock ([regional]) and
     * keeps the time of day it is drawn at. With [series], as a series moved
     * whole or from one occurrence on moves it: by the clock it repeats on,
     * [clock] where known, which an override written on another moves on too,
     * else its own, UTC too. One the listing gives the reading its zone skips
     * ([Instance.reading]) moves from that reading, as it is written, where it
     * moves on its own clock, but for one of a series' taken on its own, which
     * is written where it is drawn. Its end follows its start by its length in
     * elapsed time, as the write moves it ([advanced]).
     */
    private fun shifted(occurrence: Instance, days: Long, series: Boolean = false, clock: ZoneId? = null): Instance {
        if (occurrence.allday) {
            return occurrence.copy(
                start = occurrence.start + days * 86_400,
                finish = occurrence.finish + days * 86_400,
                date = occurrence.date?.let { runCatching { LocalDate.parse(it).plusDays(days).toString() }.getOrNull() },
            )
        }
        val own = zoneOf(occurrence.zone?.start, zone)
        val on = clock?.takeIf { series } ?: own
        val stated = if ((series || occurrence.exception || !occurrence.recurring) && Zones.same(on.id, own.id)) stated(occurrence.reading) else null
        val start = if (stated != null) {
            CalendarsMapping.placed(stated.plusDays(days), own)
        } else {
            stepped(occurrence.start, days, if (series) on else zoneOf(regional(occurrence.zone?.start), zone))
        }
        return occurrence.copy(start = start, finish = start + occurrence.finish - occurrence.start)
    }

    /**
     * Rewrites the stored event for a drag. The event is read first: a move
     * rewrites the same component the editor would, so a series keeps its
     * rule and an override keeps being an override. The draft a [change]
     * starts from is the whole series' master, one occurrence's own override
     * or, failing one, the master moved onto the occurrence, so a change by
     * a day or an hour lands where the occurrence is rather than where the
     * series began. Every write says what it did, with a way back. [shown]
     * is the move's preview, which stands until the write settles.
     */
    private fun rewrite(instance: Instance, scope: Scope, shown: Preview?, change: (EventForm, EventForm) -> EventForm) {
        viewModelScope.launch {
            val written = writing.withLock {
                rewriting(instance, scope, change, { landing -> shown?.land?.invoke(landing) }) { made ->
                    // From the answer on, a listing asked for holds the move,
                    // and the events it made: the write's own announcement
                    // asks for one at once.
                    shown?.since = reads
                    shown?.made = made
                }
            }
            settle(shown, written)
            if (!written) load(reset = false)
        }
    }

    /**
     * A move's write has settled. Written, its preview stands until a
     * listing asked for since lands, so nothing snaps back meanwhile; not,
     * it goes at once, and the occurrences show where the server last listed
     * them, whether or not the range can be read again.
     */
    private fun settle(shown: Preview?, written: Boolean) {
        shown ?: return
        if (written) {
            shown.written = true
        } else {
            previews.remove(shown)
            _uiState.value = _uiState.value.copy(instances = overlaid(arrived))
        }
    }

    /**
     * Whether the move was written; a write announces itself, which reads the
     * range again. [answered] is told the moment the server answers, before
     * the write announces itself, with the events the write made of what the
     * move took besides the one moved.
     */
    private suspend fun rewriting(
        instance: Instance,
        scope: Scope,
        change: (EventForm, EventForm) -> EventForm,
        land: ((Instance, Instance) -> Instance?) -> Unit,
        answered: (Set<String>) -> Unit,
    ): Boolean {
        try {
            val event = repository.getEvent(instance.event)
            val master = event.master() ?: return false
            val user = zone.id
            // The occurrence as the server lists it, an override's the one it
            // replaces, and as the event's tree names it.
            val moment = instance.occurrence
            // An all-day one by the date the listing gives it, which its
            // start does not read on where the clocks skip that whole day;
            // an override's own date is not the one it replaces.
            val key = named(event.components, moment, user, instance.date.takeIf { instance.occurrence == instance.start })
            val override = event.overrides().firstOrNull { matches(it, key, user) }
            // The occurrence as the series has it, at its reading there, as
            // the editor opens it, and the occurrence dragged so, its own
            // override where it has one: a move of the series is measured
            // from the one dragged. The listing gives that reading where the
            // zone skips the one its start reads; an override's is its own
            // start's.
            val given = instance.reading.takeIf { !instance.exception }
            // One no override names that an override for this and future
            // occurrences governs was drawn from that override, at the
            // place the listing gave it ([Instance.governor]): it is dragged
            // from there, as the editor opens it ([governing]), so "This
            // event" writes the override's details where it was dropped,
            // "This and following" goes on from them, and the whole series
            // moves as far as the drag, not by the override's offset too.
            val governed = instance.governor?.takeIf { override == null }?.let { governor ->
                val named = named(event.components, governor, user)
                event.overrides().firstOrNull { matches(it, named, user) }
            }?.let { ruling ->
                val listed = if (instance.allday) {
                    instance.date?.let { day -> runCatching { LocalDate.parse(day).atStartOfDay(ZoneOffset.UTC).toEpochSecond() }.getOrNull() } ?: key
                } else {
                    instance.start
                }
                governing(ruling, master, key, listed, user)
            }
            val placed = governed ?: drafted(master, key, user, given)
            // An override's own, which knows the occurrence it replaces, whose
            // month move a series' move by months follows ([dropped]), read as
            // its RECURRENCE-ID is written.
            val opened = override?.let { draft(it, user).copy(occurrence = key, slot = CalendarsMapping.reading(it.property("RECURRENCE-ID"))) } ?: placed
            val restore: suspend (String) -> Unit = { etag ->
                repository.updateEvent(event.id, etag, null, event.components)
            }

            // This occurrence and the ones after it: the series is cut
            // there. The first occurrence has nothing before it, so that
            // is the whole series. It moves from the series' reading of it,
            // as the editor opens it, so a day-drag of one the clocks skip
            // keeps the series' time of day.
            var chosen = scope
            if (chosen == Scope.FOLLOWING && event.recurring) {
                val halves = split(event.components, change(placed, opened), key, user, given, governed?.start)
                if (halves != null) {
                    landed(land, master, halves.second.first(), key, user, given)
                    val (kept, following) = repository.splitEvent(
                        event.id,
                        event.etag,
                        moment,
                        halves.first,
                        halves.second,
                    ) { (_, made) -> answered(setOf(made.id) - event.id) }
                    undo = {
                        repository.deleteEvent(following.id, following.etag)
                        restore(kept.etag)
                    }
                    _events.tryEmit(CalendarEvent.Moved)
                    return true
                }
                chosen = Scope.ALL
            }

            val base = when {
                chosen == Scope.ALL || !event.recurring -> draft(master, user)
                override != null -> draft(override, user)
                governed != null -> governed
                else -> draft(master, user, key)
            }
            val form = change(base, opened).copy(occurrence = if (chosen == Scope.ONE) key else 0)
            val components = components(form, event.components, if (event.recurring) chosen else Scope.ALL, user, given)
            if (event.recurring && chosen == Scope.ALL) landed(land, master, components.first(), Long.MIN_VALUE, user, span = form.span)
            // Rewritten in place, the event keeps its id.
            val written = repository.updateEvent(event.id, event.etag, null, components) { answered(emptySet()) }
            undo = { restore(written.etag) }
            _events.tryEmit(CalendarEvent.Moved)
            return true
        } catch (_: EventChangedException) {
            _events.tryEmit(CalendarEvent.Changed)
        } catch (_: Immovable) {
            // The series' repeat cannot carry the move: nothing is written,
            // and the occurrences go back where they were.
            _events.tryEmit(CalendarEvent.Refused)
        } catch (e: Exception) {
            _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
        }
        return false
    }

    /**
     * Draws the occurrences of [master]'s series a move covers from [from] on
     * where the series written as [series] puts them ([landings]), where that
     * is not as far on as the move draws them: on the days a turned ordinal
     * weekday gives them, or none where the month has no such weekday, and
     * after a cut at a date listed at another time of day than the series',
     * at the series' new time of day. An override is drawn beside the
     * occurrence it replaces, as far on as that lands, as the write moves it.
     * [given] is the reading the listing gives the occurrence cut at; [span],
     * how the occurrences move where a move by months set the series' start
     * ([EventForm.span]).
     */
    private fun landed(
        land: ((Instance, Instance) -> Instance?) -> Unit,
        master: EventComponent,
        series: EventComponent,
        from: Long,
        user: String,
        given: String? = null,
        span: Span? = null,
    ) {
        val lands = landings(master, series, from, user, given, span) ?: return
        val clock = { component: EventComponent -> zoneOf(component.property("DTSTART")?.let { CalendarsMapping.zone(it, user) } ?: user, zone) }
        val whole = { component: EventComponent -> component.property("DTSTART")?.let { CalendarsMapping.date(it) } == true }
        // The clock the series repeated on, and repeats on: the user's for one
        // all day, whose timed values the write reads and writes on it.
        val source = if (whole(master)) zone else clock(master)
        val target = if (whole(series)) zone else clock(series)
        land { occurrence, moved ->
            val replaced = occurrence.replaced?.takeIf { occurrence.exception }
            // A day at its midnight, the listing giving an all-day one at the
            // user's; a time on the clock the series repeated on, as the
            // listing gives it where that clock skips the one its instant
            // reads.
            val day = { seconds: Long -> Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().atStartOfDay() }
            val reading = { seconds: Long, listed: String? ->
                stated(listed)?.takeIf { CalendarsMapping.placed(it, source) == seconds }
                    ?: LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), source)
            }
            val dated = occurrence.date?.takeIf { occurrence.allday }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val own = dated?.atStartOfDay() ?: if (occurrence.allday) day(occurrence.start) else reading(occurrence.start, occurrence.reading)
            // The occurrence it replaces, in the series' form.
            // As its RECURRENCE-ID reads, which may be one the clocks skip,
            // as the series gives it, not as its instant reads.
            val was = replaced?.let { if (whole(master)) day(it) else opening(master, it, user).start ?: reading(it, null) } ?: own
            val now = lands(was) ?: return@land null
            // The occurrence it replaces where the listing will give it: an
            // all-day series' at its day's midnight on the user's clock.
            val named = replaced?.let { CalendarsMapping.placed(now, target) }
            if (moved.allday) {
                // An all-day override by the whole days its occurrence's day moves.
                val at = own.plusDays(ChronoUnit.DAYS.between(was.toLocalDate(), now.toLocalDate()))
                val begins = CalendarsMapping.placed(at.toLocalDate().atStartOfDay(), zone)
                return@land moved.copy(
                    date = at.toLocalDate().toString(),
                    start = begins,
                    finish = begins + moved.finish - moved.start,
                    replaced = named ?: moved.replaced,
                )
            }
            // A timed one as far on as the occurrence it replaces lands.
            val begins = CalendarsMapping.placed(own.plusSeconds(ChronoUnit.SECONDS.between(was, now)), target)
            moved.copy(
                start = begins,
                finish = begins + moved.finish - moved.start,
                replaced = named ?: moved.replaced,
            )
        }
    }

    /** Puts the last move back: a split's new event goes, and the old one is restored. */
    fun undo() {
        val restore = undo ?: return
        undo = null
        viewModelScope.launch {
            try {
                writing.withLock { restore() }
            } catch (_: EventChangedException) {
                _events.tryEmit(CalendarEvent.Changed)
            } catch (e: Exception) {
                _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
            }
        }
    }

    /** Puts back what the editor last deleted, as its Undo asks. */
    fun restore() {
        val back = repository.restoring() ?: return
        viewModelScope.launch {
            try {
                back()
            } catch (_: EventChangedException) {
                _events.tryEmit(CalendarEvent.Changed)
            } catch (e: Exception) {
                _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
            }
        }
    }

    /** One call whose only outcome that matters is whether it failed. */
    private val _working = MutableStateFlow(false)

    /** Whether the calendar action a dialog waits on is under way; the dialog stays open until it succeeds. */
    val working: StateFlow<Boolean> = _working.asStateFlow()

    /**
     * Runs a calendar action, saying what it did when it succeeds, which
     * [request] answers with, and then [done]; a failure says why and leaves
     * the dialog open to try again.
     */
    private fun act(done: () -> Unit, request: suspend () -> Int) {
        if (_working.value) return
        viewModelScope.launch {
            _working.value = true
            try {
                _events.tryEmit(CalendarEvent.Done(request()))
                done()
            } catch (e: Exception) {
                _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
            } finally {
                _working.value = false
            }
        }
    }

    // ---- the ICS link ----

    private val _link = MutableStateFlow(LinkState())

    /** The calendar's ICS address, while its dialog is open. */
    val link: StateFlow<LinkState> = _link.asStateFlow()

    /**
     * Asks for the calendar's ICS address. The first call mints it and it is
     * shown once; later calls only say one exists, until [regenerate] revokes
     * the old address and mints another.
     */
    fun openLink(calendar: String, regenerate: Boolean = false) {
        if (_link.value.busy) return
        if (!regenerate && _link.value.calendar == calendar) return
        // A replace keeps the "already issued" state it started from, so a
        // failed one leaves the address, and its Replace, as they were.
        val issued = _link.value.calendar == calendar && _link.value.exists
        viewModelScope.launch {
            _link.value = LinkState(calendar = calendar, busy = true, exists = issued)
            try {
                val answer = repository.link(calendar, regenerate)
                val base = server()
                _link.value = LinkState(
                    calendar = calendar,
                    url = answer.token.takeIf { it.isNotBlank() }
                        ?.let { "$base${answer.path}?token=$it" },
                    exists = answer.exists || answer.token.isNotBlank(),
                )
            } catch (e: Exception) {
                _link.value = LinkState(calendar = calendar, exists = issued)
                _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
            }
        }
    }

    fun closeLink() {
        _link.value = LinkState()
    }

    /** The server the link's address is built on, as the session holds it. */
    private suspend fun server(): String = viewer.server().trimEnd('/')

    // ---- importing and exporting ----

    private val _importing = MutableStateFlow<Tally?>(null)

    /** The import under way, just finished, or failed, while its dialog is open. */
    val importing: StateFlow<Tally?> = _importing.asStateFlow()

    private val importTracker = UploadTracker()

    /** The file of the import's first round, while it goes up. */
    val importUpload: StateFlow<Upload?> = importTracker.state

    /** The staged copy of a file whose import failed, kept while its dialog offers to try again. */
    private var retained: File? = null

    /**
     * Imports the iCalendar file at [uri] into [calendar], round by round,
     * the dialog following each. The file is copied into the cache first, so
     * the first round uploads from a copy the picker's grant cannot take
     * away. A failure keeps the dialog open on what went wrong, as the web's
     * does, with the copy kept to [retryImport]; the events any round wrote
     * are shown whether the import finished or not.
     */
    fun import(calendar: Calendar, uri: Uri) {
        if (_importing.value != null) return
        _importing.value = Tally(calendar = calendar.id, name = calendar.name)
        viewModelScope.launch {
            // The name it is staged under when its provider gives none.
            val file = catching { repository.stageFile(uri, "calendar.ics") }.getOrNull()
            if (file == null) {
                _importing.value = null
                _events.tryEmit(CalendarEvent.Unreadable)
                return@launch
            }
            transfer(file)
        }
    }

    /**
     * Imports a failed file again from its start. What the failed try wrote
     * is in the calendar already, so it counts as skipped rather than twice.
     */
    fun retryImport() {
        val failed = _importing.value ?: return
        val file = retained ?: return
        if (failed.error == null) return
        retained = null
        _importing.value = Tally(calendar = failed.calendar, name = failed.name)
        viewModelScope.launch { transfer(file) }
    }

    /** Runs the import the dialog shows, from [file], then redraws. */
    private suspend fun transfer(file: File) {
        val start = _importing.value ?: return
        var kept = false
        try {
            rounds(
                file,
                start,
                round = { part, staged, offset ->
                    if (part == null) {
                        repository.importRound(start.calendar, null, staged, offset)
                    } else {
                        importTracker.track {
                            repository.importRound(start.calendar, part, staged, offset, importTracker)
                        }
                    }
                },
                progress = { _importing.value = it },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            retained = file
            kept = true
            _importing.value = (_importing.value ?: start).copy(error = e.toMochiError())
        } finally {
            if (!kept) withContext(NonCancellable) { repository.discardStaged(listOf(file)) }
        }
        load(refreshing = true, reset = false)
    }

    /** Closes a finished or failed import's dialog, letting go of a failed file's copy. */
    fun closeImport() {
        val tally = _importing.value ?: return
        if (!tally.finished && tally.error == null) return
        _importing.value = null
        retained?.let { file ->
            retained = null
            viewModelScope.launch { withContext(NonCancellable) { repository.discardStaged(listOf(file)) } }
        }
    }

    /** The export fetched and waiting for the user to say where it goes. */
    private var exported: PendingExport? = null

    /**
     * Fetches [calendar] as an iCalendar file, then asks where to save it,
     * offering the calendar's name. Fetched first, so a refusal is said
     * before the user has chosen a place for a file that will not come.
     */
    fun export(calendar: Calendar) {
        viewModelScope.launch {
            try {
                val text = repository.exportCalendar(calendar.id)
                val pending = PendingExport(repository.exportDisplayName(calendar.name, "ics"), Icalendar.TYPE, text)
                exported = pending
                _events.tryEmit(CalendarEvent.Save(pending.suggestedName))
            } catch (e: Exception) {
                _events.tryEmit(CalendarEvent.Failed(e.toMochiError()))
            }
        }
    }

    /** Writes the waiting export to [uri], or drops it when the user chose nowhere. */
    fun save(uri: Uri?) {
        val pending = exported ?: return
        exported = null
        if (uri == null) return
        viewModelScope.launch {
            _events.tryEmit(CalendarEvent.Exported(repository.saveTextFile(uri, pending.content.orEmpty())))
        }
    }

    // ---- new events ----

    /**
     * Where a new event with no time of its own starts, in epoch seconds: on
     * [day] when a day cell was tapped; in the list on the day it has scrolled
     * to, as its title names; elsewhere on today while the view shows it, as
     * the web's does, and otherwise on the day the user last chose.
     */
    fun creation(day: LocalDate? = null, state: CalendarUiState = _uiState.value): Long {
        val now = ZonedDateTime.now(zone)
        val today = now.toLocalDate()
        val chosen = day ?: when (state.view) {
            CalendarsSection.LIST -> state.listed ?: state.focus
            else -> today.takeIf { shows(it, state) } ?: state.focus
        }
        return CalendarsMapping.placed(defaultStart(chosen, today, now.toLocalTime(), state.preferences.hours), zone)
    }

    /** Whether the view draws [day]: a week only the days it shows, a month its whole grid. */
    fun shows(day: LocalDate, state: CalendarUiState = _uiState.value): Boolean {
        if (state.view == CalendarsSection.WEEK) return day in days(state)
        val (from, until) = range(state)
        return CalendarsMapping.placed(day.atStartOfDay(), zone) in from until until
    }

    // ---- ranges ----

    /**
     * The half-open range the current view covers, as epoch seconds in the
     * user's zone. A month view draws six whole weeks, so its range is the
     * grid's rather than the month's.
     */
    fun range(state: CalendarUiState = _uiState.value): Pair<Long, Long> {
        val start: LocalDate
        val days: Long
        when (state.view) {
            CalendarsSection.DAY -> {
                start = state.anchor
                days = 1
            }
            CalendarsSection.WEEK -> {
                start = week(state.anchor)
                days = 7
            }
            CalendarsSection.MULTIWEEK -> {
                start = week(state.anchor).minusWeeks(state.preferences.multiweek.previous.toLong())
                days = 7L * state.preferences.multiweek.weeks
            }
            CalendarsSection.MONTH -> {
                start = week(state.anchor.withDayOfMonth(1))
                days = 42
            }
            // The list view opens on the anchor day and pages on from there.
            else -> {
                start = state.anchor
                days = PAGE
            }
        }
        // Each day begins at its midnight, placed where the server and the
        // web client place it when the clocks skip or read it twice.
        val from = CalendarsMapping.placed(start.atStartOfDay(), zone)
        val until = CalendarsMapping.placed(start.plusDays(days).atStartOfDay(), zone)
        return from to until
    }

    /** The first day of the week [date] falls in, by the user's week start. */
    fun week(date: LocalDate): LocalDate {
        // DayOfWeek counts Monday 1 to Sunday 7; the preference counts Sunday
        // 0 to Saturday 6, which is how the server's work days are indexed.
        val current = date.dayOfWeek.value % 7
        val back = ((current - weekStart) + 7) % 7
        return date.minusDays(back.toLong())
    }

    /** The days the week view draws: the anchor's week, less the days off in a work week. */
    fun days(state: CalendarUiState = _uiState.value): List<LocalDate> {
        val start = week(state.anchor)
        return (0 until 7).map { offset -> start.plusDays(offset.toLong()) }
            .filter { day ->
                !state.workweek || state.preferences.days.contains(day.dayOfWeek.value % 7)
            }
            .ifEmpty { listOf(state.anchor) }
    }

    /**
     * The first day the view shows, whose month the toolbar names while the
     * date panel is closed. The month view names its own month rather than
     * the previous month's days that lead its grid.
     */
    fun first(state: CalendarUiState = _uiState.value): LocalDate = when (state.view) {
        CalendarsSection.WEEK -> days(state).first()
        CalendarsSection.MULTIWEEK -> weeks(state).first()
        CalendarsSection.MONTH -> state.anchor.withDayOfMonth(1)
        else -> state.anchor
    }

    /** The first day of each week the view draws, in order. */
    fun weeks(state: CalendarUiState = _uiState.value): List<LocalDate> = when (state.view) {
        CalendarsSection.WEEK -> listOf(week(state.anchor))
        CalendarsSection.MULTIWEEK -> {
            val first = week(state.anchor).minusWeeks(state.preferences.multiweek.previous.toLong())
            (0 until state.preferences.multiweek.weeks).map { first.plusWeeks(it.toLong()) }
        }
        CalendarsSection.MONTH -> {
            val first = week(state.anchor.withDayOfMonth(1))
            (0 until 6).map { first.plusWeeks(it.toLong()) }
        }
        else -> listOf(week(state.anchor))
    }

    /**
     * The day an occurrence belongs to: an all-day one's own date, a timed
     * one's start day in the user's zone, or in its own zone when the views
     * show events in theirs.
     */
    fun day(instance: Instance): LocalDate = when {
        instance.date != null -> runCatching { LocalDate.parse(instance.date) }
            .getOrElse { days(instance, zone, zones).first }
        else -> days(instance, zone, zones).first
    }

    /**
     * The day the moment [seconds] falls on, read in the zone [named] when it
     * names one the platform knows, else in the user's.
     */
    fun day(seconds: Long, named: String?): LocalDate =
        Instant.ofEpochSecond(seconds).atZone(zoneOf(named, zone)).toLocalDate()

    /** The last day an occurrence covers, for a chip stretched across days. */
    fun finish(instance: Instance): LocalDate {
        if (instance.date != null) return last(day(instance), instance.start, instance.finish)
        return days(instance, zone, zones).second
    }

    /** The block a timed occurrence puts on [day], null when it does not touch the day. */
    fun cut(instance: Instance, day: LocalDate): Cut? = cut(instance, day, zone, zones)

    /** Whether an occurrence is over, which the views draw faded. */
    fun past(instance: Instance): Boolean =
        past(instance, finish(instance), Instant.now().epochSecond, LocalDate.now(zone))

    /** Whether an occurrence touches [day], a multi-day one on every day it spans. */
    fun covers(instance: Instance, day: LocalDate): Boolean {
        val from = day(instance)
        val until = finish(instance)
        return !day.isBefore(from) && !day.isAfter(until)
    }

    /**
     * Opens the day view on a date, from a column heading or a month cell. A
     * date the day view already shows is left as it is, unread again.
     */
    fun open(date: LocalDate) {
        val state = _uiState.value
        if (state.view == CalendarsSection.DAY && state.anchor == date) {
            return
        }
        _uiState.value = _uiState.value.copy(
            anchor = date,
            focus = date,
            view = CalendarsSection.DAY,
            search = "",
        )
        remember(CalendarsSection.DAY)
        share(CalendarsSection.DAY)
        load()
    }

    /** The zone the screen draws in, for the views' own arithmetic. */
    fun timezone(): ZoneId = zone

    /** Whether the views show each event in its own zones, for their clock text. */
    fun zones(): Boolean = zones

    /** The first day of the week, for the views' column headers. */
    fun start(): Int = weekStart
}

/**
 * The anchor [direction] steps forward (positive) or back (negative) by the
 * view's own unit, as a swipe pages it. The multiweek view steps a week at a
 * time, so its span slides a row rather than jumping its length; the list
 * view, which pages as the reader scrolls, counts in months. A month's step
 * lands on its 1st, as the web's does, so the list opens on the month's first
 * day rather than a day carried over from the last one.
 */
fun step(view: String, anchor: LocalDate, direction: Int): LocalDate = when (view) {
    CalendarsSection.DAY -> anchor.plusDays(direction.toLong())
    CalendarsSection.WEEK, CalendarsSection.MULTIWEEK -> anchor.plusWeeks(direction.toLong())
    else -> anchor.withDayOfMonth(1).plusMonths(direction.toLong())
}

/**
 * How many of the view's own steps [to] lies from [from], the inverse of
 * [step]: days in the day view, weeks in the week and multiweek views, and
 * months otherwise. [week] gives the first day of a date's week, so two days
 * of the same week are no steps apart.
 */
fun steps(
    view: String,
    from: LocalDate,
    to: LocalDate,
    week: (LocalDate) -> LocalDate,
): Int = when (view) {
    CalendarsSection.DAY -> ChronoUnit.DAYS.between(from, to)
    CalendarsSection.WEEK, CalendarsSection.MULTIWEEK ->
        ChronoUnit.WEEKS.between(week(from), week(to))
    else -> ChronoUnit.MONTHS.between(from.withDayOfMonth(1), to.withDayOfMonth(1))
}.toInt()

/**
 * The last day an all-day occurrence covers: its date plus its whole days less
 * one. By the date and the day count rather than the finish instant, so a
 * device in another zone than the server expanded in does not draw it a day
 * out.
 */
fun last(date: LocalDate, start: Long, finish: Long): LocalDate =
    date.plusDays(maxOf(1L, Math.round((finish - start) / 86400.0)) - 1)

/**
 * The occurrence of [event] a reminder's link names among [instances]: the
 * one at [occurrence], its place in the series, which for an override is
 * the occurrence it replaces, though "This event" may have moved it onto
 * another occurrence's start. A link written before named it by its start,
 * which is looked for when nothing has that place.
 */
fun reminded(instances: List<Instance>, event: String, occurrence: Long): Instance? =
    instances.firstOrNull { it.identity == event to occurrence }
        ?: instances.firstOrNull { it.event == event && it.start == occurrence }

/**
 * Whether an occurrence is over: a timed one once its finish, epoch seconds,
 * is before [now], and an all-day one once its [last] day is before [today].
 * A timed one with no length is over once its start is.
 */
fun past(instance: Instance, last: LocalDate, now: Long, today: LocalDate): Boolean =
    if (instance.allday) last.isBefore(today) else maxOf(instance.start, instance.finish) < now
