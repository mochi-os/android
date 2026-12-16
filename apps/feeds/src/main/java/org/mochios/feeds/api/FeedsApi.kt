// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.api

import com.google.gson.annotations.SerializedName
import okhttp3.RequestBody
import okhttp3.ResponseBody
import org.mochios.android.api.Slow
import org.mochios.android.api.ApiResponse
import org.mochios.android.model.AccessRule
import org.mochios.android.model.Attachment
import org.mochios.feeds.model.Backups
import org.mochios.feeds.model.Copies
import org.mochios.feeds.model.CopiesDeleted
import org.mochios.feeds.model.Feed
import org.mochios.feeds.model.Filters
import org.mochios.feeds.model.Generators
import org.mochios.feeds.model.Group
import org.mochios.feeds.model.HostedNetworks
import org.mochios.feeds.model.Imported
import org.mochios.feeds.model.WaitingServer
import org.mochios.feeds.model.Lookup
import org.mochios.feeds.model.Member
import org.mochios.feeds.model.People
import org.mochios.feeds.model.Permissions
import org.mochios.feeds.model.Pinned
import org.mochios.feeds.model.Post
import org.mochios.feeds.model.PublishAccount
import org.mochios.feeds.model.PublishSaved
import org.mochios.feeds.model.PublishState
import org.mochios.feeds.model.Voted
import org.mochios.feeds.model.SavedListResponse
import org.mochios.feeds.model.SavedToggleResponse
import org.mochios.feeds.model.Source
import org.mochios.feeds.model.SourceFollow
import org.mochios.feeds.model.Tag
import org.mochios.feeds.model.User
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming

// Response wrapper types

data class FeedListResponse(
    val feeds: List<Feed> = emptyList(),
    val hasAi: Boolean = false,
    val settings: FeedSettings = FeedSettings(),
    /** The key every feed's frames also reach; absent from an older server. */
    val websocket: String? = null,
)

data class FeedCreateResponse(
    val fingerprint: String = "",
    val id: String = ""
)

data class FeedInfoResponse(
    val feed: Feed,
    val permissions: Permissions = Permissions()
)

data class PostListResponse(
    val posts: List<Post> = emptyList(),
    val hasMore: Boolean = false,
    val nextCursor: Long = 0,
    // Where the next page resumes; a server that predates it sends none, and
    // the next page is asked for by nextCursor.
    val cursor: String? = null,
    // Nullable: the "All feeds" aggregate endpoint (-/posts) has no single feed
    // to scope permissions to and returns null. A non-null type would let Gson
    // set the field to null and then NPE when constructing PostListResult.
    val permissions: Permissions? = null,
)

data class PostDetailResponse(
    val posts: List<Post> = emptyList(),
    val permissions: Permissions = Permissions()
)

/**
 * The user's notification switches for a feed they hold, answered by
 * `{feedId}/-/notifications` and its `set`: [post] is every new post, on
 * unless turned off.
 */
data class FeedNotificationSettings(val post: Boolean = true)

/** Response of `{feedId}/-/{postId}/follow` and `unfollow`. */
data class FollowResponse(val following: Boolean = false)

data class PostImageResponse(
    val image: String = ""
)

// The copies on other networks are made after the answer, so a create says
// nothing of them: what one went without is the post's `publishing`.
data class PostCreateResponse(
    val id: String = "",
    val feed: Feed? = null,
    val attachments: List<Attachment> = emptyList(),
)

data class PostEditResponse(
    val success: Boolean = false,
    // What a copy on another network went without, as for a new post.
    val unsent: List<String>? = null
)

data class SuccessResponse(
    val success: Boolean = false
)

data class PrivacyResponse(
    val privacy: String = ""
)

data class CreateFeedRequest(
    val name: String,
    val privacy: String,
    val memories: String
)

data class SubscribeRequest(
    val feed: String,
    val server: String? = null,
    /**
     * Peer id from a `mochi://<peer>/<feed>` share link; preferred over
     * [server], and the only route to a feed the directory does not list.
     */
    val peer: String? = null
)

