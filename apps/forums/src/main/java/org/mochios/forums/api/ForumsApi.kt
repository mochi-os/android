// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.api

import com.google.gson.annotations.SerializedName
import okhttp3.MultipartBody
import okhttp3.RequestBody
import org.mochios.android.api.Slow
import org.mochios.android.api.ApiResponse
import org.mochios.forums.model.CommunitiesAdded
import org.mochios.forums.model.CommunitiesImported
import org.mochios.forums.model.CommunityFound
import org.mochios.forums.model.CommunityJoined
import org.mochios.forums.model.CommunityState
import org.mochios.forums.model.HostedNetworks
import org.mochios.forums.model.NetworkAccount
import org.mochios.forums.model.SensitiveState
import org.mochios.forums.model.AiSettings
import org.mochios.forums.model.DirectoryEntry
import org.mochios.forums.model.Forum
import org.mochios.forums.model.ForumComment
import org.mochios.forums.model.ForumMember
import org.mochios.forums.model.Member
import org.mochios.forums.model.ModerationLogEntry
import org.mochios.forums.model.ModerationQueueCounts
import org.mochios.forums.model.ModerationReport
import org.mochios.forums.model.ModerationSettings
import org.mochios.forums.model.ModerationSettingsResponse
import org.mochios.forums.model.Post
import org.mochios.forums.model.RecommendedForum
import org.mochios.forums.model.Restriction
import org.mochios.forums.model.SavedListResponse
import org.mochios.forums.model.SavedToggleResponse
import org.mochios.forums.model.ReauthenticationCeremony
import org.mochios.forums.model.ReauthenticationConsent
import org.mochios.forums.model.ReauthenticationIdentities
import org.mochios.forums.model.ReauthenticationMethods
import org.mochios.forums.model.ReauthenticationResult
import org.mochios.android.api.Pinned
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
import retrofit2.http.Tag

data class ForumListResponse(
    val forums: List<Forum> = emptyList(),
    val posts: List<Post> = emptyList(),
    val settings: ForumSettings = ForumSettings(),
    /** The server has an AI account, so the "AI" sort is worth offering. */
    val hasAi: Boolean = false,
)

data class ForumSettings(val sort: String = "")

data class ViewForumResponse(
    val forum: Forum = Forum(),
    val posts: List<Post> = emptyList(),
    val member: Member = Member(),
    val can_manage: Boolean = false,
    val can_moderate: Boolean = false,
    /** The server has an AI account, so the "AI" sort is worth offering. */
    val hasAi: Boolean = false,
    val hasMore: Boolean = false,
    val nextCursor: Long? = null,
    /** Where the next page resumes; a server that predates it sends none. */
    val cursor: String? = null
)

/** Viewer permissions block returned alongside the forum row. */
data class ForumPermissions(
    val manage: Boolean = false,
    val post: Boolean = false,
    val view: Boolean = false,
)

/**
 * Response for `{forumId}/-/information`: the forum row plus the viewer's
 * permissions. Used by the settings screen in place of the heavier `viewForum`.
 */
data class ForumInfoResponse(
    val entity: Boolean = false,
    val fingerprint: String = "",
    val forum: Forum = Forum(),
    val permissions: ForumPermissions = ForumPermissions(),
)

data class CreateForumResponse(
    val id: String = "",
    val fingerprint: String = ""
)

data class SearchForumsResponse(val results: List<DirectoryEntry> = emptyList())

data class RecommendationsResponse(val forums: List<RecommendedForum> = emptyList())


data class SubscribeResponse(
    val already_subscribed: Boolean = false,
    /** Fingerprint of the forum joined; the id to route to. */
    val fingerprint: String = "",
    val id: String = ""
)

/** JSON body of `-/subscribe`; [server] is the entity's home-server hint. */
data class SubscribeRequest(
    val forum: String,
    val server: String? = null,
    /** From a `mochi://<peer>/<forum>` share link: the owner's peer, which the
     *  initial sync is pinned to. */
    val peer: String? = null,
)

/** JSON body of `-/unsubscribe`. */
// The server unsubscribes through the server it stored for the forum.
data class UnsubscribeRequest(val forum: String)

