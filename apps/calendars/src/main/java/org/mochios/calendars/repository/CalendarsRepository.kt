// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.repository

import android.content.Context
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.mochios.android.api.ApiError
import org.mochios.android.api.ApiException
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrap
import org.mochios.android.api.unwrapRaw
import org.mochios.android.files.FileRepository
import org.mochios.android.files.FileStore
import org.mochios.android.files.UploadTracker
import org.mochios.android.launcher.Shortcuts
import org.mochios.android.sync.EventComponent
import org.mochios.calendars.api.CalendarsApi
import org.mochios.calendars.api.EventCreateRequest
import org.mochios.calendars.api.EventUpdateRequest
import org.mochios.calendars.api.EventsBatchRequest
import org.mochios.calendars.api.MenuApi
import org.mochios.calendars.api.MoveRequest
import org.mochios.calendars.api.PreferencesRequest
import org.mochios.calendars.api.SaveRequest
import org.mochios.calendars.model.AccountsResponse
import org.mochios.calendars.model.Calendar
import org.mochios.calendars.model.CalendarAccount
import org.mochios.calendars.model.TokenResponse
import org.mochios.calendars.model.TokensResponse
import org.mochios.calendars.model.Event
import org.mochios.calendars.model.EventDraft
import org.mochios.calendars.model.Governing
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.InstancesResponse
import org.mochios.calendars.model.LinkResponse
import org.mochios.calendars.model.MoveResponse
import org.mochios.calendars.model.OpenResponse
import org.mochios.calendars.model.Preferences
import org.mochios.calendars.model.GrantResponse
import org.mochios.calendars.model.ImportResponse
import org.mochios.calendars.model.PollResponse
import org.mochios.calendars.model.RemoteCalendar
import org.mochios.calendars.model.SaveResponse
import org.mochios.calendars.ui.calendar.Bounds
import org.mochios.calendars.ui.calendar.Icalendar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Parsed body of a `permission_required` 403 from `-/calendars/subscribe`. */
private data class PermissionRequiredBody(
    val app: String? = null,
    val error: String? = null,
    val permission: String? = null,
)

/**
 * `-/calendars/subscribe` answered `permission_required`: [app] must be
 * granted [permission] — fetching from the URL's host — before the server
 * will subscribe.
 */
class PermissionRequiredException(
    val app: String,
    val permission: String,
) : Exception("permission_required: $permission")

/** The server changed the event since the phone's copy was read (412). */
class EventChangedException : Exception("event changed on the server")

/**
 * Everything the calendars screens call. Keeps the calendar list cached, so
 * the drawer on one screen and the views on another read the same rows, and
 * announces every change through [calendarsChanged] so a screen that did not
 * make it reloads.
 */
