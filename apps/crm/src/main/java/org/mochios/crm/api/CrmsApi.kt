// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.api

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import org.mochios.android.api.ApiResponse
import org.mochios.android.model.AccessRule
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.crm.model.Activity
import org.mochios.crm.model.FieldOption
import org.mochios.crm.model.Group
import org.mochios.crm.model.Link
import org.mochios.crm.model.Person
import org.mochios.crm.model.Crm
import org.mochios.crm.model.CrmClass
import org.mochios.crm.model.CrmField
import org.mochios.crm.model.CrmObject
import org.mochios.crm.model.CrmView
import org.mochios.crm.model.Template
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
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming

// Response wrappers
data class CrmListResponse(@SerializedName("crms") val crms: List<Crm> = emptyList())

// `-/create` answers with the new CRM's identity flat in `data`:
// {"data": {"fingerprint": "…", "id": "…"}}, the way objects/create does.
// The nested `crm` is kept for the wrapped shape other endpoints use, and
// the repository resolves whichever the backend sent.
data class CrmCreateResponse(

    val id: String = "",

    val fingerprint: String = "",

    val crm: Crm? = null
)
data class CrmInfoResponse(
    val crm: Crm = Crm(),
    val classes: List<CrmClass> = emptyList(),
    val fields: Map<String, List<CrmField>> = emptyMap(),
    val options: Map<String, Map<String, List<FieldOption>>> = emptyMap(),
    val views: List<CrmView> = emptyList(),
    val hierarchy: Map<String, List<String>> = emptyMap()
)
data class TemplateListResponse(val templates: List<Template> = emptyList())
// data/export/warm reports how many attachments are still to be pulled in, so
// the caller keeps warming until nothing remains before fetching the export.
// `failed` counts the attachments the round could not fetch, which the export
// then leaves out.
data class WarmExportResponse(val attachments: Int = 0, val remaining: Int = 0, val failed: Int = 0)
/**
 * `-/objects`: the items, those the user watches, and [people], the name of
 * every person the items' user fields name, by entity id, so one picked from
 * the directory since the roster was read is named rather than shown by id.
 */
data class ObjectListResponse(
    val objects: List<CrmObject> = emptyList(),
    val watched: List<String> = emptyList(),
    val people: Map<String, String> = emptyMap(),
)
/**
 * `-/object` payload: the object's own columns, with its field values as a
 * sibling map the repository stitches back in - deserialising this straight
 * into a [CrmObject] matches nothing. `incoming`, `outgoing`, `watching` and
 * `comments.count` also ride here but are fetched separately.
 */
data class ObjectResponse(
    val `object`: CrmObject = CrmObject(),
    val values: Map<String, Any?> = emptyMap(),
)
data class CommentListResponse(val comments: List<Comment> = emptyList())
data class AttachmentListResponse(val attachments: List<Attachment> = emptyList())
data class ActivityListResponse(val activities: List<Activity> = emptyList())
data class LinkListResponse(val incoming: List<Link> = emptyList(), val outgoing: List<Link> = emptyList())
// The watchers themselves ride along too; the phone shows only its own watch.
data class WatcherListResponse(val watching: Boolean = false)
data class PeopleResponse(val people: List<Person> = emptyList())
data class AccessResponse(val rules: List<AccessRule> = emptyList())
data class SuccessResponse(val success: Boolean = false)

// `objects/{object}/move`: every key the move wrote, the moved object's and
// any a neighbour that shared its anchor's took. `objects/{object}/update`
// answers the same for the key a new parent gave the object.
data class MoveResponse(val success: Boolean = false, val ranks: List<MovedRank>? = null)

// One key a move wrote; [updated] is the moved object's new time, on its row only.
data class MovedRank(val id: String = "", val rank: String = "", val updated: Long? = null)
data class UserSearchResponse(@SerializedName("results") val results: List<Person> = emptyList())
data class GroupListResponse(val groups: List<Group> = emptyList())

/** `-/recommendations`: each CRM with the directory's blurb for it. */
data class RecommendationListResponse(val crms: List<RecommendedCrm> = emptyList())
data class RecommendedCrm(
    val id: String = "",
    val name: String = "",
    val blurb: String = "",
    val fingerprint: String = "",
    val server: String? = null,
)

