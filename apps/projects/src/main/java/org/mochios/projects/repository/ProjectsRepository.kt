// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.mochios.android.auth.SessionManager
import java.util.concurrent.atomic.AtomicInteger
import android.content.Context
import android.net.Uri
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.mochios.android.api.unwrap
import org.mochios.android.api.unwrapRaw
import org.mochios.android.launcher.Shortcuts
import org.mochios.android.model.AccessRule
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.files.FileRepository
import org.mochios.android.files.FileStore
import org.mochios.android.files.UploadTracker
import org.mochios.android.util.Turns
import org.mochios.projects.api.CreateObjectRequest
import org.mochios.projects.api.HierarchyRequest
import org.mochios.projects.api.MergeResponse
import org.mochios.projects.api.MoveObjectRequest
import org.mochios.projects.api.MovedRank
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.api.SetValueRequest
import org.mochios.projects.api.SubscribeRequest
import org.mochios.projects.api.UpdateClassRequest
import org.mochios.projects.api.UpdateFieldRequest
import org.mochios.projects.api.UpdateObjectRequest
import org.mochios.projects.api.UpdateOptionRequest
import org.mochios.projects.api.UpdateProjectRequest
import org.mochios.projects.api.UpdateViewRequest
import org.mochios.projects.api.UnsubscribeRequest
import org.mochios.projects.api.WarmExportResponse
import org.mochios.projects.model.Activity
import org.mochios.projects.model.Branch
import org.mochios.projects.model.FieldOption
import org.mochios.projects.model.Group
import org.mochios.projects.model.Link
import org.mochios.projects.model.MergeCheck
import org.mochios.projects.model.MergeRequest
import org.mochios.projects.model.Person
import org.mochios.projects.model.Project
import org.mochios.projects.model.ProjectClass
import org.mochios.projects.model.ProjectDetails
import org.mochios.projects.model.ProjectField
import org.mochios.projects.model.ProjectObject
import org.mochios.projects.model.ProjectView
import org.mochios.projects.model.Repository
import org.mochios.projects.model.Template
import java.io.File
import javax.inject.Inject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Singleton

