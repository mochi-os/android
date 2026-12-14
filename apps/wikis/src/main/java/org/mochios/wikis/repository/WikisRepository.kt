// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.repository

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrap
import org.mochios.android.api.unwrapRaw
import org.mochios.android.files.FileRepository
import org.mochios.android.files.FileStore
import org.mochios.android.files.UploadTracker
import org.mochios.android.launcher.Shortcuts
import org.mochios.android.util.catching
import org.mochios.android.util.segment
import org.mochios.wikis.api.WikisApi
import org.mochios.wikis.model.RssTokenResponse
import org.mochios.wikis.model.DirectoryEntry
import org.mochios.wikis.model.AccessRule
import org.mochios.wikis.model.Attachment
import org.mochios.wikis.model.ChangesResponse
import org.mochios.wikis.model.CommentCreateResponse
import org.mochios.wikis.model.CommentEditResponse
import org.mochios.wikis.model.CommentsResponse
import org.mochios.wikis.model.DirectorySearchResponse
import org.mochios.wikis.model.Group
import org.mochios.wikis.model.NewPageResponse
import org.mochios.wikis.model.PageDeleteResponse
import org.mochios.wikis.model.PageEditResponse
import org.mochios.wikis.model.PageFetchResponse
import org.mochios.wikis.model.PageHistoryResponse
import org.mochios.wikis.model.PageRevertResponse
import org.mochios.wikis.model.PageRevisionResponse
import org.mochios.wikis.model.RecommendationsResponse
import org.mochios.wikis.model.Redirect
import org.mochios.wikis.model.Replica
import org.mochios.wikis.model.SearchResponse
import org.mochios.wikis.model.SettingsResponse
import org.mochios.wikis.model.SubscribeRequest
import org.mochios.wikis.model.Tag
import org.mochios.wikis.model.TagPagesResponse
import org.mochios.wikis.model.User
import org.mochios.wikis.model.WikiInfo
import org.mochios.wikis.model.WikiInfoResponse
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class CreateWikiResult(
    val id: String,
    val fingerprint: String,
    val home: String,
)

/**
 * Repository result type for [WikisRepository.joinWiki]. Same idea as
 * [CreateWikiResult] but for the subscribe-to-remote flow.
 */
data class JoinWikiResult(
    val id: String,
    val fingerprint: String,
    val home: String,
    val source: String? = null,
)

/**
 * Result of [WikisRepository.renamePage]. [renamed] holds the new slugs of the
 * page and any children swept along.
 */
data class RenamePageResult(
    val renamed: List<String>,
    val updatedLinks: Int,
)

/**
 * Thin wrapper around [WikisApi]: every method unwraps the response and
 * rethrows failures as [org.mochios.android.api.MochiError]. A wiki id is an
 * entity id or a fingerprint.
 */