// JSON body of `-/objects/create`. `class` is a Kotlin keyword, so the field is
// named classId and mapped back on the wire. `parent` is omitted from the
// payload when null. `values` (field id to value) are checked and written with
// the object, so a refused value creates nothing.
data class CreateObjectRequest(

    @SerializedName("class")
    val classId: String,

    val title: String,

    val parent: String? = null,

    val values: Map<String, String>? = null
)

// The update bodies below are JSON, not forms: the server reads an empty form
// field as absent, so a value cleared on the phone would never arrive. Gson
// leaves a null out, so a null field is one the user did not change.

// JSON body of `-/update`; "" clears the description.
data class UpdateCrmRequest(val name: String? = null, val description: String? = null)

// JSON body of `objects/{object}/update`; "" moves the object to the top level.
data class UpdateObjectRequest(val parent: String)

// JSON body of `objects/{object}/move`. `after` names the object it was
// dropped directly after, or `before` the one directly before when none was
// above it; with neither, a move to another column goes to its end. `row` is
// the lane as a JSON object in a string; `parent` moves it into that object's
// children in the same move.
data class MoveObjectRequest(
    val field: String? = null,
    // Empty keeps the column; `clear` "true" empties it.
    val value: String? = null,
    val after: String? = null,
    val before: String? = null,
    val row: String? = null,
    val parent: String? = null,
    val clear: String? = null,
    // The parent whose children the object is placed among, "" for the top
    // level, for a move that keeps its parent; a parent sent is its own.
    val scope: String? = null,
)

// JSON body of `views/{view}/update`; "" clears a setting.
data class UpdateViewRequest(
    val name: String? = null,
    val viewtype: String? = null,
    val columns: String? = null,
    val rows: String? = null,
    val filter: String? = null,
    val sort: String? = null,
    val direction: String? = null,
    val classes: String? = null,
    val border: String? = null
)

// JSON body of `classes/{class}/hierarchy/set`: the parents comma-separated,
// as the web sends them (see hierarchyParameter).
data class HierarchyRequest(val parents: String)

// JSON body of `fields/{field}/update`; "" clears flags, position or pattern.
data class UpdateFieldRequest(
    val name: String? = null,
    val flags: String? = null,
    val card: Boolean? = null,
    val position: String? = null,
    val rows: Int? = null,
    val pattern: String? = null,
    val minlength: Int? = null,
    val maxlength: Int? = null
)

// JSON body of `options/{option}/update`; "" clears the colour or the icon.
data class UpdateOptionRequest(val name: String? = null, val colour: String? = null, val icon: String? = null)

// Body for setting a single field value. The values endpoint expects a JSON
// object ({"value": "…"}); form encoding fails to update some fields (e.g. a
// date or a currency amount).
data class SetValueRequest(val value: String)

// JSON body of `-/subscribe`. `crm` must be the full entity id — the server
// rejects a fingerprint here. `server` is the home-server hint from the
// directory hit and `peer` the pin from a `mochi://` share link; each is
// omitted from the payload when null.
data class SubscribeRequest(val crm: String, val server: String? = null, val peer: String? = null)

/**
 * What `-/subscribe` joined. Route by [fingerprint] rather than the id asked
 * for: a directory hit can carry a full entity id.
 */
data class SubscribeResponse(

    val fingerprint: String = "",

    val id: String = ""
)

// JSON body of `-/unsubscribe`. `server` is accepted for symmetry with
// subscribe but ignored server-side — unsubscribe resolves the CRM locally.
// The server unsubscribes through the server it stored for the CRM.
data class UnsubscribeRequest(val crm: String)

// JSON body of `classes/{class}/update`; a null field is left out, an empty
// `title` clears the class's title field.
data class UpdateClassRequest(val name: String? = null, val title: String? = null)

// Shareable CRM link returned by the `-/share` endpoint.
data class ShareResponse(val link: String = "")

interface CrmsApi {

    // ---- Class-level endpoints ----