// The server unsubscribes through the server it stored for the feed.
data class UnsubscribeRequest(val feed: String)

data class AccessSetRequest(
    val feed: String,
    val subject: String,
    val level: String
)

data class AccessRevokeRequest(
    val feed: String,
    val subject: String
)

data class AddSourceRequest(
    val feed: String,
    val type: String,
    val url: String,
    /**
     * The account a person on the fediverse is followed through, or a Bluesky
     * custom feed or list read through; null leaves the choice to the server.
     */
    val account: String? = null,
)

data class RecommendationsResponse(
    val feeds: List<Feed> = emptyList()
)

data class RssTokenResponse(
    val token: String = ""
)

/**
 * Response of `{feedId}/-/share`: the shareable [link] (`mochi://<peer>/<feed>`)
 * plus the [peer] and [feed] it is built from.
 */
data class ShareResponse(
    val feed: String = "",
    val link: String = "",
    val peer: String = ""
)

data class SourceListResponse(
    val sources: List<Source> = emptyList(),
    val waiting: List<WaitingServer> = emptyList(),
)

data class SourceAddResponse(
    val source: Source,
    @SerializedName("suggested_credibility")
    val suggestedCredibility: Int? = null,
    val ingested: Int = 0,
)

data class TagListResponse(
    val tags: List<Tag> = emptyList()
)

data class AccessListResponse(
    val rules: List<AccessRule> = emptyList()
)

data class AiPromptsResponse(
    val defaults: Map<String, String> = emptyMap(),
    val prompts: Map<String, String> = emptyMap()
)

/** What `comment/create` answers: the new comment's [id] and its [post]. */
data class CommentCreateResponse(
    val id: String = "",
    val post: String = "",
)

data class NewPostResponse(
    val feeds: List<Feed> = emptyList()
)

data class MemberListResponse(
    val members: List<Member> = emptyList()
)

data class MemberSearchResponse(
    val members: List<Member> = emptyList()
)

data class UserSearchResponse(
    @SerializedName("results") val results: List<User> = emptyList()
)

data class GroupListResponse(
    val groups: List<Group> = emptyList()
)

interface FeedsApi {

    // --- Class-level endpoints (no entity) ---

    @GET("-/information")
    suspend fun getInfo(): Response<ApiResponse<FeedListResponse>>

    @POST("-/create")
    suspend fun createFeed(
        @Body body: CreateFeedRequest
    ): Response<ApiResponse<FeedCreateResponse>>

    // directory/search returns a bare array of feeds in `data`, not a {feeds:[...]} object.
    @GET("-/directory/search")
    suspend fun searchDirectory(
        @Query("search") query: String
    ): Response<ApiResponse<List<Feed>>>

    @GET("-/recommendations")
    suspend fun getRecommendations(): Response<ApiResponse<RecommendationsResponse>>

    // Answers a directory-like entry for the feed: id, name, fingerprint, and
    // the server or share-link peer that subscribe then pins.
    @GET("-/probe")
    suspend fun probeUrl(
        @Query("url") url: String
    ): Response<ApiResponse<Feed>>