@Singleton
class WikisRepository @Inject constructor(
    private val api: WikisApi,
    fileStore: FileStore,
    @param:ApplicationContext private val context: Context,
) : FileRepository(fileStore) {

    private val text = "text/plain".toMediaTypeOrNull()

    /**
     * A wiki, page or tag escaped as one segment of a request path. [WikisApi]
     * takes these already encoded, and the server decodes a path before it
     * routes, so a slug a link in a page made of "home/delete" would name
     * another action and run it with the reader's token. One that cannot be a
     * segment is answered as a page that is not there, and nothing is sent.
     */
    private fun escaped(value: String): String = segment(value) ?: throw MochiError.NotFoundError()

    // ---- Wiki class-level ----

    /**
     * The wiki list as of the last [getClassInfo]. The sidebar rides on this
     * rather than fetching per screen: it shows the same list everywhere, and
     * a page-to-page hop inside one wiki would otherwise re-fetch it each time.
     */
    private val _wikiList = MutableStateFlow<List<WikiInfo>>(emptyList())
    val wikiList: StateFlow<List<WikiInfo>> = _wikiList.asStateFlow()

    suspend fun getClassInfo(): WikiInfoResponse {
        return try {
            api.getClassInfo().unwrap().also { response ->
                _wikiList.value = response.wikis.orEmpty()
                // The wikis pinned to the home screen follow the list.
                Shortcuts.reconcile(context, "wikis", Shortcuts.paths(_wikiList.value, { it.name }) { listOf(it.id, it.fingerprint) })
            }
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun createWiki(name: String, privacy: String): CreateWikiResult {
        return try {
            val r = api.createWiki(name, privacy).unwrap()
            // Same refresh the join path does, for the same reason: the create
            // response carries no page count or timestamp to append a list
            // entry from, so the sidebar and list screen would not show the new
            // wiki until something else reloaded them. A failure here costs the
            // caller nothing - the wiki itself already exists.
            catching { getClassInfo() }
            CreateWikiResult(
                id = r.id,
                fingerprint = r.fingerprint,
                home = r.home,
            )
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /**
     * Resolve a pasted mochi:// share link. The directory only knows wikis this
     * server has already learned about, so this is the only route to one on an
     * unknown server.
     */
    suspend fun probeUrl(url: String): DirectoryEntry {
        return try {
            val r = api.probeUrl(url).unwrap()
            DirectoryEntry(
                id = r.id,
                name = r.name,
                fingerprint = r.fingerprint,
                peer = r.peer.ifBlank { null },
            )
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun joinWiki(target: String, server: String?, peer: String? = null): JoinWikiResult {
        return try {
            val r = api.joinWiki(
                SubscribeRequest(target = target, server = server, peer = peer)
            ).unwrap()
            // Refresh the cached list so the wiki the user just joined is in
            // the sidebar and the list screen by the time either is looked at
            // again - the join response carries no page count or timestamp to
            // append one from. A failure here costs the caller nothing: the
            // subscribe itself already succeeded.
            catching { getClassInfo() }
            JoinWikiResult(
                id = r.id,
                fingerprint = r.fingerprint,
                home = r.home,
                source = r.source,
            )
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun directorySearch(query: String): DirectorySearchResponse {
        return try {
            api.searchDirectory(query).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun recommendations(): RecommendationsResponse {
        return try {
            api.getRecommendations().unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /** Clears the entity's RSS token, so its published URLs stop working. */
    suspend fun revokeRssToken(entity: String) {
        api.revokeRssToken(entity).unwrap()
    }

    /**
     * Mint the all-wikis feed token. The answer carries `exists` when one was
     * already issued, in which case `token` is empty and the caller has to ask
     * the user before replacing it - see [RssTokenResponse].
     */
    suspend fun globalRssToken(mode: String, regenerate: Boolean = false): RssTokenResponse {
        return try {
            api.createRssToken("*", mode, if (regenerate) "1" else "0").unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /**
     * Retire every token behind the all-wikis feed. Any URL the user has
     * already shared stops working, which is the point - it is the only way
     * back from a feed URL that reached someone it should not have.
     */
    suspend fun revokeGlobalRssTokens() {
        try {
            revokeRssToken("*")
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    // ---- Per-wiki ----

    suspend fun getInfo(wiki: String): WikiInfoResponse {
        return try {
            api.getInfo(escaped(wiki)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun unsubscribeWiki(wiki: String) {
        try {
            api.unsubscribe(escaped(wiki)).unwrap()
            // Drop it from the cached list too, so a sidebar that isn't
            // reloading doesn't keep offering a wiki the user just left.
            _wikiList.value = _wikiList.value.filterNot { it.id == wiki || it.fingerprint == wiki }
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /** The wiki's shareable link, built by the server. */
    suspend fun shareWiki(wiki: String): String {
        return try {
            api.share(escaped(wiki)).unwrap().link
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun syncWiki(wiki: String) {
        try {
            api.sync(escaped(wiki)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun deleteWiki(wiki: String) {
        try {
            api.deleteWiki(escaped(wiki)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun renameWiki(wiki: String, name: String) {
        try {
            api.renameWiki(escaped(wiki), name).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun getSettings(wiki: String): SettingsResponse {
        return try {
            api.getSettings(escaped(wiki)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun setSetting(wiki: String, name: String, value: String) {
        try {
            api.setSetting(escaped(wiki), name, value).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun getReplicas(wiki: String): List<Replica> {
        return try {
            api.listReplicas(escaped(wiki)).unwrap().replicas
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun removeReplica(wiki: String, replica: String) {
        try {
            api.removeReplica(escaped(wiki), replica).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun getAccess(wiki: String): List<AccessRule> {
        return try {
            api.listAccess(escaped(wiki)).unwrap().rules
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun setAccess(wiki: String, subject: String, level: String) {
        try {
            api.setAccess(escaped(wiki), subject, level).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun revokeAccess(wiki: String, subject: String) {
        try {
            api.revokeAccess(escaped(wiki), subject).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun searchUsers(query: String): List<User> {
        return try {
            api.searchUsers(query).unwrap().results
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun listGroups(): List<Group> {
        return try {
            api.listGroups().unwrap().groups
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun getRedirects(wiki: String): List<Redirect> {
        return try {
            api.listRedirects(escaped(wiki)).unwrap().redirects
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun setRedirect(wiki: String, source: String, target: String) {
        try {
            api.setRedirect(escaped(wiki), source, target).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun deleteRedirect(wiki: String, source: String) {
        try {
            api.deleteRedirect(escaped(wiki), source).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /**
     * Mint this wiki's feed token. As with [globalRssToken] the answer may say
     * `exists` instead of carrying a token.
     */
    suspend fun wikiRssToken(wiki: String, mode: String, regenerate: Boolean = false): RssTokenResponse {
        return try {
            api.createRssToken(wiki, mode, if (regenerate) "1" else "0").unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    // ---- Pages ----

    suspend fun getPage(wiki: String, slug: String): PageFetchResponse {
        return try {
            api.getPage(escaped(wiki), escaped(slug)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun editPage(
        wiki: String,
        slug: String,
        title: String,
        content: String,
        comment: String,
        version: Int? = null,
    ): PageEditResponse {
        return try {
            api.editPage(escaped(wiki), escaped(slug), title, content, comment, version?.toString()).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun createPage(
        wiki: String,
        slug: String,
        title: String,
        content: String,
    ): NewPageResponse {
        return try {
            api.createPage(escaped(wiki), slug, title, content).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun deletePage(wiki: String, slug: String): PageDeleteResponse {
        return try {
            api.deletePage(escaped(wiki), escaped(slug)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun renamePage(
        wiki: String,
        slug: String,
        newSlug: String,
        createRedirect: Boolean,
    ): RenamePageResult {
        return try {
            val r = api.renamePage(
                wiki = escaped(wiki),
                page = escaped(slug),
                slug = newSlug,
                redirects = if (createRedirect) "true" else "false").unwrap()
            RenamePageResult(
                renamed = r.renamed.map { it.new },
                updatedLinks = r.links.updated,
            )
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun revertPage(
        wiki: String,
        slug: String,
        version: Int,
        comment: String,
    ): PageRevertResponse {
        return try {
            api.revertPage(escaped(wiki), escaped(slug), version, comment).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /** A page of [slug]'s history: the first, or the one [cursor] (an answer's `next`) starts. */
    suspend fun getHistory(wiki: String, slug: String, limit: Int, cursor: String?): PageHistoryResponse {
        return try {
            api.getPageHistory(escaped(wiki), escaped(slug), limit, cursor).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun getRevision(
        wiki: String,
        slug: String,
        version: Int,
    ): PageRevisionResponse {
        return try {
            api.getPageRevision(escaped(wiki), escaped(slug), version).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    // ---- Tags ----

    suspend fun getTags(wiki: String): List<Tag> {
        return try {
            api.listTags(escaped(wiki)).unwrap().tags
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun getPagesForTag(wiki: String, tag: String): TagPagesResponse {
        return try {
            api.listTagPages(escaped(wiki), escaped(tag)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun addTag(wiki: String, slug: String, tag: String) {
        try {
            api.addTag(escaped(wiki), escaped(slug), tag).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun removeTag(wiki: String, slug: String, tag: String) {
        try {
            api.removeTag(escaped(wiki), escaped(slug), tag).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    // ---- Search + changes ----

    suspend fun search(wiki: String, query: String): SearchResponse {
        return try {
            api.search(escaped(wiki), query).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /** A page of the wiki's recent changes: the first, or the one [cursor] (an answer's `next`) starts. */
    suspend fun getChanges(wiki: String, limit: Int, cursor: String?): ChangesResponse {
        return try {
            api.getChanges(escaped(wiki), limit, cursor).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    // ---- Comments ----

    suspend fun getComments(wiki: String, slug: String): CommentsResponse {
        return try {
            api.getPageComments(escaped(wiki), escaped(slug)).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun createComment(
        wiki: String,
        slug: String,
        body: String,
        parent: String?,
        files: List<File>?,
        tracker: UploadTracker? = null,
    ): CommentCreateResponse {
        return try {
            val bodyPart = body.toRequestBody(text)
            val parentPart = parent?.toRequestBody(text)
            val fileParts = files.orEmpty().map { multipart("files", it, tracker) }
            api.createComment(
                wiki = escaped(wiki),
                page = escaped(slug),
                body = bodyPart,
                parent = parentPart,
                files = fileParts).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun editComment(
        wiki: String,
        slug: String,
        id: String,
        body: String,
    ): CommentEditResponse {
        return try {
            api.editComment(escaped(wiki), escaped(slug), id, body).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun deleteComment(wiki: String, slug: String, id: String) {
        try {
            api.deleteComment(escaped(wiki), escaped(slug), id).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    // ---- Attachments ----

    suspend fun getAttachments(wiki: String, slug: String): List<Attachment> {
        return try {
            api.listAttachments(escaped(wiki), slug).unwrap().attachments
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    /** Attachment [id] of [wiki], streamed; the caller closes it. */
    suspend fun attachmentFile(wiki: String, id: String): ResponseBody =
        try {
            api.getAttachmentFile(escaped(wiki), escaped(id)).unwrapRaw()
        } catch (e: Exception) {
            throw e.toMochiError()
        }

    suspend fun uploadAttachments(
        wiki: String,
        files: List<File>,
        tracker: UploadTracker? = null,
    ): List<Attachment> {
        return try {
            val fileParts = files.map { multipart("files", it, tracker) }
            api.uploadAttachments(escaped(wiki), fileParts).unwrap().attachments
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun updateAttachment(wiki: String, id: String, caption: String): Attachment {
        return try {
            api.updateAttachment(escaped(wiki), id, caption).unwrap().attachment
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    suspend fun deleteAttachment(wiki: String, id: String) {
        try {
            api.deleteAttachment(escaped(wiki), id).unwrap()
        } catch (e: Exception) {
            throw e.toMochiError()
        }
    }

    private fun multipart(field: String, file: File, tracker: UploadTracker? = null): MultipartBody.Part =
        fileStore.filePart(field, file, tracker = tracker)
}