    @GET("-/list")
    suspend fun listCrms(): Response<ApiResponse<CrmListResponse>>

    @FormUrlEncoded
    @POST("-/create")
    suspend fun createCrm(
        @Field("name") name: String,
        @Field("description") description: String?,
        // Whether the directory lists the CRM, and nothing else.
        @Field("privacy") privacy: String,
        // "true" lets anyone view it; "false" keeps it for its members.
        @Field("readable") readable: String,
        @Field("template") template: String? // contract-ok: templates applied via design-import, not create
    ): Response<ApiResponse<CrmCreateResponse>>

    @GET("-/templates")
    suspend fun getTemplates(): Response<ApiResponse<TemplateListResponse>>

    // directory/search returns a bare array in `data`, not a {crms:[...]} object.
    @GET("-/directory/search")
    suspend fun searchDirectory(@Query("search") query: String): Response<ApiResponse<List<Crm>>>

    @GET("-/recommendations")
    suspend fun getRecommendations(): Response<ApiResponse<RecommendationListResponse>>

    @FormUrlEncoded
    @POST("-/probe")
    // The probed CRM comes flat in `data`, with `peer` (a share link) or
    // `server` (a web address) beside its fields.
    suspend fun probe(@Field("url") url: String): Response<ApiResponse<Crm>>

    @POST("-/subscribe")
    suspend fun subscribe(
        @Body body: SubscribeRequest
    ): Response<ApiResponse<SubscribeResponse>>

