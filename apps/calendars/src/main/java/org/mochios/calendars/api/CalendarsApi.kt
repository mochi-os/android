// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.api

import org.mochios.android.api.ApiResponse
import org.mochios.android.sync.EventComponent
import org.mochios.calendars.model.AccountResponse
import org.mochios.calendars.model.AccountsResponse
import org.mochios.calendars.model.CalendarResponse
import org.mochios.calendars.model.CalendarsResponse
import org.mochios.calendars.model.ChangesResponse
import org.mochios.calendars.model.DeleteResponse
import org.mochios.calendars.model.EventDraft
import org.mochios.calendars.model.EventResponse
import org.mochios.calendars.model.EventsResponse
import org.mochios.calendars.model.Governing
import org.mochios.calendars.model.Hours
import org.mochios.calendars.model.ImportResponse
import org.mochios.calendars.model.Instance
import org.mochios.calendars.model.InstancesResponse
import org.mochios.calendars.model.LinkResponse
import org.mochios.calendars.model.MoveResponse
import org.mochios.calendars.model.Multiweek
import org.mochios.calendars.model.OpenResponse
import org.mochios.calendars.model.PollResponse
import org.mochios.calendars.model.RefreshResponse
import org.mochios.calendars.model.PreferencesResponse
import org.mochios.calendars.model.GrantResponse
import org.mochios.calendars.model.RemoteResponse
import org.mochios.calendars.model.SaveResponse
import org.mochios.calendars.model.TokenDeleteResponse
import org.mochios.calendars.model.TokenResponse
import org.mochios.calendars.model.TokensResponse
import org.mochios.calendars.model.Week
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Query

/**
 * The body of `-/events/bounds`: where the calendars' events begin and end,
 * epoch seconds, 0 when there are none. [endless] means something recurs
 * without an end, so there is always another page forward.
 */
data class BoundsResponse(
    val first: Long = 0,
    val last: Long = 0,
    val endless: Boolean = false,
)

/** The body of an action that answers nothing but success. */
data class EmptyResponse(val ok: Boolean = true)

/** What revoking a calendar's address did: false when it had none to revoke. */
data class RevokeResponse(val revoked: Boolean = false)

/** Body of `-/events/batch`: up to 500 event ids. */
data class EventsBatchRequest(val events: List<String>)

/**
 * Body of `-/events/create`. [components] is the master `VEVENT` and any
 * overrides beside it; [calendar] defaults to the default calendar when null.
 * [slug] names the event within its calendar: when the calendar already holds
 * one of that name the server answers it instead of creating a second, so the
 * sync adapter can send a create again after its answer was lost.
 */
data class EventCreateRequest(
    val components: List<EventComponent>,
    val calendar: String? = null,
    val slug: String? = null,
)

/**
 * Body of `-/events/update`. [components] replaces the event's whole tree, so
 * it carries every property the server is to keep. [etag] is the copy the
 * caller read: a stale one is refused with 412 rather than overwriting
 * another device's edit. [calendar] moves the event when it differs.
 */
data class EventUpdateRequest(
    val event: String,
    val etag: String? = null,
    val calendar: String? = null,
    val components: List<EventComponent>? = null,
)

/**
 * Body of `-/events/save`, what the editor writes: [draft] the form, over
 * [event] as read at [etag], a 412 when stale; no [event] makes a new one in
 * [calendar]. For a series [scope] says which of it the change is for,
 * `one`, `following` or `all`, from [occurrence], the occurrence open as the
 * listing gives it, with [given], the reading or date the listing gives it
 * ([Instance.reading], [Instance.date]), and [governing], the override for
 * this and future occurrences it was opened from. [timezone] is the user's,
 * which floating times and days are read in.
 */
data class SaveRequest(
    val event: String? = null,
    val etag: String? = null,
    val calendar: String? = null,
    val draft: EventDraft,
    val scope: String? = null,
    val occurrence: Long? = null,
    val given: String? = null,
    val governing: Governing? = null,
    val timezone: String,
)

/**
 * Where a drag left an occurrence, as the web's move hook is called with it:
 * [kind] `time` for a block moved or resized in the day and week grids, its
 * new span [start] to [finish], with [reading], the clock reading a block
 * moved within the grid was dropped at, and none for a resize; `day` for a
 * chip dragged to another [day] in the month and multiweek views; `allday`
 * for a block or bar dropped in the all-day band on [day].
 */
data class Drop(
    val kind: String,
    val start: Long? = null,
    val finish: Long? = null,
    val reading: Dropped? = null,
    val day: String? = null,
) {
    companion object {
        const val TIME = "time"
        const val DAY = "day"
        const val ALLDAY = "allday"
    }
}

/** The clock reading a block was dropped at: [day] and [minutes] past its midnight, in [zone]. */
data class Dropped(val day: String, val minutes: Int, val zone: String? = null)