    @POST("-/subscribe")
    suspend fun subscribe(
        @Body body: SubscribeRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("-/unsubscribe")
    suspend fun unsubscribe(
        @Body body: UnsubscribeRequest
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("-/rss/token")
    suspend fun getRssToken(
        @Field("entity") entity: String,
        @Field("mode") mode: String
    ): Response<ApiResponse<RssTokenResponse>>

    @FormUrlEncoded
    @POST("-/rss/token/revoke")
    suspend fun revokeRssToken(
        @Field("entity") entity: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{feedId}/-/share")
    suspend fun shareFeed(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<ShareResponse>>

    @FormUrlEncoded
    @POST("-/users/search")
    suspend fun searchUsers(
        @Field("search") query: String
    ): Response<ApiResponse<UserSearchResponse>>

    @GET("-/groups")
    suspend fun getGroups(): Response<ApiResponse<GroupListResponse>>

    // --- Saved (read-later) — class-level, per-user list spanning all feeds ---

    @POST("-/saved/list")
    suspend fun listSaved(): Response<ApiResponse<SavedListResponse>>

    @FormUrlEncoded
    @POST("-/saved/add")
    suspend fun addSaved(
        @Field("post") post: String,
        @Field("data") data: String,
        @Field("feed") feed: String,
    ): Response<ApiResponse<SavedToggleResponse>>

    /** Removes the post of the feed named: another feed's post sharing its id stays saved. */
    @FormUrlEncoded
    @POST("-/saved/remove")
    suspend fun removeSaved(
        @Field("post") post: String,
        @Field("feed") feed: String,
    ): Response<ApiResponse<SavedToggleResponse>>

    @POST("-/saved/clear")
    suspend fun clearSaved(): Response<ApiResponse<SavedToggleResponse>>

    // --- Entity-level endpoints ---

    @GET("{feedId}/-/information")
    suspend fun getFeedInfo(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<FeedInfoResponse>>

    @GET("{feedId}/-/posts")
    suspend fun getPosts(
        @Path("feedId") feedId: String,
        @Query("before") before: String? = null,
        @Query("cursor") cursor: String? = null,
        @Query("offset") offset: Long? = null,
        @Query("limit") limit: Int = 20,
        @Query("sort") sort: String? = null,
        @Query("tag") tag: String? = null,
        @Query("unread") unread: String? = null
    ): Response<ApiResponse<PostListResponse>>

    // "All feeds" aggregate: posts merged across every subscribed feed in one
    // indexed query, paginated by the same before/offset cursors as a single
    // feed. Class-level (no entity) — there's no single feed to scope it to.
    @GET("-/posts")
    suspend fun getAllPosts(
        @Query("before") before: String? = null,
        @Query("cursor") cursor: String? = null,
        @Query("offset") offset: Long? = null,
        @Query("limit") limit: Int = 20,
        @Query("sort") sort: String? = null,
        @Query("tag") tag: String? = null,
        @Query("unread") unread: String? = null
    ): Response<ApiResponse<PostListResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/delete")
    suspend fun deleteFeed(
        @Path("feedId") feedId: String,
        @Field("confirm") confirm: Boolean = true // contract-ok: client-side confirmation flag; not read server-side
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/rename")
    suspend fun renameFeed(
        @Path("feedId") feedId: String,
        @Field("name") name: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/privacy")
    suspend fun setPrivacy(
        @Path("feedId") feedId: String,
        @Field("privacy") privacy: String
    ): Response<ApiResponse<PrivacyResponse>>

    @POST("{feedId}/-/read-all")
    suspend fun markAllRead(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/posts/read")
    suspend fun markPostsRead(
        @Path("feedId") feedId: String,
        @Field("post") postIds: List<String>
    ): Response<ApiResponse<SuccessResponse>>

    // Sent under an id kept across a failed send (Resend), so a long wait is
    // safe: the server answers once it has made the post, which may take as
    // long as it runs an action.
    @Slow
    @POST("{feedId}/-/post/create")
    suspend fun createPost(
        @Path("feedId") feedId: String,
        @retrofit2.http.Body body: RequestBody
    ): Response<ApiResponse<PostCreateResponse>>

    @GET("{feedId}/-/post/new")
    suspend fun getNewPostFeeds(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<NewPostResponse>>

    @POST("{feedId}/-/{postId}/edit")
    suspend fun editPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @retrofit2.http.Body body: RequestBody
    ): Response<ApiResponse<PostEditResponse>>

    @POST("{feedId}/-/{postId}/delete")
    suspend fun deletePost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/react")
    suspend fun reactToPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("reaction") reaction: String
    ): Response<ApiResponse<SuccessResponse>>

    @GET("{feedId}/-/{postId}")
    suspend fun getPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String
    ): Response<ApiResponse<PostDetailResponse>>

    // Bare JSON response (no `{data:…}` envelope) — decode with unwrapRaw.
    @GET("{feedId}/-/{postId}/image")
    suspend fun getPostImage(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String
    ): Response<PostImageResponse>

    // Under a kept id, as createPost: a comment on a feed held elsewhere is
    // answered only once its owner has taken it.
    @Slow
    @POST("{feedId}/-/{postId}/comment/create")
    suspend fun createComment(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @retrofit2.http.Body body: RequestBody
    ): Response<ApiResponse<CommentCreateResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/{commentId}/edit")
    suspend fun editComment(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
        @Field("body") body: String
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{feedId}/-/{postId}/{commentId}/delete")
    suspend fun deleteComment(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/comment/react")
    suspend fun reactToComment(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("comment") comment: String,
        @Field("reaction") reaction: String
    ): Response<ApiResponse<SuccessResponse>>

    // --- Access control ---

    @GET("{feedId}/-/access")
    suspend fun getAccessRules(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<AccessListResponse>>

    @POST("{feedId}/-/access/set")
    suspend fun setAccess(
        @Path("feedId") feedId: String,
        @Body body: AccessSetRequest
    ): Response<ApiResponse<SuccessResponse>>

    @POST("{feedId}/-/access/revoke")
    suspend fun revokeAccess(
        @Path("feedId") feedId: String,
        @Body body: AccessRevokeRequest
    ): Response<ApiResponse<SuccessResponse>>

    // --- Sources ---

    @GET("{feedId}/-/sources")
    suspend fun getSources(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<SourceListResponse>>

    @Slow
    @POST("{feedId}/-/sources/add")
    suspend fun addSource(
        @Path("feedId") feedId: String,
        @Body body: AddSourceRequest
    ): Response<ApiResponse<SourceAddResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/sources/edit")
    suspend fun editSource(
        @Path("feedId") feedId: String,
        @Field("source") id: String,
        @Field("name") name: String?,
        @Field("credibility") credibility: Int?,
        @Field("transform") transform: String?
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/sources/remove")
    suspend fun removeSource(
        @Path("feedId") feedId: String,
        @Field("source") id: String,
        @Field("delete_posts") deletePosts: Boolean?
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/sources/poll")
    suspend fun pollSource(
        @Path("feedId") feedId: String,
        @Field("source") source: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/sources/follow")
    suspend fun followSource(
        @Path("feedId") feedId: String,
        @Field("source") source: String
    ): Response<ApiResponse<SourceFollow>>

    // --- Tags ---

    @GET("{feedId}/-/tags")
    suspend fun getTags(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<TagListResponse>>

    @GET("{feedId}/-/{postId}/tags")
    suspend fun getPostTags(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String
    ): Response<ApiResponse<TagListResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/tags/add")
    suspend fun addTag(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("label") label: String,
        @Field("qid") qid: String? // contract-ok: server re-derives qid from label; provided qid is advisory
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/tags/interest")
    suspend fun adjustInterest(
        @Path("feedId") feedId: String,
        @Field("qid") qid: String?,
        @Field("label") label: String?,
        @Field("direction") direction: String
    ): Response<ApiResponse<SuccessResponse>>

    // --- AI ---

    // The accounts endpoint returns a bare JSON array (no `{data:…}` envelope),
    // so decode it as a plain list, not ApiResponse.
    @GET("-/accounts/list")
    suspend fun listAccounts(
        @Query("capability") capability: String,
    ): Response<List<org.mochios.android.model.Account>>

    @FormUrlEncoded
    @POST("{feedId}/-/ai/settings")
    suspend fun setAiSettings(
        @Path("feedId") feedId: String,
        @Field("mode") mode: String,
        @Field("account") account: String = "",
    ): Response<ApiResponse<SuccessResponse>>

    @GET("{feedId}/-/ai/prompts/get")
    suspend fun getAiPrompts(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<AiPromptsResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/ai/prompts/set")
    suspend fun setAiPrompt(
        @Path("feedId") feedId: String,
        @Field("type") type: String,
        @Field("prompt") prompt: String
    ): Response<ApiResponse<SuccessResponse>>

    // --- Notifications ---

    @POST("{feedId}/-/notifications/clear")
    suspend fun clearNotifications(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<SuccessResponse>>

    // Every feed "All feeds" lists, as it is opened. Class-level.
    @POST("-/notifications/clear")
    suspend fun clearAllNotifications(): Response<ApiResponse<SuccessResponse>>

    @GET("{feedId}/-/notifications")
    suspend fun getNotifications(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<FeedNotificationSettings>>

    // kind is "post"; enabled is "true" or "false".
    @FormUrlEncoded
    @POST("{feedId}/-/notifications/set")
    suspend fun setNotification(
        @Path("feedId") feedId: String,
        @Field("kind") kind: String,
        @Field("enabled") enabled: String
    ): Response<ApiResponse<FeedNotificationSettings>>

    @POST("{feedId}/-/{postId}/follow")
    suspend fun followPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String
    ): Response<ApiResponse<FollowResponse>>

    @POST("{feedId}/-/{postId}/unfollow")
    suspend fun unfollowPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String
    ): Response<ApiResponse<FollowResponse>>

    // --- Members ---

    @GET("{feedId}/-/members")
    suspend fun getMembers(
        @Path("feedId") feedId: String
    ): Response<ApiResponse<MemberListResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/members/remove")
    suspend fun removeMember(
        @Path("feedId") feedId: String,
        @Field("member") member: String
    ): Response<ApiResponse<SuccessResponse>>

    @FormUrlEncoded
    @POST("{feedId}/-/members/search")
    suspend fun searchMembers(
        @Path("feedId") feedId: String,
        @Field("q") query: String
    ): Response<ApiResponse<MemberSearchResponse>>

    // --- Banner ---


    @FormUrlEncoded
    @POST("{feedId}/-/banner/set")
    suspend fun setBanner(
        @Path("feedId") feedId: String,
        @Field("banner") banner: String
    ): Response<ApiResponse<SuccessResponse>>

    // --- Sort persistence (appended) ---

    @FormUrlEncoded
    @POST("{feedId}/-/sort/set")
    suspend fun setFeedSort(
        @Path("feedId") feedId: String,
        @Field("sort") sort: String
    ): Response<ApiResponse<SortResponse>>

    @FormUrlEncoded
    @POST("-/sort/set")
    suspend fun setGlobalSort(
        @Field("sort") sort: String
    ): Response<ApiResponse<SortResponse>>

    // Every feed the user holds marked read at once, for "All feeds".
    @POST("-/read-all")
    suspend fun markEveryFeedRead(): Response<ApiResponse<Map<String, Any>>>

    // --- Other networks (the federation plan, phases 12 to 19) ---

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/pin")
    suspend fun pinPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("post") post: String,
    ): Response<ApiResponse<Pinned>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/unpin")
    suspend fun unpinPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("post") post: String,
    ): Response<ApiResponse<Pinned>>

    // The chosen options by index, one field each.
    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/vote")
    suspend fun votePoll(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("feed") feed: String,
        @Field("post") post: String,
        @Field("option") options: List<Int>,
    ): Response<ApiResponse<Voted>>

    // A post from another network boosted from one of the owner's hosted
    // accounts, or the boost taken back.
    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/boost")
    suspend fun boostPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("post") post: String,
        @Field("account") account: String,
    ): Response<ApiResponse<Copies>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/unboost")
    suspend fun unboostPost(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Field("post") post: String,
        @Field("account") account: String,
    ): Response<ApiResponse<Copies>>

    // The owner blocks, mutes or reports the person on another network behind
    // a comment.
    @POST("{feedId}/-/{postId}/{commentId}/block")
    suspend fun blockCommenter(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
    ): Response<ApiResponse<Map<String, String>>>

    @POST("{feedId}/-/{postId}/{commentId}/mute")
    suspend fun muteCommenter(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
    ): Response<ApiResponse<Map<String, String>>>

    @FormUrlEncoded
    @POST("{feedId}/-/{postId}/{commentId}/report")
    suspend fun reportCommenter(
        @Path("feedId") feedId: String,
        @Path("postId") postId: String,
        @Path("commentId") commentId: String,
        @Field("reason") reason: String,
    ): Response<ApiResponse<Map<String, String>>>

    @GET("{feedId}/-/filters")
    suspend fun getFilters(
        @Path("feedId") feedId: String,
    ): Response<ApiResponse<Filters>>

    @FormUrlEncoded
    @POST("{feedId}/-/filters/add")
    suspend fun addFilter(
        @Path("feedId") feedId: String,
        @Field("phrase") phrase: String,
    ): Response<ApiResponse<Filters>>

    @FormUrlEncoded
    @POST("{feedId}/-/filters/remove")
    suspend fun removeFilter(
        @Path("feedId") feedId: String,
        @Field("filter") filter: String,
    ): Response<ApiResponse<Filters>>

    // A Mastodon export of follows, its text: each address becomes a source.
    @FormUrlEncoded
    @Slow
    @POST("{feedId}/-/sources/import")
    suspend fun importFollows(
        @Path("feedId") feedId: String,
        @Field("addresses") addresses: String,
    ): Response<ApiResponse<Imported>>

    // The people of the feed's imports who waited on a server, added once the
    // app may read it; refused with the permission named until then.
    @FormUrlEncoded
    @Slow
    @POST("{feedId}/-/sources/allow")
    suspend fun allowWaiting(
        @Path("feedId") feedId: String,
        @Field("server") server: String,
    ): Response<ApiResponse<Imported>>

    @GET("-/people")
    suspend fun getPeople(): Response<ApiResponse<People>>

    // The actions below answer bare JSON (no `{data:…}` envelope); decode
    // with unwrapRaw.

    @GET("-/lookup")
    suspend fun lookup(
        @Query("query") query: String,
    ): Response<Lookup>

    @GET("-/accounts/list")
    suspend fun listNetworkAccounts(
        @Query("capability") capability: String = "network",
    ): Response<List<PublishAccount>>

    @GET("-/networks")
    suspend fun getNetworks(): Response<HostedNetworks>

    @GET("{feedId}/-/publish")
    suspend fun getPublish(
        @Path("feedId") feedId: String,
    ): Response<PublishState>

    // One account on or off: the server changes that one and leaves the rest
    // of the list as it stands, so changes made elsewhere meanwhile are kept.
    @FormUrlEncoded
    @POST("{feedId}/-/publish/set")
    suspend fun setPublish(
        @Path("feedId") feedId: String,
        @Field("account") account: String,
        @Field("on") on: String,
    ): Response<PublishSaved>

    @FormUrlEncoded
    @POST("{feedId}/-/publish/forget")
    suspend fun forgetCopies(
        @Path("feedId") feedId: String,
        @Field("account") account: String,
    ): Response<CopiesDeleted>

    @FormUrlEncoded
    @POST("{feedId}/-/generator/set")
    suspend fun setGenerator(
        @Path("feedId") feedId: String,
        @Field("account") account: String,
        @Field("on") on: String,
    ): Response<Generators>

    // kind is posts, bookmarks or follows.
    @FormUrlEncoded
    @Slow
    @POST("{feedId}/-/import")
    suspend fun importAccount(
        @Path("feedId") feedId: String,
        @Field("account") account: String,
        @Field("kind") kind: String,
    ): Response<Imported>

    @GET("{feedId}/-/backups")
    suspend fun getBackups(
        @Path("feedId") feedId: String,
        @Query("account") account: String,
    ): Response<Backups>

    // The archive file itself, not a JSON envelope; @Streaming keeps it off
    // the heap.
    @Streaming
    @GET("{feedId}/-/backups/file")
    suspend fun getBackupFile(
        @Path("feedId") feedId: String,
        @Query("account") account: String,
        @Query("name") name: String,
    ): Response<ResponseBody>
}

data class SortResponse(
    val sort: String = ""
)

data class FeedSettings(
    val sort: String = ""
)