    @POST("-/unsubscribe")
    suspend fun unsubscribe(
        @Body body: UnsubscribeRequest
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("-/users/search")
    suspend fun searchUsers(@Field("search") query: String): Response<ApiResponse<UserSearchResponse>>

    @GET("-/groups")
    suspend fun getGroups(): Response<ApiResponse<GroupListResponse>>

    // ---- Entity-level endpoints ----

    @GET("{crmId}/-/information")
    suspend fun getCrmInfo(@Path("crmId") crmId: String): Response<ApiResponse<CrmInfoResponse>>

    @POST("{crmId}/-/share")
    suspend fun getShareLink(@Path("crmId") crmId: String): Response<ApiResponse<ShareResponse>>

    @POST("{crmId}/-/update")
    suspend fun updateCrm(
        @Path("crmId") crmId: String,
        @Body body: UpdateCrmRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/delete")
    suspend fun deleteCrm(@Path("crmId") crmId: String): Response<ApiResponse<SuccessResponse>>

    @GET("{crmId}/-/people")
    suspend fun getPeople(@Path("crmId") crmId: String): Response<ApiResponse<PeopleResponse>>

    @GET("{crmId}/-/access")
    suspend fun getAccess(@Path("crmId") crmId: String): Response<ApiResponse<AccessResponse>>

    @FormUrlEncoded
    @POST("{crmId}/-/access/set")
    suspend fun setAccess(
        @Path("crmId") crmId: String,
        @Field("subject") subject: String,
        @Field("level") level: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{crmId}/-/access/revoke")
    suspend fun revokeAccess(
        @Path("crmId") crmId: String,
        @Field("subject") subject: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Objects ----

    @GET("{crmId}/-/objects")
    suspend fun getObjects(@Path("crmId") crmId: String): Response<ApiResponse<ObjectListResponse>>

    @POST("{crmId}/-/objects/create")
    suspend fun createObject(
        @Path("crmId") crmId: String,
        @Body body: CreateObjectRequest
    ): Response<ApiResponse<CrmObject>>

    @GET("{crmId}/-/objects/{objectId}")
    suspend fun getObject(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<ObjectResponse>>

    // Title is a field value (the class's title field), edited via value/set;
    // object/update only handles parent/class. Do NOT add a title field here.
    @POST("{crmId}/-/objects/{objectId}/update")
    suspend fun updateObject(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Body body: UpdateObjectRequest
    ): Response<ApiResponse<MoveResponse>>

    @POST("{crmId}/-/objects/{objectId}/delete")
    suspend fun deleteObject(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/objects/{objectId}/move")
    suspend fun moveObject(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Body body: MoveObjectRequest
    ): Response<ApiResponse<MoveResponse>>

    @POST("{crmId}/-/objects/{objectId}/values/{fieldId}")
    suspend fun setValue(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Path("fieldId") fieldId: String,
        @Body body: SetValueRequest
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Links ----

    @GET("{crmId}/-/objects/{objectId}/links")
    suspend fun getLinks(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<LinkListResponse>>

    @FormUrlEncoded
    @POST("{crmId}/-/objects/{objectId}/links/create")
    suspend fun createLink(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Field("target") target: String,
        @Field("linktype") linktype: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{crmId}/-/objects/{objectId}/links/delete")
    suspend fun deleteLink(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Field("target") target: String,
        @Field("linktype") linktype: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Comments ----

    @GET("{crmId}/-/objects/{objectId}/comments")
    suspend fun getComments(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<CommentListResponse>>

    @Multipart
    @POST("{crmId}/-/objects/{objectId}/comments/create")
    suspend fun createComment(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Part("content") content: RequestBody,
        @Part("parent") parent: RequestBody?,
        @Part files: List<MultipartBody.Part>
    ): Response<ApiResponse<Comment>>

    /**
     * [remove] is a JSON array of the comment's attachment ids to delete,
     * null when none goes; [files] are added to its attachments.
     */
    @Multipart
    @POST("{crmId}/-/objects/{objectId}/comments/{commentId}/update")
    suspend fun updateComment(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Path("commentId") commentId: String,
        @Part("content") content: RequestBody,
        @Part("remove") remove: RequestBody?,
        @Part files: List<MultipartBody.Part>
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/objects/{objectId}/comments/{commentId}/delete")
    suspend fun deleteComment(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Path("commentId") commentId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Attachments ----

    @GET("{crmId}/-/objects/{objectId}/attachments")
    suspend fun getAttachments(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<AttachmentListResponse>>

    @Multipart
    @POST("{crmId}/-/objects/{objectId}/attachments/create")
    suspend fun createAttachment(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Part files: List<MultipartBody.Part>
    ): Response<ApiResponse<AttachmentListResponse>>

    /** Copies attachments of other objects in the CRM onto this one; [attachments] comma-separated. */
    @FormUrlEncoded
    @POST("{crmId}/-/objects/{objectId}/attachments/copy")
    suspend fun copyAttachments(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Field("attachments") attachments: String
    ): Response<ApiResponse<AttachmentListResponse>>

    @POST("{crmId}/-/objects/{objectId}/attachments/{attachmentId}/delete")
    suspend fun deleteAttachment(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Path("attachmentId") attachmentId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Activity ----

    // Newest first, [limit] at a time from [offset].
    @GET("{crmId}/-/objects/{objectId}/activity")
    suspend fun getActivity(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int
    ): Response<ApiResponse<ActivityListResponse>>

    // ---- Watchers ----

    @GET("{crmId}/-/objects/{objectId}/watchers")
    suspend fun getWatchers(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<WatcherListResponse>>

    @POST("{crmId}/-/objects/{objectId}/watchers/add")
    suspend fun addWatcher(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/objects/{objectId}/watchers/remove")
    suspend fun removeWatcher(
        @Path("crmId") crmId: String,
        @Path("objectId") objectId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Design: Export / Import ----

    @GET("{crmId}/-/design/export")
    suspend fun exportDesign(@Path("crmId") crmId: String): Response<ApiResponse<JsonObject>>

    @FormUrlEncoded
    @POST("{crmId}/-/design/import")
    suspend fun importDesign(
        @Path("crmId") crmId: String,
        @Field("data") data: String?,
        @Field("template") template: String?,
        @Field("version") templateVersion: Int?
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Data: Export / Import ----

    @POST("{crmId}/-/data/export/warm")
    suspend fun warmExport(
        @Path("crmId") crmId: String
    ): Response<ApiResponse<WarmExportResponse>>

    // Answers with the zip itself, not a JSON envelope, so this is the one
    // endpoint here that isn't an ApiResponse. @Streaming keeps the body off
    // the heap — a warmed export carries every attachment.
    @Streaming
    @GET("{crmId}/-/data/export")
    suspend fun exportData(
        @Path("crmId") crmId: String
    ): Response<ResponseBody>

    // `design` asks the server to apply the design the file carries before
    // its objects, so a whole backup restores in one upload.
    @Multipart
    @POST("{crmId}/-/data/import")
    suspend fun importData(
        @Path("crmId") crmId: String,
        @Part file: MultipartBody.Part,
        @Part("design") design: RequestBody? = null
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Views ----

    @FormUrlEncoded
    @POST("{crmId}/-/views/create")
    suspend fun createView(
        @Path("crmId") crmId: String,
        @Field("name") name: String,
        @Field("viewtype") viewtype: String,
        @Field("columns") columns: String?,
        @Field("rows") rows: String?,
        @Field("filter") filter: String?,
        @Field("sort") sort: String?,
        @Field("direction") direction: String?,
        @Field("classes") classes: String?,
        @Field("border") border: String?
    ): Response<ApiResponse<CrmView>>

    @FormUrlEncoded
    @POST("{crmId}/-/views/reorder")
    suspend fun reorderViews(
        @Path("crmId") crmId: String,
        @Field("order") order: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/views/{viewId}/update")
    suspend fun updateView(
        @Path("crmId") crmId: String,
        @Path("viewId") viewId: String,
        @Body body: UpdateViewRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/views/{viewId}/delete")
    suspend fun deleteView(
        @Path("crmId") crmId: String,
        @Path("viewId") viewId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Classes ----

    @FormUrlEncoded
    @POST("{crmId}/-/classes/create")
    suspend fun createClass(
        @Path("crmId") crmId: String,
        @Field("name") name: String
    ): Response<ApiResponse<CrmClass>>

    // JSON, not a form: a form field sent empty reads as absent on the server,
    // and clearing the title field back to the default needs "" to arrive.
    @POST("{crmId}/-/classes/{classId}/update")
    suspend fun updateClass(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Body body: UpdateClassRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/classes/{classId}/delete")
    suspend fun deleteClass(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Hierarchy ----

    @POST("{crmId}/-/classes/{classId}/hierarchy/set")
    suspend fun setHierarchy(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Body body: HierarchyRequest
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Fields ----

    @FormUrlEncoded
    @POST("{crmId}/-/classes/{classId}/fields/create")
    suspend fun createField(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Field("name") name: String,
        @Field("fieldtype") fieldtype: String,
        @Field("flags") flags: String?
    ): Response<ApiResponse<CrmField>>

    @FormUrlEncoded
    @POST("{crmId}/-/classes/{classId}/fields/reorder")
    suspend fun reorderFields(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Field("order") order: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/classes/{classId}/fields/{fieldId}/update")
    suspend fun updateField(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Path("fieldId") fieldId: String,
        @Body body: UpdateFieldRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/classes/{classId}/fields/{fieldId}/delete")
    suspend fun deleteField(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Path("fieldId") fieldId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Options ----

    @FormUrlEncoded
    @POST("{crmId}/-/classes/{classId}/fields/{fieldId}/options/create")
    suspend fun createOption(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Path("fieldId") fieldId: String,
        @Field("name") name: String,
        @Field("colour") colour: String?,
        @Field("icon") icon: String? = null
    ): Response<ApiResponse<FieldOption>>

    @FormUrlEncoded
    @POST("{crmId}/-/classes/{classId}/fields/{fieldId}/options/reorder")
    suspend fun reorderOptions(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Path("fieldId") fieldId: String,
        @Field("order") order: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/classes/{classId}/fields/{fieldId}/options/{optionId}/update")
    suspend fun updateOption(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Path("fieldId") fieldId: String,
        @Path("optionId") optionId: String,
        @Body body: UpdateOptionRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{crmId}/-/classes/{classId}/fields/{fieldId}/options/{optionId}/delete")
    suspend fun deleteOption(
        @Path("crmId") crmId: String,
        @Path("classId") classId: String,
        @Path("fieldId") fieldId: String,
        @Path("optionId") optionId: String
    ): Response<ApiResponse<SuccessResponse>>
}