@Singleton
class CalendarsRepository @Inject constructor(
    private val api: CalendarsApi,
    private val menuApi: MenuApi,
    fileStore: FileStore,
    @param:ApplicationContext private val context: Context,
) : FileRepository(fileStore) {

    private val _calendarsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    /** Fires when a calendar is created, renamed, recoloured, subscribed or deleted. */
    val calendarsChanged: SharedFlow<Unit> = _calendarsChanged.asSharedFlow()

    private val _eventsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    /** Fires when an event is created, changed or deleted from this client. */
    val eventsChanged: SharedFlow<Unit> = _eventsChanged.asSharedFlow()

    /** Writes the values `-/events/open` takes as JSON in its query. */
    private val gson = Gson()

    // ---- calendars ----

    /** The user's calendars, which those pinned to the home screen are brought into line with. */
    suspend fun listCalendars(): List<Calendar> = call {
        api.listCalendars().unwrap().calendars
    }.also { calendars ->
        Shortcuts.reconcile(context, "calendars", Shortcuts.paths(calendars, { it.name }) { listOf(Calendar.path(it.id)) })
    }

    suspend fun createCalendar(name: String, colour: String): Calendar = call {
        api.createCalendar(name, colour).unwrap().calendar
    }.also { announce() }

    suspend fun renameCalendar(calendar: String, name: String): Calendar = call {
        api.renameCalendar(calendar, name).unwrap().calendar
    }.also { announce() }

    suspend fun recolourCalendar(calendar: String, colour: String): Calendar = call {
        api.recolourCalendar(calendar, colour).unwrap().calendar
    }.also { announce() }

    suspend fun deleteCalendar(calendar: String) {
        call { api.deleteCalendar(calendar).unwrap() }
        announce()
    }

    /**
     * Subscribes to an external calendar. The server asks for consent to
     * fetch from the URL's host the first time, which arrives as a
     * `permission_required` 403 and is raised as [PermissionRequiredException]
     * so the caller can offer to grant it and try again.
     */
    suspend fun subscribeCalendar(url: String, name: String, colour: String): Calendar {
        val response = try {
            api.subscribeCalendar(url, name, colour)
        } catch (e: Exception) {
            throw e.toMochiError()
        }
        if (response.isSuccessful) {
            val calendar = response.body()?.data?.calendar ?: throw MochiError.Unknown()
            announce()
            return calendar
        }
        val body = response.errorBody()?.string()
        if (response.code() == 403 && !body.isNullOrBlank()) {
            val required = runCatching {
                Gson().fromJson(body, PermissionRequiredBody::class.java)
            }.getOrNull()
            if (required?.error == "permission_required" &&
                !required.app.isNullOrEmpty() && !required.permission.isNullOrEmpty()
            ) {
                throw PermissionRequiredException(required.app, required.permission)
            }
        }
        val trimmed = body?.trimStart()
        val error = if (!trimmed.isNullOrEmpty() && trimmed.startsWith("{")) {
            runCatching { Gson().fromJson(trimmed, ApiError::class.java) }.getOrNull()
        } else {
            null
        }
        throw error?.let { ApiException(response.code(), it).toMochiError() } ?: MochiError.NetworkError()
    }

    /**
     * The connected accounts a calendar can be linked through, with the
     * capabilities each holds now, and the providers the server can grant a
     * new account from.
     */
    suspend fun listAccounts(): AccountsResponse = call {
        api.listAccounts().unwrap()
    }

    /**
     * Connects an account a calendar can be linked through: an Apple ID with
     * an app-specific password, or a CalDAV server with a login. [url] is the
     * server's address, empty for Apple, and [label] what the account is
     * called here, empty for none. The server tries the account against its
     * own server before keeping it, so a wrong password is refused here.
     */
    suspend fun addAccount(
        type: String,
        url: String,
        username: String,
        password: String,
        label: String,
    ): CalendarAccount = call {
        api.addAccount(type, url, username, password, label).unwrap().account
    }

    /** The calendars an account's server offers, to link one of. */
    suspend fun remoteCalendars(account: String): List<RemoteCalendar> = call {
        api.remoteCalendars(account).unwrap().calendars
    }

    /**
     * Starts the provider's consent that grants calendar access to [account],
     * or, with none, to whichever account of [provider] the user picks. The
     * consent opens in the system browser and returns on the app's deep link,
     * bound by [challenge], the app's PKCE challenge; the grant lands at the
     * exchange with the verifier.
     */
    suspend fun grant(account: String, provider: String, challenge: String): GrantResponse = call {
        api.grant(account, provider, "/calendars/", "mobile", "mochi", challenge).unwrap()
    }

    /**
     * Links a collection on the account's server as a calendar here. The
     * server pulls its events before answering, so the calendar arrives
     * whole.
     */
    suspend fun linkCalendar(
        account: String,
        collection: String,
        name: String,
        colour: String,
    ): Calendar = call {
        api.linkCalendar(account, collection, name, colour).unwrap().calendar
    }.also { announce() }

    /**
     * Fetches a subscription or syncs a linked calendar now, answering how
     * many events moved.
     */
    /**
     * Sync the linked calendars someone is looking at; the server skips any
     * synced in the last minute. A change is announced, so the screens reload.
     */
    suspend fun refreshCalendars(): Boolean =
        call { api.refreshCalendars().unwrap().changed }.also { if (it) announce() }

    suspend fun pollCalendar(calendar: String): PollResponse = call {
        api.pollCalendar(calendar).unwrap()
    }.also { announce() }

    /**
     * One round of an iCalendar import into [calendar]. The first round
     * uploads [file], which the server stages; each round after it sends no
     * file, only the [staged] id the first answered and the [offset] the last
     * round reached.
     */
    suspend fun importRound(
        calendar: String,
        file: File?,
        staged: String?,
        offset: Int,
        tracker: UploadTracker? = null,
    ): ImportResponse = call {
        api.importCalendar(
            calendar = calendar.toRequestBody(TEXT),
            offset = offset.toString().toRequestBody(TEXT),
            staged = staged?.toRequestBody(TEXT),
            file = file?.let { fileStore.filePart("file", it, Icalendar.TYPE, tracker) },
        ).unwrap()
    }

    /** The whole of [calendar] as iCalendar text: any calendar the user has. */
    suspend fun exportCalendar(calendar: String): String = call {
        api.exportCalendar(calendar).unwrapRaw().string()
    }

    /**
     * Resolve a permission key to its human label. A key the server names
     * with nothing is refused, so no consent dialog opens on a raw code.
     */
    suspend fun permissionName(permission: String): String = call {
        menuApi.permissionName(permission).unwrap().name
    }.ifBlank { throw MochiError.Unknown() }

    /** Grant [app] the given [permission], returning the resulting status. */
    suspend fun grantPermission(app: String, permission: String): String = call {
        menuApi.grantPermission(app, permission).unwrap().status
    }

    // ---- events ----

    /**
     * Every occurrence between [start] and [finish], epoch seconds, in the
     * calendars named; an empty [calendars] means all of them. [timezone] is
     * the IANA zone the phone draws in, so the server reads floating times
     * and day boundaries the way the views do. The second of the pair says
     * the range held more than the server will list.
     */
    suspend fun listEvents(
        start: Long,
        finish: Long,
        calendars: List<String>,
        timezone: String,
    ): Pair<List<Instance>, Boolean> = call {
        val body = api.listEvents(start, finish, calendars.joinToString(","), timezone).unwrap()
        body.instances to body.truncated
    }

    /**
     * Every occurrence between [start] and [finish], as [listEvents] gives
     * them, asked for until none is left out, as the web's list asks. The
     * server cuts an answer at the most one listing holds ([InstancesResponse.full]),
     * when what it left out can fall anywhere in the range, or else at one
     * event's share of the range, the same number of occurrences whatever the
     * range, so a shorter range holds more of the series. A cut range longer
     * than a week is asked for again as two halves, each in turn halved while
     * it is cut, and their answers joined, an occurrence crossing the middle
     * kept once; below a week a range is halved, down to a day, only while
     * its answer is full, so a series dense enough to fill a week's share is
     * not asked for again day by day. The parts are asked for [PARTS] at a
     * time. The second of the pair says a part's own answer is still cut.
     */
    suspend fun wholeEvents(
        start: Long,
        finish: Long,
        calendars: List<String>,
        timezone: String,
    ): Pair<List<Instance>, Boolean> {
        val answer = whole(start, finish, calendars.joinToString(","), timezone, Semaphore(PARTS))
        return answer.instances to answer.truncated
    }

    private suspend fun whole(
        start: Long,
        finish: Long,
        calendars: String,
        timezone: String,
        gate: Semaphore,
    ): InstancesResponse {
        val data = gate.withPermit { call { api.listEvents(start, finish, calendars, timezone).unwrap() } }
        val span = finish - start
        if (!data.truncated || span <= DAY || (span <= WEEK && !data.full)) return data
        val middle = start + span / 2
        val halves = coroutineScope {
            listOf(
                async { whole(start, middle, calendars, timezone, gate) },
                async { whole(middle, finish, calendars, timezone, gate) },
            ).awaitAll()
        }
        return data.copy(
            instances = halves.flatMap { half -> half.instances }.distinctBy { instance -> instance.identity },
            truncated = halves.any { half -> half.truncated },
            full = halves.any { half -> half.full },
        )
    }

    /**
     * Where the named calendars' events begin and end; an empty [calendars]
     * means all of them. The list view pages between these, and pages on
     * regardless when something recurs without an end.
     */
    suspend fun eventBounds(calendars: List<String>): Bounds = call {
        val body = api.eventBounds(calendars.joinToString(",")).unwrap()
        Bounds(body.first, body.last, body.endless)
    }

    suspend fun getEvent(event: String): Event = call { api.getEvent(event).unwrap().event }

    suspend fun batchEvents(events: List<String>): List<Event> = call {
        api.batchEvents(EventsBatchRequest(events)).unwrap().events
    }

    /**
     * The form [event] opens on, as [OpenResponse] gives it with the event:
     * the occurrence at [occurrence], as the listing gives it, where one is
     * named, read as [given] and from [governing] where the listing gives
     * them. With [copy], `one` or `all`, the form a copy of the occurrence,
     * or of the whole series, opens on. [timezone] is the user's.
     */
    suspend fun openEvent(
        event: String,
        timezone: String,
        occurrence: Long? = null,
        given: String? = null,
        governing: Governing? = null,
        copy: String? = null,
    ): OpenResponse = call {
        api.openEvent(
            event = event,
            occurrence = occurrence,
            given = given,
            governing = governing?.let(gson::toJson),
            copy = copy,
            timezone = timezone,
        ).unwrap()
    }

    /**
     * The form a copy of the whole series opens on when the editor's form
     * holds changes not yet saved: [draft], the form, moved back to the
     * series' start as saving it would move it, from the occurrence at
     * [occurrence] the listing gave [given]. A move the series' repeat
     * cannot carry is refused, as a save of it is.
     */
    suspend fun copyEvent(
        event: String,
        timezone: String,
        draft: EventDraft,
        occurrence: Long? = null,
        given: String? = null,
    ): OpenResponse = call {
        api.copyEvent(
            event = event,
            occurrence = occurrence,
            given = given,
            copy = "all",
            form = gson.toJson(draft),
            timezone = timezone,
        ).unwrap()
    }

    /**
     * Writes what the editor holds ([SaveRequest]), answering where the
     * occurrence edited went and the form it goes on as. [answered] is
     * given the answer the moment the server gives it, before anything is
     * told the events changed and reads them again.
     */
    suspend fun saveEvent(request: SaveRequest, answered: (SaveResponse) -> Unit = {}): SaveResponse = call {
        api.saveEvent(request).unwrap()
    }.also { answer ->
        answered(answer)
        _eventsChanged.tryEmit(Unit)
    }

    /**
     * Writes a drag ([MoveRequest]); the server works out what it makes of
     * the event. [answered] is given the answer as [saveEvent]'s is.
     */
    suspend fun moveEvent(request: MoveRequest, answered: (MoveResponse) -> Unit = {}): MoveResponse = call {
        api.moveEvent(request).unwrap()
    }.also { answer ->
        answered(answer)
        _eventsChanged.tryEmit(Unit)
    }

    /** Makes an event of [components], as undoing a delete puts one back. */
    suspend fun createEvent(calendar: String?, components: List<EventComponent>, slug: String? = null): Event =
        call {
            api.createEvent(EventCreateRequest(components, calendar, slug)).unwrap().event
        }.also { _eventsChanged.tryEmit(Unit) }

    /**
     * Rewrites [event] as [components], the tree the server gave for it, as
     * undoing a move or a delete writes it back: in [calendar], when given.
     */
    suspend fun updateEvent(
        event: String,
        etag: String?,
        calendar: String?,
        components: List<EventComponent>?,
    ): Event = call {
        api.updateEvent(EventUpdateRequest(event, etag, calendar, components)).unwrap().event
    }.also { _eventsChanged.tryEmit(Unit) }

    /**
     * Deletes [event] as read at [etag], or with [scope] `one` the
     * occurrence at [occurrence] alone, as the listing gives it, and with
     * `following` that occurrence and every one after it, [given] being the
     * reading or date the listing gives it and [timezone] the user's.
     * Answers the series as rewritten, null where the whole event went, as
     * one cut at its first occurrence does.
     */
    suspend fun deleteEvent(
        event: String,
        etag: String,
        scope: String? = null,
        occurrence: Long? = null,
        given: String? = null,
        timezone: String? = null,
    ): Event? = call {
        api.deleteEvent(event, etag, scope, occurrence, given, timezone).unwrap().event?.takeIf { it.id.isNotEmpty() }
    }.also { _eventsChanged.tryEmit(Unit) }

    /**
     * How to put back what the editor last deleted, held until the calendar
     * offers it with Undo: a whole event comes back as a new one, a deleted
     * occurrence by writing its series back as it was.
     */
    @Volatile private var restore: (suspend () -> Unit)? = null

    fun deleted(restore: suspend () -> Unit) {
        this.restore = restore
    }

    /** The way back from the last delete, taken once. */
    fun restoring(): (suspend () -> Unit)? = restore.also { restore = null }

    // ---- preferences, links and devices ----

    suspend fun getPreferences(): Preferences = call { api.getPreferences().unwrap().preferences }

    suspend fun setPreferences(request: PreferencesRequest): Preferences = call {
        api.setPreferences(request).unwrap().preferences
    }

    /** The ICS link for a calendar; [regenerate] revokes the old token and mints a new one. */
    suspend fun link(calendar: String, regenerate: Boolean): LinkResponse = call {
        api.link(calendar, if (regenerate) "1" else "").unwrap()
    }

    /** Revokes a calendar's address; false when it had none to revoke. */
    suspend fun revokeLink(calendar: String): Boolean = call { api.revokeLink(calendar).unwrap() }.revoked

    suspend fun createToken(name: String): TokenResponse = call { api.createToken(name).unwrap() }

    suspend fun listTokens(): TokensResponse = call { api.listTokens().unwrap() }

    suspend fun deleteToken(hash: String) {
        call { api.deleteToken(hash).unwrap() }
    }

    private fun announce() {
        _calendarsChanged.tryEmit(Unit)
    }

    /**
     * One request, with a 412 raised as [EventChangedException] so the caller
     * can reload and retry rather than showing the user a raw precondition
     * failure, and everything else as the standard error. A cancelled request
     * stays a cancellation, so a load overtaken by a newer one ends quietly
     * instead of reporting an unexpected error.
     */
    private inline fun <T> call(request: () -> T): T = try {
        request()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiException) {
        if (e.code == 412) throw EventChangedException() else throw e.toMochiError()
    } catch (e: Exception) {
        throw e.toMochiError()
    }

    private companion object {
        val TEXT = "text/plain".toMediaType()

        /** The shortest range [wholeEvents] halves a full answer to. */
        const val DAY = 86_400L

        /** The shortest range [wholeEvents] halves an answer cut at one event's share to. */
        const val WEEK = 7 * DAY

        /** How many of a cut range's parts [wholeEvents] asks for at once. */
        const val PARTS = 4
    }
}