@Singleton
class ProjectsRepository @Inject constructor(
    private val api: ProjectsApi,
    fileStore: FileStore,
    @param:ApplicationContext private val context: Context,
    session: SessionManager,
) : FileRepository(fileStore) {
    // In-memory cache
    // Concurrent: the view models fill and read these from parallel coroutines.
    private val projectInfoCache = ConcurrentHashMap<String, Pair<ProjectDetails, Long>>()
    private val objectsCache = ConcurrentHashMap<String, Pair<List<ProjectObject>, Long>>()
    // Watched object ids for the local user, keyed by project, from the last objects fetch.
    private val watchedCache = ConcurrentHashMap<String, List<String>>()
    // The names of the people the items name, keyed by project, from the last objects fetch.
    private val namedCache = ConcurrentHashMap<String, Map<String, String>>()
    private val cacheMaxAge = 60_000L // 1 minute

    // The caches hold one account's projects, keyed by id alone, so they are
    // emptied whenever the signed-in identity changes: the next account on the
    // phone was otherwise shown the previous one's within the minute. A read
    // begun before the change is not stored after it.
    private val generation = AtomicInteger()

    /** The identity the caches hold answers for. */
    @Volatile
    private var holder: String? = null

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            session.boundIdentity.collect { identity ->
                // From no account to one there is nothing to clear: signing
                // out cleared it. Clearing then would also drop the first read
                // of a cold start.
                if (identity != holder) {
                    if (holder != null) forget()
                    holder = identity
                }
            }
        }
    }

    private fun forget() {
        generation.incrementAndGet()
        projectInfoCache.clear()
        objectsCache.clear()
        watchedCache.clear()
        namedCache.clear()
    }

    /** Where the board's moves and reparents wait their turn, by project. */
    private val turns = Turns { generation.get() }

    /**
     * Runs [write] once every write [queue]d for [projectId] before it has run,
     * outliving the screen that asked for it; a board opened again on the
     * project waits behind those the closed one left. A write whose turn comes
     * after the signed-in account has changed is not sent: [dropped] runs
     * in its place.
     */
    fun queue(projectId: String, dropped: () -> Unit = {}, write: suspend () -> Unit): Job =
        turns.queue(projectId, dropped, write)

    fun getCachedProjectInfo(projectId: String): ProjectDetails? {
        val (details, ts) = projectInfoCache[projectId] ?: return null
        if (System.currentTimeMillis() - ts > cacheMaxAge) return null
        return details
    }

    fun getCachedObjects(projectId: String): List<ProjectObject>? {
        val (objects, ts) = objectsCache[projectId] ?: return null
        if (System.currentTimeMillis() - ts > cacheMaxAge) return null
        return objects
    }

    /**
     * The board's list whatever its age, for an item's parent and link
     * pickers: the board keeps it current while it follows the frames, and
     * drops it ([forgetObjects]) when it cannot. An item opened a minute after
     * the board loaded used to download the whole list again for them.
     */
    fun getHeldObjects(projectId: String): List<ProjectObject>? = objectsCache[projectId]?.first

    /** Drops the held list: the board missed a change to it, or has gone. */
    fun forgetObjects(projectId: String) {
        objectsCache.remove(projectId)
    }

    fun invalidateCache(projectId: String) {
        projectInfoCache.remove(projectId)
        objectsCache.remove(projectId)
        watchedCache.remove(projectId)
        namedCache.remove(projectId)
    }

    // ---- Projects ----

    /** The user's projects, which those pinned to the home screen are brought into line with. */
    suspend fun listProjects(): List<Project> =
        api.listProjects().unwrap().projects.also { projects ->
            Shortcuts.reconcile(context, "projects", Shortcuts.paths(projects, { it.name }) { listOf(it.id, it.fingerprint) })
        }

    suspend fun createProject(
        name: String,
        description: String? = null,
        prefix: String? = null,
        privacy: String = "private",
        readable: Boolean = false,
        template: String? = null
    ): Project {
        val r = api.createProject(name, description, prefix, privacy, readable.toString(), template).unwrap()
        // Prefer the nested project when the backend sends one; otherwise build
        // it from the flat id and fingerprint. Only the identity comes back
        // here — callers reload the list for the rest.
        return r.project ?: Project(id = r.id, fingerprint = r.fingerprint)
    }

    suspend fun getTemplates(): List<Template> =
        api.getTemplates().unwrap().templates

    suspend fun searchDirectory(query: String): List<Project> =
        api.searchDirectory(query).unwrap()

    /** The recommended projects, each with its blurb as the description a card shows. */
    suspend fun getRecommendations(): List<Project> =
        api.getRecommendations().unwrap().projects.map { recommendation ->
            Project(
                id = recommendation.id,
                fingerprint = recommendation.fingerprint,
                name = recommendation.name,
                description = recommendation.blurb,
                server = recommendation.server,
            )
        }

    suspend fun probe(url: String): Project =
        api.probe(url).unwrap()

    /**
     * Subscribes to [project]; returns the id to route to, preferring the
     * server's fingerprint over what was asked for.
     */
    suspend fun subscribe(project: String, server: String? = null, peer: String? = null): String {
        val response = api.subscribe(SubscribeRequest(project = project, server = server, peer = peer)).unwrap()
        return response.fingerprint.ifEmpty { response.id.ifEmpty { project } }
    }

    suspend fun unsubscribe(project: String) {
        api.unsubscribe(UnsubscribeRequest(project = project)).unwrap()
    }

    suspend fun searchUsers(query: String): List<Person> =
        api.searchUsers(query).unwrap().results

    suspend fun getGroups(): List<Group> =
        api.getGroups().unwrap().groups

    suspend fun getRepositories(): List<Repository> =
        api.getRepositories().unwrap().repositories

    suspend fun getBranches(repo: String): List<Branch> =
        api.getBranches(repo).unwrap().branches

    /** Whether [source] merges into [target]; a check that could not compare them throws its reason. */
    suspend fun checkMerge(repo: String, source: String, target: String): MergeCheck =
        api.checkMerge(repo, source, target).unwrap()

    suspend fun getDiff(repo: String, base: String, head: String): String =
        api.getDiff(repo, base, head).unwrap()

    /**
     * Merges [source] into [target]; with [request], the merge request it
     * completes, which the server records merged in the same call. The answer
     * says whether the merge was done and whether the request was recorded.
     */
    suspend fun merge(
        project: String,
        repo: String,
        source: String,
        target: String,
        message: String,
        method: String? = null,
        request: String? = null,
    ): MergeResponse = api.merge(repo, project, source, target, message, method, request).unwrap()

    suspend fun getDiffPreference(): String =
        api.getDiffPreference().unwrap().preference

    suspend fun setDiffPreference(preference: String) {
        api.setDiffPreference(preference).unwrap()
    }

    // ---- Project Info ----

    suspend fun getProjectInfo(projectId: String): ProjectDetails {
        val started = generation.get()
        val r = api.getProjectInfo(projectId).unwrap()
        val details = ProjectDetails(
            project = r.project,
            classes = r.classes,
            fields = r.fields,
            options = r.options,
            views = r.views,
            hierarchy = r.hierarchy
        )
        projectInfoCache[projectId] = details to System.currentTimeMillis()
        // An account change that landed meanwhile takes it back out.
        if (generation.get() != started) projectInfoCache.remove(projectId)
        return details
    }

    suspend fun updateProject(projectId: String, name: String? = null, description: String? = null, prefix: String? = null) {
        api.updateProject(projectId, UpdateProjectRequest(name, description, prefix)).unwrap()
    }

    suspend fun deleteProject(projectId: String) {
        api.deleteProject(projectId).unwrap()
    }

    suspend fun getPeople(projectId: String): List<Person> =
        api.getPeople(projectId).unwrap().people

    /** A shareable link for the project, from the `-/share` endpoint. */
    suspend fun getShareLink(projectId: String): String =
        api.getShareLink(projectId).unwrap().link

    suspend fun getAccess(projectId: String): List<AccessRule> =
        api.getAccess(projectId).unwrap().rules

    suspend fun setAccess(projectId: String, subject: String, level: String) {
        api.setAccess(projectId, subject, level).unwrap()
    }

    suspend fun revokeAccess(projectId: String, subject: String) {
        api.revokeAccess(projectId, subject).unwrap()
    }

    // ---- Objects ----

    suspend fun getObjects(projectId: String): List<ProjectObject> {
        val started = generation.get()
        val response = api.getObjects(projectId).unwrap()
        objectsCache[projectId] = response.objects to System.currentTimeMillis()
        watchedCache[projectId] = response.watched
        namedCache[projectId] = response.people
        if (generation.get() != started) {
            objectsCache.remove(projectId)
            watchedCache.remove(projectId)
            namedCache.remove(projectId)
        }
        return response.objects
    }

    /** Watched object ids for the local user from the last [getObjects] fetch. */
    fun getWatched(projectId: String): List<String> = watchedCache[projectId] ?: emptyList()

    /**
     * The names of the people the items' user fields name, by entity id,
     * from the last [getObjects] fetch.
     */
    fun getNamed(projectId: String): Map<String, String> = namedCache[projectId] ?: emptyMap()

    /**
     * Creates an object with its first [values], which the server validates
     * before it writes anything; returns the new object's id.
     */
    suspend fun createObject(
        projectId: String,
        classId: String,
        parent: String? = null,
        title: String,
        values: Map<String, String> = emptyMap(),
    ): String =
        api.createObject(projectId, CreateObjectRequest(classId, parent, title, values.ifEmpty { null })).unwrap().id

    suspend fun getObject(projectId: String, objectId: String): ProjectObject {
        val response = api.getObject(projectId, objectId).unwrap()
        // Values arrive beside the object, not within it.
        return response.`object`.copy(values = response.values)
    }

    /**
     * Changes the object's parent; "" puts it at the top level. Answers the
     * keys the change wrote: a new parent gives the object a key after its
     * new siblings. A server that predates that answers none.
     */
    suspend fun updateObject(projectId: String, objectId: String, parent: String? = null): List<MovedRank> =
        api.updateObject(projectId, objectId, UpdateObjectRequest(parent)).unwrap().ranks.orEmpty()

    suspend fun deleteObject(projectId: String, objectId: String) {
        api.deleteObject(projectId, objectId).unwrap()
    }

    /**
     * Moves an object and answers every key the move wrote. [after] and
     * [before] are the objects it was dropped between, both sent: the server
     * places it beside the first of them still among what the move names.
     * [field] and [value] are named only when the move changes the column the
     * card is drawn in, and [rowField] and [rowValue] only when it changes the
     * lane (see ProjectViewModel.sent). [scope], the parent whose children a
     * move that keeps its parent goes among, is named whenever the level drawn
     * is one parent's children; a new [parent] the move gives it is its own.
     */
    suspend fun moveObject(
        projectId: String,
        objectId: String,
        field: String? = null,
        value: String? = null,
        after: String? = null,
        before: String? = null,
        rowField: String? = null,
        rowValue: String? = null,
        parent: String? = null,
        clear: Boolean = false,
        scope: String? = null,
    ): List<MovedRank> {
        val row = rowField?.let { JsonObject().apply { addProperty("field", it); addProperty("value", rowValue ?: "") }.toString() }
        return api.moveObject(
            projectId, objectId,
            MoveObjectRequest(field, value, after, before, row, parent, clear = "true".takeIf { clear }, scope = scope)
        ).unwrap().ranks.orEmpty()
    }

    suspend fun setValue(projectId: String, objectId: String, fieldId: String, value: String) {
        api.setValue(projectId, objectId, fieldId, SetValueRequest(value)).unwrap()
    }

    // ---- Links ----

    data class LinksResult(val incoming: List<Link>, val outgoing: List<Link>)

    suspend fun getLinks(projectId: String, objectId: String): LinksResult {
        val response = api.getLinks(projectId, objectId).unwrap()
        return LinksResult(incoming = response.incoming, outgoing = response.outgoing)
    }

    suspend fun createLink(projectId: String, objectId: String, target: String, linktype: String) {
        api.createLink(projectId, objectId, target, linktype).unwrap()
    }

    suspend fun deleteLink(projectId: String, objectId: String, target: String, linktype: String) {
        api.deleteLink(projectId, objectId, target, linktype).unwrap()
    }

    // ---- Comments ----

    suspend fun getComments(projectId: String, objectId: String): List<Comment> =
        api.getComments(projectId, objectId).unwrap().comments

    suspend fun createComment(
        projectId: String,
        objectId: String,
        content: String,
        parent: String? = null,
        files: List<File> = emptyList(),
        tracker: UploadTracker? = null,
    ): Comment {
        val contentBody = content.toRequestBody("text/plain".toMediaTypeOrNull())
        val parentBody = parent?.toRequestBody("text/plain".toMediaTypeOrNull())
        // The server reads the multipart field "files" (attachment_save);
        // parts named anything else are silently dropped.
        val fileParts = fileStore.fileParts("files", files, tracker)
        return api.createComment(projectId, objectId, contentBody, parentBody, fileParts).unwrap()
    }

    /**
     * Saves an edit of a comment: its text, the deletion of the attachments of
     * it [remove] names, and [files] added to them.
     */
    suspend fun updateComment(
        projectId: String,
        objectId: String,
        commentId: String,
        content: String,
        remove: List<String> = emptyList(),
        files: List<File> = emptyList(),
        tracker: UploadTracker? = null,
    ) {
        val contentBody = content.toRequestBody("text/plain".toMediaTypeOrNull())
        // One JSON array of ids, and only when one is removed.
        val removeBody = remove.takeIf { ids -> ids.isNotEmpty() }?.let { ids ->
            JsonArray().apply { ids.forEach { id -> add(id) } }.toString()
                .toRequestBody("text/plain".toMediaTypeOrNull())
        }
        // Named "files", as the create sends them.
        val fileParts = fileStore.fileParts("files", files, tracker)
        api.updateComment(projectId, objectId, commentId, contentBody, removeBody, fileParts).unwrap()
    }

    suspend fun deleteComment(projectId: String, objectId: String, commentId: String) {
        api.deleteComment(projectId, objectId, commentId).unwrap()
    }

    // ---- Attachments ----

    suspend fun getAttachments(projectId: String, objectId: String): List<Attachment> =
        api.getAttachments(projectId, objectId).unwrap().attachments

    suspend fun createAttachment(
        projectId: String,
        objectId: String,
        files: List<File>,
        tracker: UploadTracker? = null,
    ): List<Attachment> {
        val parts = fileStore.fileParts("files", files, tracker)
        return api.createAttachment(projectId, objectId, parts).unwrap().attachments
    }

    suspend fun deleteAttachment(projectId: String, objectId: String, attachmentId: String) {
        api.deleteAttachment(projectId, objectId, attachmentId).unwrap()
    }

    /** Copies [attachments] of other objects in the project onto [objectId], as a copy's Create does. */
    suspend fun copyAttachments(projectId: String, objectId: String, attachments: List<String>): List<Attachment> =
        api.copyAttachments(projectId, objectId, attachments.joinToString(",")).unwrap().attachments

    // ---- Merge Requests ----

    suspend fun getRequests(projectId: String, objectId: String): List<MergeRequest> =
        api.getRequests(projectId, objectId).unwrap().requests

    suspend fun createRequest(
        projectId: String,
        objectId: String,
        repository: String,
        source: String,
        target: String,
        title: String,
        description: String? = null,
        draft: Boolean? = null,
        type: String? = null
    ): MergeRequest {
        val draftField = draft?.let { if (it) "1" else "0" }
        return api.createRequest(projectId, objectId, type, repository, source, target, title, description, draftField).unwrap()
    }

    suspend fun updateRequest(
        projectId: String,
        objectId: String,
        requestId: String,
        title: String? = null,
        description: String? = null,
        status: String? = null,
        draft: Boolean? = null
    ) {
        val draftField = draft?.let { if (it) "1" else "0" }
        api.updateRequest(projectId, objectId, requestId, title, description, status, draftField).unwrap()
    }

    suspend fun deleteRequest(projectId: String, objectId: String, requestId: String) {
        api.deleteRequest(projectId, objectId, requestId).unwrap()
    }

    // ---- Activity ----

    /** A page of [limit] entries of the object's history, newest first, from [offset]. */
    suspend fun getActivity(projectId: String, objectId: String, limit: Int, offset: Int): List<Activity> =
        api.getActivity(projectId, objectId, limit, offset).unwrap().activities

    // ---- Watchers ----

    /** Whether the signed-in person watches the object. */
    suspend fun isWatching(projectId: String, objectId: String): Boolean =
        api.getWatchers(projectId, objectId).unwrap().watching

    suspend fun addWatcher(projectId: String, objectId: String) {
        api.addWatcher(projectId, objectId).unwrap()
    }

    suspend fun removeWatcher(projectId: String, objectId: String) {
        api.removeWatcher(projectId, objectId).unwrap()
    }

    // ---- Design ----

    suspend fun exportDesign(projectId: String): JsonObject =
        api.exportDesign(projectId).unwrap()

    suspend fun importDesign(
        projectId: String,
        data: String? = null,
        template: String? = null,
        templateVersion: Int? = null
    ) {
        api.importDesign(projectId, data, template, templateVersion).unwrap()
    }

    // ---- Data ----

    suspend fun warmExport(projectId: String): WarmExportResponse =
        api.warmExport(projectId).unwrap()

    /**
     * Streams the server-built backup zip into [destination]; returns true when
     * all of it arrived.
     */
    suspend fun downloadExport(projectId: String, destination: Uri): Boolean {
        val body = api.exportData(projectId).unwrapRaw()
        return body.byteStream().use { stream -> fileStore.writeStream(destination, stream) }
    }

    suspend fun importData(projectId: String, backupJson: String, tracker: UploadTracker? = null) {
        val part = fileStore.bytesPart(
            field = "file",
            fileName = "import.json",
            mimeType = "application/json",
            bytes = backupJson.toByteArray(),
            tracker = tracker,
        )
        api.importData(projectId, part).unwrap()
    }

    /**
     * Restores a whole backup archive: the file goes up untouched, and the
     * server applies the design it carries, then its objects and the
     * attachment bytes. Unwrapping the zip here would drop the attachments.
     */
    suspend fun importArchive(projectId: String, uri: Uri, tracker: UploadTracker? = null) {
        val file = stageFile(uri, "backup.zip") ?: throw IllegalStateException("cannot read backup")
        try {
            val part = fileStore.filePart("file", file, "application/zip", tracker)
            api.importData(projectId, part, "1".toRequestBody("text/plain".toMediaTypeOrNull())).unwrap()
        } finally {
            discardStaged(listOf(file))
        }
    }

    // ---- Views ----

    suspend fun createView(
        projectId: String,
        name: String,
        viewtype: String,
        columns: String? = null,
        rows: String? = null,
        filter: String? = null,
        sort: String? = null,
        direction: String? = null,
        classes: String? = null,
        border: String? = null
    ): ProjectView = api.createView(projectId, name, viewtype, columns, rows, filter, sort, direction, classes, border).unwrap()

    suspend fun reorderViews(projectId: String, order: String) {
        api.reorderViews(projectId, order).unwrap()
    }

    suspend fun updateView(
        projectId: String,
        viewId: String,
        name: String? = null,
        viewtype: String? = null,
        columns: String? = null,
        rows: String? = null,
        filter: String? = null,
        sort: String? = null,
        direction: String? = null,
        classes: String? = null,
        border: String? = null
    ) {
        api.updateView(
            projectId, viewId,
            UpdateViewRequest(name, viewtype, columns, rows, filter, sort, direction, classes, border)
        ).unwrap()
    }

    suspend fun deleteView(projectId: String, viewId: String) {
        api.deleteView(projectId, viewId).unwrap()
    }

    // ---- Classes ----

    suspend fun createClass(projectId: String, name: String): ProjectClass =
        api.createClass(projectId, name).unwrap()

    suspend fun updateClass(projectId: String, classId: String, name: String? = null, title: String? = null, requests: String? = null) {
        api.updateClass(projectId, classId, UpdateClassRequest(name = name, title = title, requests = requests)).unwrap()
    }

    suspend fun deleteClass(projectId: String, classId: String) {
        api.deleteClass(projectId, classId).unwrap()
    }

    // ---- Hierarchy ----

    /** [parents] as [org.mochios.projects.util.hierarchyParameter] spells them. */
    suspend fun setHierarchy(projectId: String, classId: String, parents: String) {
        api.setHierarchy(projectId, classId, HierarchyRequest(parents)).unwrap()
    }

    // ---- Fields ----

    suspend fun createField(
        projectId: String,
        classId: String,
        name: String,
        fieldtype: String,
        flags: String? = null,
    ): ProjectField = api.createField(projectId, classId, name, fieldtype, flags).unwrap()

    suspend fun reorderFields(projectId: String, classId: String, order: String) {
        api.reorderFields(projectId, classId, order).unwrap()
    }

    suspend fun updateField(
        projectId: String,
        classId: String,
        fieldId: String,
        name: String? = null,
        flags: String? = null,
        card: Boolean? = null,
        position: String? = null,
        rows: String? = null,
        pattern: String? = null,
        minlength: Int? = null,
        maxlength: Int? = null
    ) {
        api.updateField(
            projectId, classId, fieldId,
            UpdateFieldRequest(name, flags, card, position, rows, pattern, minlength, maxlength)
        ).unwrap()
    }

    suspend fun deleteField(projectId: String, classId: String, fieldId: String) {
        api.deleteField(projectId, classId, fieldId).unwrap()
    }

    // ---- Options ----

    suspend fun createOption(
        projectId: String,
        classId: String,
        fieldId: String,
        name: String,
        colour: String? = null,
        icon: String? = null
    ): FieldOption = api.createOption(projectId, classId, fieldId, name, colour, icon).unwrap()

    suspend fun reorderOptions(projectId: String, classId: String, fieldId: String, order: String) {
        api.reorderOptions(projectId, classId, fieldId, order).unwrap()
    }

    suspend fun updateOption(
        projectId: String,
        classId: String,
        fieldId: String,
        optionId: String,
        name: String? = null,
        colour: String? = null,
        icon: String? = null
    ) {
        api.updateOption(projectId, classId, fieldId, optionId, UpdateOptionRequest(name, colour, icon)).unwrap()
    }

    suspend fun deleteOption(projectId: String, classId: String, fieldId: String, optionId: String) {
        api.deleteOption(projectId, classId, fieldId, optionId).unwrap()
    }
}