data class ViewPostResponse(
    val forum: Forum = Forum(),
    val post: Post = Post(),
    val comments: List<ForumComment> = emptyList(),
    val member: Member = Member(),
    val can_vote: Boolean = false,
    val can_comment: Boolean = false,
    /** Whether the reader manages the forum, which lets them edit or delete
     *  anyone's post or comment. */
    val can_manage: Boolean = false,
    val can_moderate: Boolean = false,
    /** Whether the reader follows the post; null for a post in a forum they
     *  do not hold, which they cannot follow. */
    val following: Boolean? = null,
)

/** Response of `{forumId}/-/{postId}/follow` and `unfollow`. */
data class FollowResponse(val following: Boolean = false)

data class CreatePostResponse(
    val id: String = "",
    val forum: String = ""
)

data class CreateCommentResponse(
    val id: String = "",
    val forum: String = "",
    val post: String = ""
)

data class SuccessResponse(val success: Boolean = false)

data class ModerationQueueResponse(
    val forum: Forum = Forum(),
    val posts: List<Post> = emptyList(),
    val comments: List<ForumComment> = emptyList(),
    val reports: List<ModerationReport> = emptyList(),
    val counts: ModerationQueueCounts = ModerationQueueCounts(),
)

data class ModerationReportsResponse(
    val forum: Forum = Forum(),
    val reports: List<ModerationReport> = emptyList(),
)

data class RestrictionsResponse(
    val restrictions: List<Restriction> = emptyList(),
)

data class ModerationLogResponse(
    val entries: List<ModerationLogEntry> = emptyList(),
)

/**
 * One access entry as the forums API serialises it: the subject in [id] (an
 * entity id, `@group`, `*` for anyone, or `+` for authenticated users) and the
 * granted level in [level] (`*` for the owner). [name] is the resolved display
 * name, empty for the wildcard subjects.
 */
data class ForumAccessEntry(
    val id: String = "",
    @SerializedName("owner") val isOwner: Boolean = false,
    val level: String = "",
    val name: String = "",
)

/**
 * Response of `-/access`: the forum, its access entries, and the levels the
 * server offers for this forum (lowest to highest).
 */
data class AccessResponse(
    val forum: Forum = Forum(),
    val access: List<ForumAccessEntry> = emptyList(),
    val levels: List<String> = emptyList(),
)

data class MembersResponse(
    val forum: Forum = Forum(),
    val members: List<ForumMember> = emptyList(),
)

data class MemberSearchResponse(
    val members: List<ForumMember> = emptyList(),
)

/**
 * `ai/prompts/get`, the owner's own: the custom prompts and their defaults,
 * and the forum's AI [mode] and [account], which the forum row leaves out.
 * Null [mode] and [account] from a server that does not send them.
 */
data class AiPromptsResponse(
    val prompts: Map<String, String> = emptyMap(),
    val defaults: Map<String, String> = emptyMap(),
    val mode: String? = null,
    val account: String? = null,
)

data class RssTokenResponse(
    val token: String = "",
)

/**
 * Response of `{forumId}/-/share`: the shareable [link]
 * (`mochi://<peer>/<forum>`) plus the [peer] and [forum] it is built from.
 */
data class ShareResponse(
    val forum: String = "",
    val link: String = "",
    val peer: String = "",
)

data class ForumTagCount(val label: String = "", val count: Int = 0)

data class ForumTagsResponse(
    val tags: List<ForumTagCount> = emptyList(),
)

data class UserSearchResponse(
    val results: List<org.mochios.forums.model.User> = emptyList(),
)

data class GroupListResponse(
    val groups: List<org.mochios.forums.model.Group> = emptyList(),
)

// action_probe returns a directory-like entry for a forum found by URL.
data class ProbeForumResponse(
    val id: String = "",
    val name: String = "",
    val fingerprint: String = "",
    @SerializedName("fingerprint_hyphens") val fingerprintHyphens: String = "",
    @SerializedName("class") val klass: String = "",
    val server: String = "",
    /** Only a share-link probe answers one; subscribe pins the same peer. */
    val peer: String = "",
)

data class SortResponse(val sort: String = "")

/**
 * The activity notifications the user has turned on for a forum, answered by
 * `{forumId}/-/notifications` and its `set`: every new [post], a [reply] to one
 * of their own posts or comments, and every [comment]. All off by default.
 */