/**
 * Body of `-/events/move`: the drag [drop] of [instance], the occurrence as
 * the listing gave it, written over [event] as read at [etag], for [scope].
 * [zones] is the preference to draw each event in its own zones, which the
 * grids placed the drop by; [timezone] the user's.
 */
data class MoveRequest(
    val event: String,
    val etag: String,
    val scope: String,
    val drop: Drop,
    val instance: Instance,
    val zones: Boolean,
    val timezone: String,
)

/**
 * Body of `-/preferences/set`. Every field is optional: the server validates
 * what it is sent and answers the whole set.
 */
data class PreferencesRequest(
    val hours: Hours? = null,
    val days: List<Int>? = null,
    val multiweek: Multiweek? = null,
    val duration: Int? = null,
    val reminder: Int? = null,
    val view: String? = null,
    val zones: Boolean? = null,
    val calendar: String? = null,
    val allday: String? = null,
    val week: Week? = null,
)

/**
 * The calendars app's actions. Every path is relative to `<server>/calendars/`
 * and matches the key in `apps/calendars/app.json`; the form fields match the
 * `a.input(...)` names the matching `action_*` reads, and the JSON bodies the
 * keys it takes from `a.body`.
 */
interface CalendarsApi {

    @GET("-/calendars")
    suspend fun listCalendars(): Response<ApiResponse<CalendarsResponse>>

    @FormUrlEncoded
    @POST("-/calendars/create")
    suspend fun createCalendar(
        // contract-ok: the handler reads name through name_input.
        @Field("name") name: String,
        // contract-ok: the handler reads colour through colour_input.
        @Field("colour") colour: String,
    ): Response<ApiResponse<CalendarResponse>>

    @FormUrlEncoded
    @POST("-/calendars/rename")
    suspend fun renameCalendar(
        @Field("calendar") calendar: String,
        // contract-ok: the handler reads name through name_input.
        @Field("name") name: String,
    ): Response<ApiResponse<CalendarResponse>>

    @FormUrlEncoded
    @POST("-/calendars/colour")
    suspend fun recolourCalendar(
        @Field("calendar") calendar: String,
        // contract-ok: the handler reads colour through colour_input.
        @Field("colour") colour: String,
    ): Response<ApiResponse<CalendarResponse>>

    @FormUrlEncoded
    @POST("-/calendars/delete")
    suspend fun deleteCalendar(
        @Field("calendar") calendar: String,
    ): Response<ApiResponse<EmptyResponse>>

    @FormUrlEncoded
    @POST("-/calendars/subscribe")
    suspend fun subscribeCalendar(
        @Field("url") url: String,
        @Field("name") name: String,
        // contract-ok: the handler reads colour through colour_input.
        @Field("colour") colour: String,
    ): Response<ApiResponse<CalendarResponse>>

    @GET("-/calendars/accounts")
    suspend fun listAccounts(): Response<ApiResponse<AccountsResponse>>

    @FormUrlEncoded
    @POST("-/calendars/account")
    suspend fun addAccount(
        @Field("type") type: String,
        @Field("url") url: String,
        @Field("username") username: String,
        @Field("password") password: String,
        @Field("label") label: String,
    ): Response<ApiResponse<AccountResponse>>

    @FormUrlEncoded
    @POST("-/calendars/remote")
    suspend fun remoteCalendars(
        @Field("account") account: String,
    ): Response<ApiResponse<RemoteResponse>>

    @FormUrlEncoded
    @POST("-/calendars/grant")
    suspend fun grant(
        @Field("account") account: String,
        @Field("provider") provider: String,
        @Field("target") target: String,
        @Field("mode") mode: String,
        @Field("scheme") scheme: String,
        @Field("challenge") challenge: String,
    ): Response<ApiResponse<GrantResponse>>

    @FormUrlEncoded
    @POST("-/calendars/link")
    suspend fun linkCalendar(
        @Field("account") account: String,
        @Field("collection") collection: String,
        @Field("name") name: String,
        // contract-ok: the handler reads colour through colour_input.
        @Field("colour") colour: String,
    ): Response<ApiResponse<CalendarResponse>>

    /**
     * One round of an iCalendar import: the first sends the [file] and no
     * [staged]; each one after sends the [staged] id the first answered and
     * the [offset] the last reached, and no file.
     */
    @Multipart
    @POST("-/calendars/import")
    suspend fun importCalendar(
        @Part("calendar") calendar: RequestBody,
        @Part("offset") offset: RequestBody,
        @Part("import") staged: RequestBody?,
        @Part file: MultipartBody.Part?,
    ): Response<ApiResponse<ImportResponse>>

    /** The whole calendar as an iCalendar file: `text/calendar`, not the usual JSON. */
    @GET("-/calendars/export")
    suspend fun exportCalendar(
        @Query("calendar") calendar: String,
    ): Response<ResponseBody>

    @POST("-/calendars/refresh")
    suspend fun refreshCalendars(): Response<ApiResponse<RefreshResponse>>

