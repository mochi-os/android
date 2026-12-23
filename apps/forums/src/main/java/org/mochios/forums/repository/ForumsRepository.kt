// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.repository

import android.content.Context
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.mochios.android.api.Pinned
import org.mochios.android.api.unwrap
import org.mochios.android.api.unwrapEmpty
import org.mochios.android.api.unwrapRaw
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileRepository
import org.mochios.android.files.FileStore
import org.mochios.android.files.UploadTracker
import org.mochios.android.launcher.Shortcuts
import org.mochios.forums.api.AccessResponse
import org.mochios.forums.api.AiPromptsResponse
import org.mochios.forums.api.CreateCommentResponse
import org.mochios.forums.api.CreatePostResponse
import org.mochios.forums.api.ForumInfoResponse
import org.mochios.forums.api.ForumListResponse
import org.mochios.forums.api.ForumsApi
import org.mochios.forums.api.MemberSearchResponse
import org.mochios.forums.api.MembersResponse
import org.mochios.forums.api.ModerationLogResponse
import org.mochios.forums.api.ModerationQueueResponse
import org.mochios.forums.api.ModerationReportsResponse
import org.mochios.forums.api.NotificationSettings
import org.mochios.forums.api.RecommendationsResponse
import org.mochios.forums.api.RestrictionsResponse
import org.mochios.forums.api.RssTokenResponse
import org.mochios.forums.api.SubscribeRequest
import org.mochios.forums.api.UnsubscribeRequest
import org.mochios.forums.api.ViewForumResponse
import org.mochios.forums.api.ViewPostResponse
import org.mochios.android.util.Failures
import org.mochios.android.util.NaturalCompare
import org.mochios.forums.model.CommunitiesAdded
import org.mochios.forums.model.CommunitiesImported
import org.mochios.forums.model.CommunityFound
import org.mochios.forums.model.CommunityJoined
import org.mochios.forums.model.CommunityState
import org.mochios.forums.model.NetworkAccount
import org.mochios.forums.model.AiSettings
import org.mochios.forums.model.DirectoryEntry
import org.mochios.forums.model.Forum
import org.mochios.forums.model.ModerationSettings
import org.mochios.forums.model.Post
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ForumsRepository @Inject constructor(
    private val api: ForumsApi,
    fileStore: FileStore,
    @param:ApplicationContext private val context: Context,
    private val session: SessionManager,
) : FileRepository(fileStore) {
    private val text = "text/plain".toMediaTypeOrNull()

    /**
     * Forum id a post was just created in; the forum screen pulls the post in
     * as the composer closes. Not a back-stack result:
     * `NavBackStackEntry.savedStateHandle` is not the handle injected into the
     * ViewModel.
     */
    private val _postCreated = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val postCreated: SharedFlow<String> = _postCreated.asSharedFlow()

    /** The last `-/information` answer, the account it was read for and when. */
    private class Roster(val account: String, val read: Long, val answer: ForumListResponse)

    /** One `-/information` read at a time: a caller arriving while one is under
     *  way waits for it and takes its answer. */
    private val lock = Mutex()

    @Volatile private var roster: Roster? = null

    /** Moved on by [forget], so a read already under way keeps nothing. */
    private val generation = AtomicInteger()

    /** Says that [forget] has dropped the roster, so a list showing it reads it again. */
    private val _forgotten = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val forgotten: SharedFlow<Unit> = _forgotten.asSharedFlow()

    /** The user's forums, which those pinned to the home screen are brought into line with. */
    suspend fun listForums(sort: String? = null): ForumListResponse =
        api.listForums(sort).unwrap().also(::pinned)

    /**
     * The forum roster plus the account's default sort and each forum's own,
     * without the posts `-/list` would carry. The drawer and the forum
     * screen's sort both ask as a forum opens, so the answer is held for
     * [LIFETIME] and shared, and only for the account it was read for:
     * signing out, or in as somebody else, reads it afresh.
     */
    suspend fun forumsInformation(): ForumListResponse = lock.withLock {
        val account = session.getBoundIdentity()
        val held = roster
        if (held != null && held.account == account &&
            SystemClock.elapsedRealtime() - held.read < LIFETIME
        ) {
            return@withLock held.answer
        }
        val started = generation.get()
        val read = SystemClock.elapsedRealtime()
        val answer = api.getForumsInfo().unwrap().also(::pinned)
        // Kept only for the account still signed in: one that changed while
        // it was read may have had the request sent on its own session.
        roster = if (account != null && generation.get() == started && session.getBoundIdentity() == account) {
            Roster(account, read, answer)
        } else {
            null
        }
        answer
    }

    /**
     * Drops the held roster, so the next [forumsInformation] reads it afresh:
     * after a write that changes it, and when the forum screen comes back,
     * where a sort saved on another device must show.
     */
    fun forget() {
        generation.incrementAndGet()
        roster = null
        _forgotten.tryEmit(Unit)
    }

    /** Brings the forums pinned to the home screen into line with a roster just read. */
    private fun pinned(response: ForumListResponse) {
        Shortcuts.reconcile(context, "forums", Shortcuts.paths(response.forums, { it.name }) { listOf(it.id, it.fingerprint) })
    }

    /** A page of the forum's posts: [limit] of them, the server's own page size when null, a hundred at most. */
    suspend fun viewForum(
        forumId: String,
        before: Long? = null,
        sort: String? = null,
        tag: String? = null,
        cursor: String? = null,
        limit: Int? = null,
    ): ViewForumResponse =
        api.viewForum(forumId, limit = limit, before = before, cursor = cursor, sort = sort, tag = tag).unwrap()

    /** Fetch the forum row plus viewer permissions (no posts) — used by settings. */
    suspend fun getForumInfo(forumId: String): ForumInfoResponse =
        api.getForumInfo(forumId).unwrap()

    suspend fun createForum(name: String, privacy: String? = null): String {
        val r = api.createForum(name, privacy).unwrap()
        forget()
        return r.fingerprint.ifEmpty { r.id }
    }

    suspend fun searchForums(query: String): List<DirectoryEntry> =
        api.searchForums(query).unwrap().results

    suspend fun getRecommendations(): RecommendationsResponse =
        api.getRecommendations().unwrap()

    suspend fun probe(url: String): org.mochios.forums.api.ProbeForumResponse =
        api.probe(url).unwrap()

    suspend fun searchUsers(query: String): List<org.mochios.forums.model.User> =
        api.searchUsers(query).unwrap().results

    suspend fun listGroups(): List<org.mochios.forums.model.Group> =
        api.getGroups().unwrap().groups

    /** Subscribe and return the fingerprint of the joined forum, when the server
     *  reports one — that is the id its screen should be opened with. */
    suspend fun subscribe(forumId: String, server: String? = null, peer: String? = null): String {
        val r = api.subscribe(
            forumId, SubscribeRequest(forum = forumId, server = server, peer = peer),
        ).unwrap()
        forget()
        return r.fingerprint.ifEmpty { r.id.ifEmpty { forumId } }
    }

    suspend fun unsubscribe(forumId: String) {
        api.unsubscribe(forumId, UnsubscribeRequest(forum = forumId)).unwrap()
        forget()
    }

    /** [token] and [pinned]: the step-up a forum published as a community asks for, and the server its proof is for. */
    suspend fun deleteForum(forumId: String, token: String? = null, pinned: Pinned? = null) {
        api.deleteForum(forumId, token, pinned).unwrap()
        forget()
    }

    suspend fun renameForum(forumId: String, name: String) {
        api.renameForum(forumId, forumId, name).unwrap()
        forget()
    }

    suspend fun viewPost(forumId: String, postId: String): ViewPostResponse =
        api.viewPost(forumId, postId).unwrap()

    /** The post as the forum's list shows it, without its thread. */
    suspend fun listedPost(forumId: String, postId: String): Post =
        api.viewPost(forumId, postId, listed = true).unwrap().post

    suspend fun votePost(forumId: String, postId: String, vote: String) {
        api.votePost(forumId, postId, vote.ifEmpty { "none" }).unwrap()
    }

    suspend fun deletePost(forumId: String, postId: String) {
        api.deletePost(forumId, postId).unwrap()
    }

    /** Follow or unfollow a post: every reply in a followed one notifies. */
    suspend fun followPost(forumId: String, postId: String, following: Boolean) {
        if (following) {
            api.followPost(forumId, postId).unwrap()
        } else {
            api.unfollowPost(forumId, postId).unwrap()
        }
    }

    suspend fun pinPost(forumId: String, postId: String) {
        api.pinPost(forumId, postId).unwrap()
    }

    suspend fun unpinPost(forumId: String, postId: String) {
        api.unpinPost(forumId, postId).unwrap()
    }

    suspend fun lockPost(forumId: String, postId: String) {
        api.lockPost(forumId, postId).unwrap()
    }

    suspend fun unlockPost(forumId: String, postId: String) {
        api.unlockPost(forumId, postId).unwrap()
    }

    suspend fun approvePost(forumId: String, postId: String) {
        api.approvePost(forumId, postId).unwrap()
    }

    suspend fun removePost(forumId: String, postId: String, reason: String = "") {
        api.removePost(forumId, postId, reason).unwrap()
    }

    suspend fun restorePost(forumId: String, postId: String) {
        api.restorePost(forumId, postId).unwrap()
    }

    suspend fun reportPost(forumId: String, postId: String, reason: String, details: String) {
        api.reportPost(forumId, postId, reason, details).unwrap()
    }

    suspend fun removeComment(forumId: String, postId: String, commentId: String, reason: String = "") {
        api.removeComment(forumId, postId, commentId, reason).unwrap()
    }

    suspend fun restoreComment(forumId: String, postId: String, commentId: String) {
        api.restoreComment(forumId, postId, commentId).unwrap()
    }

    suspend fun approveComment(forumId: String, postId: String, commentId: String) {
        api.approveComment(forumId, postId, commentId).unwrap()
    }

    suspend fun reportComment(forumId: String, postId: String, commentId: String, reason: String, details: String) {
        api.reportComment(forumId, postId, commentId, reason, details).unwrap()
    }

    suspend fun createPostFromUris(
        forumId: String,
        title: String,
        body: String,
        uris: List<android.net.Uri>,
        // Per-file captions aligned with `uris`; sent only when one is set.
        captions: List<String> = emptyList(),
        tracker: UploadTracker? = null,
        marks: PostMarks = PostMarks(),
        // The id the post is made under (Resend).
        id: String? = null,
    ): CreatePostResponse {
        val files = fileStore.cacheFiles(uris)
        try {
            val parts = fileStore.fileParts("files", files, tracker)
            val captionsJson = captions.takeIf { list -> list.any { it.isNotEmpty() } }
                ?.let { com.google.gson.Gson().toJson(it).toRequestBody(text) }
            val response = api.createPost(
                forum = forumId.toRequestBody(text),
                title = title.toRequestBody(text),
                body = body.toRequestBody(text),
                files = parts,
                captions = captionsJson,
                // A new post names only what it carries.
                url = marks.url?.takeIf { it.isNotEmpty() }?.toRequestBody(text),
                sensitive = if (marks.sensitive == true) "1".toRequestBody(text) else null,
                language = marks.language?.takeIf { it.isNotEmpty() }?.toRequestBody(text),
                id = id?.toRequestBody(text),
            ).unwrap()
            _postCreated.tryEmit(forumId)
            return response
        } finally {
            fileStore.deleteAll(files)
        }
    }

    /**
     * Edit title, body and attachments. The `order` part is [keptAttachmentIds]
     * followed by a `new:N` marker per new file; a null [keptAttachmentIds]
     * with no new files omits it, leaving attachments untouched.
     */
    suspend fun editPostFromUris(
        forumId: String,
        postId: String,
        title: String,
        body: String,
        keptAttachmentIds: List<String>?,
        newFileUris: List<android.net.Uri>,
        // Caption edits keyed by attachment id or "new:N" placeholder.
        captions: Map<String, String> = emptyMap(),
        tracker: UploadTracker? = null,
        marks: PostMarks = PostMarks(),
    ) {
        val files = fileStore.cacheFiles(newFileUris)
        try {
            val newParts = fileStore.fileParts("files", files, tracker)
            val order: List<String>? = when {
                keptAttachmentIds == null && files.isEmpty() -> null
                else -> keptAttachmentIds.orEmpty() + files.indices.map { index -> "new:$index" }
            }
            val orderJson = order?.let { com.google.gson.Gson().toJson(it).toRequestBody(text) }
            val captionsJson = captions.takeIf { it.isNotEmpty() }
                ?.let { com.google.gson.Gson().toJson(it).toRequestBody(text) }
            api.editPost(
                forumId = forumId,
                postId = postId,
                title = title.toRequestBody(text),
                body = body.toRequestBody(text),
                order = orderJson,
                files = newParts,
                captions = captionsJson,
                // An edit names each mark it sets; an empty link or language clears it.
                url = marks.url?.toRequestBody(text),
                sensitive = marks.sensitive?.let { (if (it) "1" else "0").toRequestBody(text) },
                language = marks.language?.toRequestBody(text),
            ).unwrap()
        } finally {
            fileStore.deleteAll(files)
        }
    }

    suspend fun voteComment(forumId: String, postId: String, commentId: String, vote: String) {
        api.voteComment(forumId, postId, commentId, vote.ifEmpty { "none" }).unwrap()
    }

    /** A comment's new body. Its attachments are left as they are, as the web leaves them. */
    suspend fun editComment(forumId: String, postId: String, commentId: String, body: String) {
        api.editComment(
            forumId = forumId,
            postId = postId,
            commentId = commentId,
            body = body.toRequestBody(text),
        ).unwrap()
    }

    /**
     * Create a comment whose attachments come from content-provider [uris] (the
     * system file picker) rather than files on disk. [attachment] anchors a
     * top-level comment to one of the post's own attachment ids; the server
     * refuses any other, and replies take no anchor.
     */
    suspend fun createCommentFromUris(
        forumId: String,
        postId: String,
        body: String,
        parent: String? = null,
        uris: List<android.net.Uri>,
        attachment: String? = null,
        tracker: UploadTracker? = null,
        // The id the comment is made under (Resend).
        id: String? = null,
    ): CreateCommentResponse {
        val files = fileStore.cacheFiles(uris)
        try {
            val parts = fileStore.fileParts("files", files, tracker)
            return api.createComment(
                forumId = forumId,
                postId = postId,
                forum = forumId.toRequestBody(text),
                post = postId.toRequestBody(text),
                body = body.toRequestBody(text),
                parent = parent?.toRequestBody(text),
                attachment = if (parent == null) attachment?.takeIf { it.isNotEmpty() }?.toRequestBody(text) else null,
                files = parts,
                id = id?.toRequestBody(text),
            ).unwrap()
        } finally {
            fileStore.deleteAll(files)
        }
    }

    suspend fun deleteComment(forumId: String, postId: String, commentId: String) {
        api.deleteComment(forumId, postId, commentId).unwrap()
    }

    suspend fun setForumSort(forumId: String, sort: String) {
        api.setForumSort(forumId, sort).unwrap()
        forget()
    }

    suspend fun setDefaultSort(sort: String) {
        api.setDefaultSort(sort).unwrap()
        forget()
    }

    suspend fun moderationQueue(forumId: String): ModerationQueueResponse =
        api.moderationQueue(forumId).unwrap()

    suspend fun moderationReports(forumId: String, status: String = "pending"): ModerationReportsResponse =
        api.moderationReports(forumId, status).unwrap()

    suspend fun moderationLog(forumId: String, limit: Int? = null): ModerationLogResponse =
        api.moderationLog(forumId, limit).unwrap()

    suspend fun restrictions(forumId: String): RestrictionsResponse =
        api.restrictions(forumId).unwrap()

    suspend fun restrict(forumId: String, user: String, type: String, reason: String, duration: Long? = null) {
        api.restrict(forumId, user, type, reason, duration).unwrap()
    }

    suspend fun unrestrict(forumId: String, user: String) {
        api.unrestrict(forumId, user).unwrap()
    }

    suspend fun resolveReport(forumId: String, reportId: String, resolution: String) {
        api.resolveReport(forumId, reportId, resolution).unwrap()
    }

    suspend fun moderationSettings(forumId: String): ModerationSettings =
        api.moderationSettings(forumId).unwrap().settings

    suspend fun saveModerationSettings(forumId: String, settings: ModerationSettings) {
        api.saveModerationSettings(
            forumId,
            settings.moderationPosts,
            settings.moderationComments,
            settings.moderationNew,
            settings.newUserDays,
            settings.postLimit,
            settings.commentLimit,
            settings.limitWindow,
        ).unwrap()
    }

    suspend fun getAccess(forumId: String): AccessResponse =
        api.getAccess(forumId).unwrap()

    suspend fun setAccess(forumId: String, target: String, level: String) {
        api.setAccess(forumId, target, level).unwrap()
    }

    suspend fun revokeAccess(forumId: String, target: String) {
        api.revokeAccess(forumId, target).unwrap()
    }

    suspend fun getMembers(forumId: String): MembersResponse =
        api.getMembers(forumId).unwrap()

    suspend fun searchMembers(forumId: String, query: String): MemberSearchResponse =
        api.searchMembers(forumId, query).unwrap()

    suspend fun removeMember(forumId: String, memberId: String) {
        api.saveMembers(forumId, remove = memberId).unwrap()
    }

    suspend fun setBanner(forumId: String, banner: String) {
        api.setBanner(forumId, banner).unwrap()
    }

    suspend fun listAiAccounts(): List<org.mochios.android.model.Account> {
        return try {
            api.listAccounts(capability = "ai").unwrapRaw()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failures.log("ForumsRepository", "listAiAccounts", e)
            emptyList()
        }
    }

    suspend fun setAiSettings(forumId: String, mode: String, account: String = "") {
        api.setAiSettings(forumId, mode, account).unwrap()
    }

    suspend fun getAiPrompts(forumId: String): AiPromptsResponse =
        api.getAiPrompts(forumId).unwrap()

    suspend fun setAiPrompt(forumId: String, type: String, prompt: String) {
        api.setAiPrompt(forumId, type, prompt).unwrap()
    }

    suspend fun addPostTag(forumId: String, postId: String, label: String): Map<String, Any> {
        return api.addPostTag(forumId, postId, label).unwrap()
    }

    suspend fun removePostTag(forumId: String, postId: String, tagId: String) {
        api.removePostTag(forumId, postId, tagId).unwrap()
    }

    suspend fun adjustTagInterest(forumId: String, qid: String, direction: String) {
        api.adjustTagInterest(forumId, qid, direction).unwrap()
    }

    /** The clear answers `{"success": true}`, which says nothing more; only a refusal is a failure. */
    suspend fun clearNotifications(forumId: String) {
        api.clearNotifications(forumId).unwrapEmpty()
    }

    suspend fun getNotifications(forumId: String): NotificationSettings =
        api.getNotifications(forumId).unwrap()

    suspend fun setNotification(forumId: String, kind: String, enabled: Boolean): NotificationSettings =
        api.setNotification(forumId, kind, enabled.toString()).unwrap()

    suspend fun getRssToken(entity: String, mode: String = "posts"): RssTokenResponse =
        api.getRssToken(entity, mode).unwrap()

    /** Clears the entity's RSS token, so its published URLs stop working. */
    suspend fun revokeRssToken(entity: String) {
        api.revokeRssToken(entity).unwrap()
    }

    /** The forum's shareable `mochi://<peer>/<forum>` link, built by the server. */
    suspend fun shareForum(forumId: String): String =
        api.shareForum(forumId).unwrap().link

    suspend fun getForumTags(forumId: String): List<org.mochios.forums.api.ForumTagCount> =
        api.getForumTags(forumId).unwrap().tags

    // --- Other networks ---

    /** The user's hosted fediverse accounts, a community elsewhere is joined as. */
    suspend fun hostedAccounts(): List<NetworkAccount> =
        api.listNetworkAccounts("network").unwrapRaw()
            .filter { it.type == "fediverse" && it.hosted }
            .sortedWith(compareBy(NaturalCompare) { it.identifier })

    /** The user's linked Lemmy accounts, whose communities and settings are read in. */
    suspend fun lemmyAccounts(): List<NetworkAccount> =
        api.listNetworkAccounts("social").unwrapRaw()
            .filter { it.type == "lemmy" && !it.hosted }
            .sortedWith(compareBy(NaturalCompare) { it.identifier })

    /** The networks the server hosts accounts on. */
    suspend fun hostedNetworks(): List<String> = api.getNetworks().unwrap().networks

    suspend fun lookupCommunity(address: String): CommunityFound = api.lookupCommunity(address).unwrap()

    suspend fun joinCommunity(address: String, account: String): CommunityJoined {
        val joined = api.joinCommunity(address, account).unwrap()
        forget()
        _postCreated.tryEmit(joined.id)
        return joined
    }

    suspend fun addCommunities(account: String): CommunitiesAdded = api.addCommunities(account).unwrapRaw().also { forget() }

    suspend fun importCommunities(account: String): CommunitiesImported = api.importCommunities(account).unwrapRaw().also { forget() }

    /** Block a person by their address, a community by its address or a server by its domain.
     *  A joined community blocked is left, so it drops out of the roster. */
    suspend fun addBlock(target: String) {
        api.addBlock(target).unwrap()
        forget()
    }

    suspend fun getCommunity(forumId: String): CommunityState = api.getCommunity(forumId).unwrap()

    suspend fun publishCommunity(forumId: String, name: String, domain: String): CommunityState =
        api.publishCommunity(forumId, forumId, name.trim().lowercase(), domain).unwrap()

    /** [token]: the step-up's proof, held to the server that issued it by [pinned]. */
    suspend fun withdrawCommunity(forumId: String, token: String, pinned: Pinned): CommunityState =
        api.withdrawCommunity(forumId, forumId, token, pinned).unwrap()

    suspend fun setSensitive(forumId: String, sensitive: Boolean): Boolean =
        api.setSensitive(forumId, forumId, if (sensitive) "1" else "0").unwrap().sensitive != 0

    private companion object {
        /** How long a roster read from `-/information` is shared before it is read again. */
        const val LIFETIME = 60_000L
    }
}

/**
 * A post's marks beyond its text: the link it carries, whether it is
 * sensitive, and its language. Null leaves each to the server: a new post
 * without it, an edit as it was.
 */
data class PostMarks(
    val url: String? = null,
    val sensitive: Boolean? = null,
    val language: String? = null,
)