data class NotificationSettings(
    val post: Boolean = false,
    val reply: Boolean = false,
    val comment: Boolean = false,
) {
    /** Whether [kind], "post", "reply" or "comment", is on. */
    fun of(kind: String): Boolean = when (kind) {
        "post" -> post
        "reply" -> reply
        "comment" -> comment
        else -> false
    }

    /** These settings with [kind] turned to [enabled]; an unknown kind changes nothing. */
    fun with(kind: String, enabled: Boolean): NotificationSettings = when (kind) {
        "post" -> copy(post = enabled)
        "reply" -> copy(reply = enabled)
        "comment" -> copy(comment = enabled)
        else -> this
    }
}

interface ForumsApi {

    // ---- Forum list / discovery ----

    @GET("-/list")
    suspend fun listForums(@Query("sort") sort: String? = null): Response<ApiResponse<ForumListResponse>>

    @GET("-/information")
    suspend fun getForumsInfo(): Response<ApiResponse<ForumListResponse>>

    // ---- Saved (read-later) — class-level, per-user list spanning all forums ----

    @POST("-/saved/list")
    suspend fun listSaved(): Response<ApiResponse<SavedListResponse>>

    @FormUrlEncoded
    @POST("-/saved/add")
    suspend fun addSaved(
        @Field("post") post: String,
        @Field("data") data: String
    ): Response<ApiResponse<SavedToggleResponse>>

    @FormUrlEncoded
    @POST("-/saved/remove")
    suspend fun removeSaved(
        @Field("post") post: String
    ): Response<ApiResponse<SavedToggleResponse>>

    @POST("-/saved/clear")
    suspend fun clearSaved(): Response<ApiResponse<SavedToggleResponse>>

    @FormUrlEncoded
    @POST("-/create")
    suspend fun createForum(
        @Field("name") name: String,
        @Field("privacy") privacy: String? = null
    ): Response<ApiResponse<CreateForumResponse>>

    @GET("-/directory/search")
    suspend fun searchForums(@Query("search") search: String): Response<ApiResponse<SearchForumsResponse>>

    @GET("-/recommendations")
    suspend fun getRecommendations(): Response<ApiResponse<RecommendationsResponse>>

    // Find a forum by pasted URL (proxies to the owning server via P2P).
    @GET("-/probe")
    suspend fun probe(@Query("url") url: String): Response<ApiResponse<ProbeForumResponse>>

    // Proxy to people.users/search via the forums backend (class-level).
    @FormUrlEncoded
    @POST("-/users/search")
    suspend fun searchUsers(@Field("search") query: String): Response<ApiResponse<UserSearchResponse>>

    // Proxy to people.groups/list via the forums backend (class-level).
    @GET("-/groups")
    suspend fun getGroups(): Response<ApiResponse<GroupListResponse>>


    // ---- Forum entity ----

    @GET("{forumId}/-/information")
    suspend fun getForumInfo(@Path("forumId") forumId: String): Response<ApiResponse<ForumInfoResponse>>

    @GET("{forumId}/-/posts")
    suspend fun viewForum(
        @Path("forumId") forumId: String,
        @Query("limit") limit: Int? = null,
        @Query("before") before: Long? = null,
        @Query("cursor") cursor: String? = null,
        @Query("server") server: String? = null,
        @Query("sort") sort: String? = null,
        @Query("tag") tag: String? = null
    ): Response<ApiResponse<ViewForumResponse>>

    // JSON body rather than form fields, mirroring feeds' subscribe. The route
    // stays entity-level: forums has no class-level `-/subscribe`, and posting
    // to one returns the SPA's HTML with a 200.
    @POST("{forumId}/-/subscribe")
    suspend fun subscribe(
        @Path("forumId") forumId: String,
        @Body body: SubscribeRequest
    ): Response<ApiResponse<SubscribeResponse>>

    @POST("{forumId}/-/unsubscribe")
    suspend fun unsubscribe(
        @Path("forumId") forumId: String,
        @Body body: UnsubscribeRequest
    ): Response<ApiResponse<SuccessResponse>>