    @FormUrlEncoded
    @POST("-/calendars/poll")
    suspend fun pollCalendar(
        @Field("calendar") calendar: String,
    ): Response<ApiResponse<PollResponse>>

    @GET("-/events")
    suspend fun listEvents(
        // contract-ok: the handler reads start and finish through range_input.
        @Query("start") start: Long,
        // contract-ok: the handler reads start and finish through range_input.
        @Query("finish") finish: Long,
        @Query("calendars") calendars: String,
        @Query("timezone") timezone: String,
    ): Response<ApiResponse<InstancesResponse>>

    @GET("-/events/bounds")
    suspend fun eventBounds(
        @Query("calendars") calendars: String,
    ): Response<ApiResponse<BoundsResponse>>

    @FormUrlEncoded
    @POST("-/events/get")
    suspend fun getEvent(
        @Field("event") event: String,
    ): Response<ApiResponse<EventResponse>>

    @POST("-/events/batch")
    suspend fun batchEvents(@Body request: EventsBatchRequest): Response<ApiResponse<EventsResponse>>

    /**
     * The form [event] opens on, or the occurrence at [occurrence] as the
     * listing gives it, with [given], the reading or date the listing gives
     * it, and [governing], the override it is drawn from, as JSON; with
     * [copy] `one` or `all`, the form a copy of the occurrence, or of the
     * whole series, opens on.
     */
    @GET("-/events/open")
    suspend fun openEvent(
        @Query("event") event: String,
        @Query("occurrence") occurrence: Long?,
        @Query("given") given: String?,
        @Query("governing") governing: String?,
        @Query("copy") copy: String?,
        @Query("timezone") timezone: String,
    ): Response<ApiResponse<OpenResponse>>

    /**
     * [openEvent] for a copy of the whole series made from the editor's
     * unsaved form, [form] as JSON, which opens on the series that form
     * would save: posted, as the form is too long for an address, as the
     * web client posts it.
     */
    @FormUrlEncoded
    @POST("-/events/open")
    suspend fun copyEvent(
        @Field("event") event: String,
        @Field("occurrence") occurrence: Long?,
        @Field("given") given: String?,
        @Field("copy") copy: String,
        @Field("form") form: String,
        @Field("timezone") timezone: String,
    ): Response<ApiResponse<OpenResponse>>

    @POST("-/events/save")
    suspend fun saveEvent(@Body request: SaveRequest): Response<ApiResponse<SaveResponse>>

    @POST("-/events/move")
    suspend fun moveEvent(@Body request: MoveRequest): Response<ApiResponse<MoveResponse>>

    @POST("-/events/create")
    suspend fun createEvent(@Body request: EventCreateRequest): Response<ApiResponse<EventResponse>>

    @POST("-/events/update")
    suspend fun updateEvent(@Body request: EventUpdateRequest): Response<ApiResponse<EventResponse>>

    /**
     * Deletes [event], or with [scope] `one` the occurrence at [occurrence]
     * alone, as the listing gives it, and with `following` that occurrence
     * and every one after it; [given] is the reading or date the listing
     * gives it, and [timezone] the user's, which a floating series is read in.
     */
    @FormUrlEncoded
    @POST("-/events/delete")
    suspend fun deleteEvent(
        @Field("event") event: String,
        @Field("etag") etag: String,
        @Field("scope") scope: String? = null,
        @Field("occurrence") occurrence: Long? = null,
        @Field("given") given: String? = null,
        @Field("timezone") timezone: String? = null,
    ): Response<ApiResponse<DeleteResponse>>

    @FormUrlEncoded
    @POST("-/events/changes")
    suspend fun eventChanges(
        @Field("since") since: String,
    ): Response<ApiResponse<ChangesResponse>>

    @FormUrlEncoded
    @POST("-/link")
    suspend fun link(
        @Field("calendar") calendar: String,
        @Field("regenerate") regenerate: String,
    ): Response<ApiResponse<LinkResponse>>

    @FormUrlEncoded
    @POST("-/link/revoke")
    suspend fun revokeLink(
        @Field("calendar") calendar: String,
    ): Response<ApiResponse<RevokeResponse>>

    @GET("-/preferences/get")
    suspend fun getPreferences(): Response<ApiResponse<PreferencesResponse>>

    @POST("-/preferences/set")
    suspend fun setPreferences(@Body request: PreferencesRequest): Response<ApiResponse<PreferencesResponse>>

    @FormUrlEncoded
    @POST("-/token/create")
    suspend fun createToken(
        // contract-ok: the handler reads name through token_name_input.
        @Field("name") name: String,
    ): Response<ApiResponse<TokenResponse>>

    @POST("-/token/list")
    suspend fun listTokens(): Response<ApiResponse<TokensResponse>>

    @FormUrlEncoded
    @POST("-/token/delete")
    suspend fun deleteToken(
        @Field("hash") hash: String,
    ): Response<ApiResponse<TokenDeleteResponse>>
}