    /**
     * [token] is the step-up proof deleting a forum published as a community
     * asks for, left out for any other forum, and held to the server that
     * issued it by [pinned].
     */
    @FormUrlEncoded
    @POST("{forumId}/-/delete")
    suspend fun deleteForum(
        @Path("forumId") forumId: String,
        @Field("token") token: String? = null,
        @Tag pinned: Pinned? = null,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/rename")
    suspend fun renameForum(
        @Path("forumId") forumId: String,
        @Field("forum") forum: String,
        @Field("name") name: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Posts ----

    // Sent under an id kept across a failed send (Resend), so a long wait is
    // safe: on a forum held elsewhere the server answers only once the owner
    // has been asked.
    @Multipart
    @Slow
    @POST("-/post/create")
    suspend fun createPost(
        @Part("forum") forum: RequestBody,
        @Part("title") title: RequestBody,
        @Part("body") body: RequestBody,
        @Part files: List<MultipartBody.Part>,
        // JSON array of per-file captions aligned with `files`
        @Part("captions") captions: RequestBody? = null,
        // A link post's link; whether the post is sensitive ("1") and its language.
        @Part("url") url: RequestBody? = null,
        @Part("sensitive") sensitive: RequestBody? = null,
        @Part("language") language: RequestBody? = null,
        // The id the post is made under (Resend): sent again with the same
        // content, the server answers with the post the first send made.
        @Part("id") id: RequestBody? = null,
    ): Response<ApiResponse<CreatePostResponse>>

    @GET("{forumId}/-/{postId}")
    suspend fun viewPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Query("server") server: String? = null,
        /** The post as the forum's list shows it, without its thread. */
        @Query("listed") listed: Boolean? = null
    ): Response<ApiResponse<ViewPostResponse>>

    @POST("{forumId}/-/{postId}/vote/{vote}")
    suspend fun votePost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("vote") vote: String
    ): Response<ApiResponse<SuccessResponse>>

    @Multipart
    @POST("{forumId}/-/{postId}/edit")
    suspend fun editPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Part("title") title: RequestBody,
        @Part("body") body: RequestBody,
        @Part("order") order: RequestBody?,
        @Part files: List<MultipartBody.Part>,
        // JSON object of caption edits keyed by attachment id or "new:N"
        @Part("captions") captions: RequestBody? = null,
        // Absent leaves each alone; an empty link or language clears it.
        @Part("url") url: RequestBody? = null,
        @Part("sensitive") sensitive: RequestBody? = null,
        @Part("language") language: RequestBody? = null,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/delete")
    suspend fun deletePost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Post moderation ----

    @POST("{forumId}/-/{postId}/follow")
    suspend fun followPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<FollowResponse>>

    @POST("{forumId}/-/{postId}/unfollow")
    suspend fun unfollowPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<FollowResponse>>

    @POST("{forumId}/-/{postId}/pin")
    suspend fun pinPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/unpin")
    suspend fun unpinPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/lock")
    suspend fun lockPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/unlock")
    suspend fun unlockPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/approve")
    suspend fun approvePost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/{postId}/remove")
    suspend fun removePost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Field("reason") reason: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/restore")
    suspend fun restorePost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/{postId}/report")
    suspend fun reportPost(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Field("reason") reason: String,
        @Field("details") details: String,
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Comments ----

    // Under a kept id, as createPost.
    @Multipart
    @Slow
    @POST("{forumId}/-/{postId}/create")
    suspend fun createComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Part("forum") forum: RequestBody,
        @Part("post") post: RequestBody,
        @Part("body") body: RequestBody,
        @Part("parent") parent: RequestBody?,
        // Anchors a top-level comment to one of the post's own attachments.
        @Part("attachment") attachment: RequestBody?,
        @Part files: List<MultipartBody.Part>,
        // The id the comment is made under (Resend), as for a post.
        @Part("id") id: RequestBody? = null,
    ): Response<ApiResponse<CreateCommentResponse>>

    @POST("{forumId}/-/{postId}/{commentId}/vote/{vote}")
    suspend fun voteComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
        @Path("vote") vote: String
    ): Response<ApiResponse<SuccessResponse>>

    @Multipart
    @POST("{forumId}/-/{postId}/{commentId}/edit")
    suspend fun editComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
        @Part("body") body: RequestBody,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/{commentId}/delete")
    suspend fun deleteComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Comment moderation ----

    @FormUrlEncoded
    @POST("{forumId}/-/{postId}/{commentId}/remove")
    suspend fun removeComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
        @Field("reason") reason: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/{commentId}/restore")
    suspend fun restoreComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/{postId}/{commentId}/approve")
    suspend fun approveComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/{postId}/{commentId}/report")
    suspend fun reportComment(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
        @Field("reason") reason: String,
        @Field("details") details: String,
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Sort ----

    @FormUrlEncoded
    @POST("{forumId}/-/sort/set")
    suspend fun setForumSort(
        @Path("forumId") forumId: String,
        @Field("sort") sort: String
    ): Response<ApiResponse<SuccessResponse>>

    // Class-level default post sort (applied to the list and to forums with no
    // override). Distinct from the per-forum override above.
    @FormUrlEncoded
    @POST("-/sort/set")
    suspend fun setDefaultSort(
        @Field("sort") sort: String
    ): Response<ApiResponse<SortResponse>>

    // ---- Moderation centre ----

    @GET("{forumId}/-/moderation/queue")
    suspend fun moderationQueue(
        @Path("forumId") forumId: String,
    ): Response<ApiResponse<ModerationQueueResponse>>

    @GET("{forumId}/-/moderation/reports")
    suspend fun moderationReports(
        @Path("forumId") forumId: String,
        @Query("status") status: String = "pending",
    ): Response<ApiResponse<ModerationReportsResponse>>

    @GET("{forumId}/-/moderation/log")
    suspend fun moderationLog(
        @Path("forumId") forumId: String,
        @Query("limit") limit: Int? = null,
    ): Response<ApiResponse<ModerationLogResponse>>

    @GET("{forumId}/-/restrictions")
    suspend fun restrictions(
        @Path("forumId") forumId: String,
    ): Response<ApiResponse<RestrictionsResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/restrict")
    suspend fun restrict(
        @Path("forumId") forumId: String,
        @Field("user") user: String,
        @Field("type") type: String,
        @Field("reason") reason: String,
        @Field("duration") duration: Long? = null,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/unrestrict")
    suspend fun unrestrict(
        @Path("forumId") forumId: String,
        @Field("user") user: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/moderation/reports/{reportId}/resolve")
    suspend fun resolveReport(
        @Path("forumId") forumId: String,
        @Path("reportId") reportId: String,
        @Field("action") resolution: String,
    ): Response<ApiResponse<SuccessResponse>>

    @GET("{forumId}/-/moderation/settings")
    suspend fun moderationSettings(
        @Path("forumId") forumId: String,
    ): Response<ApiResponse<ModerationSettingsResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/moderation/settings/save")
    suspend fun saveModerationSettings(
        @Path("forumId") forumId: String,
        @Field("moderation_posts") moderationPosts: Boolean,
        @Field("moderation_comments") moderationComments: Boolean,
        @Field("moderation_new") moderationNew: Boolean,
        @Field("new_user_days") newUserDays: Int,
        @Field("post_limit") postLimit: Int,
        @Field("comment_limit") commentLimit: Int,
        @Field("limit_window") limitWindow: Int,
    ): Response<ApiResponse<SuccessResponse>>

    // ---- Settings ----

    @GET("{forumId}/-/access")
    suspend fun getAccess(@Path("forumId") forumId: String): Response<ApiResponse<AccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/access/set")
    suspend fun setAccess(
        @Path("forumId") forumId: String,
        @Field("target") target: String,
        @Field("level") level: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/access/revoke")
    suspend fun revokeAccess(
        @Path("forumId") forumId: String,
        @Field("target") target: String,
    ): Response<ApiResponse<SuccessResponse>>

    @GET("{forumId}/-/members")
    suspend fun getMembers(@Path("forumId") forumId: String): Response<ApiResponse<MembersResponse>>

    @GET("{forumId}/-/members/search")
    suspend fun searchMembers(
        @Path("forumId") forumId: String,
        @Query("q") query: String,
    ): Response<ApiResponse<MemberSearchResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/members/save")
    suspend fun saveMembers(
        @Path("forumId") forumId: String,
        @Field("remove") remove: String? = null,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/banner/set")
    suspend fun setBanner(
        @Path("forumId") forumId: String,
        @Field("banner") banner: String,
    ): Response<ApiResponse<SuccessResponse>>

    // The accounts endpoint returns a bare JSON array (no `{data:…}` envelope),
    // matching the settings module's connected-accounts list — so decode it as a
    // plain list, not ApiResponse.
    @GET("-/accounts/list")
    suspend fun listAccounts(
        @Query("capability") capability: String,
    ): Response<List<org.mochios.android.model.Account>>

    @FormUrlEncoded
    @POST("{forumId}/-/ai/settings")
    suspend fun setAiSettings(
        @Path("forumId") forumId: String,
        @Field("mode") mode: String,
        @Field("account") account: String = "",
    ): Response<ApiResponse<SuccessResponse>>

    @GET("{forumId}/-/ai/prompts/get")
    suspend fun getAiPrompts(@Path("forumId") forumId: String): Response<ApiResponse<AiPromptsResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/ai/prompts/set")
    suspend fun setAiPrompt(
        @Path("forumId") forumId: String,
        @Field("type") type: String,
        @Field("prompt") prompt: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/{postId}/tags/add")
    suspend fun addPostTag(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Field("label") label: String,
    ): Response<ApiResponse<Map<String, Any>>>

    @FormUrlEncoded
    @POST("{forumId}/-/{postId}/tags/remove")
    suspend fun removePostTag(
        @Path("forumId") forumId: String,
        @Path("postId") postId: String,
        @Field("tag") tagId: String,
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{forumId}/-/tags/interest")
    suspend fun adjustTagInterest(
        @Path("forumId") forumId: String,
        @Field("qid") qid: String,
        @Field("direction") direction: String,
    ): Response<ApiResponse<Map<String, Any>>>

    @POST("{forumId}/-/notifications/clear")
    suspend fun clearNotifications(@Path("forumId") forumId: String): Response<ApiResponse<SuccessResponse>>

    @GET("{forumId}/-/notifications")
    suspend fun getNotifications(
        @Path("forumId") forumId: String,
    ): Response<ApiResponse<NotificationSettings>>

    // kind is "post", "reply" or "comment"; enabled is "true" or "false".
    @FormUrlEncoded
    @POST("{forumId}/-/notifications/set")
    suspend fun setNotification(
        @Path("forumId") forumId: String,
        @Field("kind") kind: String,
        @Field("enabled") enabled: String,
    ): Response<ApiResponse<NotificationSettings>>

    // entity scopes the token (a forum id); mode is "posts" or "all" — both
    // required by the server (action_rss_token).
    @FormUrlEncoded
    @POST("-/rss/token")
    suspend fun getRssToken(
        @Field("entity") entity: String,
        @Field("mode") mode: String,
    ): Response<ApiResponse<RssTokenResponse>>

    @FormUrlEncoded
    @POST("-/rss/token/revoke")
    suspend fun revokeRssToken(
        @Field("entity") entity: String,
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{forumId}/-/share")
    suspend fun shareForum(
        @Path("forumId") forumId: String,
    ): Response<ApiResponse<ShareResponse>>

    @GET("{forumId}/-/tags")
    suspend fun getForumTags(@Path("forumId") forumId: String): Response<ApiResponse<ForumTagsResponse>>

    // --- Other networks (the federation plan, phases 14, 20 and 21) ---

    // The user's accounts by capability: "network" for the hosted fediverse
    // accounts a community is joined as, "social" for linked Lemmy accounts.
    // A bare JSON array, as listAccounts.
    @GET("-/accounts/list")
    suspend fun listNetworkAccounts(
        @Query("capability") capability: String,
    ): Response<List<NetworkAccount>>

    // The networks the server hosts accounts on: Find offers to set up an
    // ActivityPub account where a community is looked for without one.
    @GET("-/networks")
    suspend fun getNetworks(): Response<ApiResponse<HostedNetworks>>

    // A community on another server, by !name@host or its address, as Find
    // shows it before it is joined.
    @GET("-/communities/lookup")
    suspend fun lookupCommunity(
        @Query("address") address: String,
    ): Response<ApiResponse<CommunityFound>>

    // A community on another server joined as one of the user's hosted
    // fediverse accounts, by !name@host or its address.
    @FormUrlEncoded
    @Slow
    @POST("-/communities/join")
    suspend fun joinCommunity(
        @Field("address") address: String,
        @Field("account") account: String,
    ): Response<ApiResponse<CommunityJoined>>

    // A linked Lemmy account's subscribed communities read in, and its
    // settings export imported. Bare JSON.
    @FormUrlEncoded
    @Slow
    @POST("-/communities/add")
    suspend fun addCommunities(
        @Field("account") account: String,
    ): Response<CommunitiesAdded>

    @FormUrlEncoded
    @Slow
    @POST("-/communities/import")
    suspend fun importCommunities(
        @Field("account") account: String,
    ): Response<CommunitiesImported>

    // Block a person by their address, a community by its address or a server
    // by its domain.
    @FormUrlEncoded
    @POST("-/blocks/add")
    suspend fun addBlock(
        @Field("target") target: String,
    ): Response<ApiResponse<Map<String, Any>>>

    // The forum as a community on the fediverse.
    @GET("{forumId}/-/publish")
    suspend fun getCommunity(
        @Path("forumId") forumId: String,
    ): Response<ApiResponse<CommunityState>>

    @FormUrlEncoded
    @POST("{forumId}/-/publish/set")
    suspend fun publishCommunity(
        @Path("forumId") forumId: String,
        @Field("forum") forum: String,
        @Field("name") name: String,
        @Field("domain") domain: String,
    ): Response<ApiResponse<CommunityState>>

    /** [token] is a step-up proof, spent by this one call, and held to the server that issued it by [pinned]. */
    @FormUrlEncoded
    @POST("{forumId}/-/publish/clear")
    suspend fun withdrawCommunity(
        @Path("forumId") forumId: String,
        @Field("forum") forum: String,
        @Field("token") token: String,
        @Tag pinned: Pinned,
    ): Response<ApiResponse<CommunityState>>

    // ---------- Step-up: the checks withdrawing a community asks for ----------

    @GET("-/reauthentication/methods")
    suspend fun reauthenticationMethods(): Response<ApiResponse<ReauthenticationMethods>>

    /** Email a step-up code. */
    @POST("-/reauthentication/code")
    suspend fun reauthenticationCode(): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("-/reauthentication/code/verify")
    suspend fun reauthenticationCodeVerify(@Field("code") code: String): Response<ApiResponse<ReauthenticationResult>>

    @FormUrlEncoded
    @POST("-/reauthentication/totp")
    suspend fun reauthenticationTotp(@Field("code") code: String): Response<ApiResponse<ReauthenticationResult>>

    @POST("-/reauthentication/passkey/begin")
    suspend fun reauthenticationPasskeyBegin(): Response<ApiResponse<ReauthenticationCeremony>>

    /** Sent to [pinned]'s server, the one that began the ceremony, or to none. */
    @FormUrlEncoded
    @POST("-/reauthentication/passkey/finish")
    suspend fun reauthenticationPasskeyFinish(
        @Field("ceremony") ceremony: String,
        @Field("assertion") assertion: String,
        @Tag pinned: Pinned,
    ): Response<ApiResponse<ReauthenticationResult>>

    @GET("-/reauthentication/oauth")
    suspend fun reauthenticationOauth(): Response<ApiResponse<ReauthenticationIdentities>>

    @FormUrlEncoded
    @POST("-/reauthentication/oauth/begin")
    suspend fun reauthenticationOauthBegin(
        @Field("provider") provider: String,
        @Field("challenge") challenge: String,
        @Field("scheme") scheme: String,
    ): Response<ApiResponse<ReauthenticationConsent>>

    /** A null [code] is left out: the poll of a step-up whose return carries no code. */
    @FormUrlEncoded
    @POST("-/reauthentication/oauth/finish")
    suspend fun reauthenticationOauthFinish(
        @Field("verifier") verifier: String,
        @Field("code") code: String?,
    ): Response<ApiResponse<ReauthenticationResult>>

    // sensitive is "1" or "0".
    @FormUrlEncoded
    @POST("{forumId}/-/sensitive/set")
    suspend fun setSensitive(
        @Path("forumId") forumId: String,
        @Field("forum") forum: String,
        @Field("sensitive") sensitive: String,
    ): Response<ApiResponse<SensitiveState>>
}
