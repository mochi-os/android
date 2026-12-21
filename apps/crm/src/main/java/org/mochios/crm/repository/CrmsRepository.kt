// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.repository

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
import org.mochios.android.files.UploadTracker
import org.mochios.android.launcher.Shortcuts
import org.mochios.android.model.AccessRule
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.files.FileRepository
import org.mochios.android.files.FileStore
import org.mochios.android.util.Turns
import org.mochios.crm.api.CreateObjectRequest
import org.mochios.crm.api.CrmsApi
import org.mochios.crm.api.HierarchyRequest
import org.mochios.crm.api.MoveObjectRequest
import org.mochios.crm.api.MovedRank
import org.mochios.crm.api.SetValueRequest
import org.mochios.crm.api.SubscribeRequest
import org.mochios.crm.api.UpdateClassRequest
import org.mochios.crm.api.UpdateCrmRequest
import org.mochios.crm.api.UpdateFieldRequest
import org.mochios.crm.api.UpdateObjectRequest
import org.mochios.crm.api.UpdateOptionRequest
import org.mochios.crm.api.UpdateViewRequest
import org.mochios.crm.api.UnsubscribeRequest
import org.mochios.crm.api.WarmExportResponse
import org.mochios.crm.model.Activity
import org.mochios.crm.model.FieldOption
import org.mochios.crm.model.Group
import org.mochios.crm.model.Link
import org.mochios.crm.model.Person
import org.mochios.crm.model.Crm
import org.mochios.crm.model.CrmClass
import org.mochios.crm.model.CrmDetails
import org.mochios.crm.model.CrmField
import org.mochios.crm.model.CrmObject
import org.mochios.crm.model.CrmView
import org.mochios.crm.model.Template
import org.mochios.crm.util.hierarchyParameter
import java.io.File
import javax.inject.Inject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Singleton

@Singleton
class CrmsRepository @Inject constructor(
    private val api: CrmsApi,
    fileStore: FileStore,
    @param:ApplicationContext private val context: Context,
    session: SessionManager,
) : FileRepository(fileStore) {
    // In-memory cache
    // Concurrent: the view models fill and read these from parallel coroutines.
    private val crmInfoCache = ConcurrentHashMap<String, Pair<CrmDetails, Long>>()
    private val objectsCache = ConcurrentHashMap<String, Pair<List<CrmObject>, Long>>()
    // Watched object ids for the local user, keyed by crm, from the last objects fetch.
    private val watchedCache = ConcurrentHashMap<String, List<String>>()
    // The names of the people the items name, keyed by crm, from the last objects fetch.
    private val namedCache = ConcurrentHashMap<String, Map<String, String>>()
    private val cacheMaxAge = 60_000L // 1 minute

    // The caches hold one account's CRMs, keyed by id alone, so they are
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
        crmInfoCache.clear()
        objectsCache.clear()
        watchedCache.clear()
        namedCache.clear()
    }

    /** Where the board's moves and reparents wait their turn, by CRM. */
    private val turns = Turns { generation.get() }

    /**
     * Runs [write] once every write [queue]d for [crmId] before it has run,
     * outliving the screen that asked for it; a board opened again on the
     * CRM waits behind those the closed one left. A write whose turn comes
     * after the signed-in account has changed is not sent: [dropped] runs
     * in its place.
     */
    fun queue(crmId: String, dropped: () -> Unit = {}, write: suspend () -> Unit): Job =
        turns.queue(crmId, dropped, write)

    fun getCachedCrmInfo(crmId: String): CrmDetails? {
        val (details, ts) = crmInfoCache[crmId] ?: return null
        if (System.currentTimeMillis() - ts > cacheMaxAge) return null
        return details
    }

    fun getCachedObjects(crmId: String): List<CrmObject>? {
        val (objects, ts) = objectsCache[crmId] ?: return null
        if (System.currentTimeMillis() - ts > cacheMaxAge) return null
        return objects
    }

    /**
     * The board's list whatever its age, for an item's parent and link
     * pickers: the board keeps it current while it follows the frames, and
     * drops it ([forgetObjects]) when it cannot. An item opened a minute after
     * the board loaded used to download the whole list again for them.
     */
    fun getHeldObjects(crmId: String): List<CrmObject>? = objectsCache[crmId]?.first

    /** Drops the held list: the board missed a change to it, or has gone. */
    fun forgetObjects(crmId: String) {
        objectsCache.remove(crmId)
    }

    // ---- Crms ----

    /** The user's CRMs, which those pinned to the home screen are brought into line with. */
    suspend fun listCrms(): List<Crm> =
        api.listCrms().unwrap().crms.also { crms ->
            Shortcuts.reconcile(context, "crm", Shortcuts.paths(crms, { it.name }) { listOf(it.id, it.fingerprint) })
        }

    suspend fun createCrm(
        name: String,
        description: String? = null,
        privacy: String = "private",
        readable: Boolean = false,
        template: String? = null
    ): Crm {
        val r = api.createCrm(name, description, privacy, readable.toString(), template).unwrap()
        // Prefer the nested crm when the backend sends one; otherwise build it
        // from the flat id and fingerprint. Only the identity comes back here —
        // callers reload the list for the rest.
        return r.crm ?: Crm(id = r.id, fingerprint = r.fingerprint)
    }

    suspend fun getTemplates(): List<Template> =
        api.getTemplates().unwrap().templates

    suspend fun searchDirectory(query: String): List<Crm> =
        api.searchDirectory(query).unwrap()

    /** The CRMs the directory recommends, each with its blurb as its description. */
    suspend fun getRecommendations(): List<Crm> =
        api.getRecommendations().unwrap().crms.map { recommended ->
            Crm(
                id = recommended.id,
                fingerprint = recommended.fingerprint,
                name = recommended.name,
                description = recommended.blurb,
                server = recommended.server,
            )
        }

    suspend fun probe(url: String): Crm =
        api.probe(url).unwrap()

    /**
     * Subscribes to [crm]; returns the id to route to, preferring the
     * fingerprint the server reports.
     */
    suspend fun subscribe(crm: String, server: String? = null, peer: String? = null): String {
        val response = api.subscribe(SubscribeRequest(crm = crm, server = server, peer = peer)).unwrap()
        return response.fingerprint.ifEmpty { response.id.ifEmpty { crm } }
    }

    suspend fun unsubscribe(crm: String) {
        api.unsubscribe(UnsubscribeRequest(crm = crm)).unwrap()
    }

    suspend fun searchUsers(query: String): List<Person> =
        api.searchUsers(query).unwrap().results

    suspend fun getGroups(): List<Group> =
        api.getGroups().unwrap().groups

    // ---- Crm Info ----

    suspend fun getCrmInfo(crmId: String): CrmDetails {
        val started = generation.get()
        val r = api.getCrmInfo(crmId).unwrap()
        val details = CrmDetails(
            crm = r.crm,
            classes = r.classes,
            fields = r.fields,
            options = r.options,
            views = r.views,
            hierarchy = r.hierarchy
        )
        crmInfoCache[crmId] = details to System.currentTimeMillis()
        // An account change that landed meanwhile takes it back out.
        if (generation.get() != started) crmInfoCache.remove(crmId)
        return details
    }

    suspend fun updateCrm(crmId: String, name: String? = null, description: String? = null) {
        api.updateCrm(crmId, UpdateCrmRequest(name = name, description = description)).unwrap()
    }

    suspend fun deleteCrm(crmId: String) {
        api.deleteCrm(crmId).unwrap()
    }

    suspend fun getPeople(crmId: String): List<Person> =
        api.getPeople(crmId).unwrap().people

    /** A shareable link for the CRM, from the `-/share` endpoint. */
    suspend fun getShareLink(crmId: String): String =
        api.getShareLink(crmId).unwrap().link

    suspend fun getAccess(crmId: String): List<AccessRule> =
        api.getAccess(crmId).unwrap().rules

    suspend fun setAccess(crmId: String, subject: String, level: String) {
        api.setAccess(crmId, subject, level).unwrap()
    }

    suspend fun revokeAccess(crmId: String, subject: String) {
        api.revokeAccess(crmId, subject).unwrap()
    }

    // ---- Objects ----

    suspend fun getObjects(crmId: String): List<CrmObject> {
        val started = generation.get()
        val response = api.getObjects(crmId).unwrap()
        objectsCache[crmId] = response.objects to System.currentTimeMillis()
        watchedCache[crmId] = response.watched
        namedCache[crmId] = response.people
        if (generation.get() != started) {
            objectsCache.remove(crmId)
            watchedCache.remove(crmId)
            namedCache.remove(crmId)
        }
        return response.objects
    }

    /** Watched object ids for the local user from the last [getObjects] fetch. */
    fun getWatched(crmId: String): List<String> = watchedCache[crmId] ?: emptyList()

    /**
     * The names of the people the items' user fields name, by entity id,
     * from the last [getObjects] fetch.
     */
    fun getNamed(crmId: String): Map<String, String> = namedCache[crmId] ?: emptyMap()

    /** Creates an object with its [values] (field id to value) in one request. */
    suspend fun createObject(
        crmId: String,
        classId: String,
        parent: String? = null,
        title: String,
        values: Map<String, String> = emptyMap(),
    ): CrmObject =
        api.createObject(
            crmId,
            CreateObjectRequest(
                classId = classId,
                title = title,
                parent = parent,
                values = values.takeIf { entries -> entries.isNotEmpty() },
            )
        ).unwrap()

    suspend fun getObject(crmId: String, objectId: String): CrmObject {
        val response = api.getObject(crmId, objectId).unwrap()
        // Values arrive beside the object, not within it.
        return response.`object`.copy(values = response.values)
    }

    /**
     * Moves [objectId] under [parent], or to the top level for "". Answers
     * the keys the change wrote: a new parent gives the object a key after
     * its new siblings. A server that predates that answers none.
     */
    suspend fun updateObject(crmId: String, objectId: String, parent: String): List<MovedRank> =
        api.updateObject(crmId, objectId, UpdateObjectRequest(parent = parent)).unwrap().ranks.orEmpty()

    suspend fun deleteObject(crmId: String, objectId: String) {
        api.deleteObject(crmId, objectId).unwrap()
    }

    /**
     * Moves an object and answers every key the move wrote. [after] and
     * [before] are the objects it was dropped between, both sent: the server
     * places it beside the first of them still among what the move names.
     * [field] and [value] are named only when the move changes the column the
     * card is drawn in, and [rowField] and [rowValue] only when it changes the
     * lane (see CrmViewModel.sent). [scope], the parent whose children a move
     * that keeps its parent goes among, is named whenever the level drawn is
     * one parent's children; a new [parent] the move gives it is its own.
     */
    suspend fun moveObject(
        crmId: String,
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
        return api.moveObject(
            crmId,
            objectId,
            MoveObjectRequest(
                field = field,
                value = value,
                after = after,
                before = before,
                row = rowField?.let { JsonObject().apply { addProperty("field", it); addProperty("value", rowValue ?: "") }.toString() },
                parent = parent,
                clear = "true".takeIf { clear },
                scope = scope,
            )
        ).unwrap().ranks.orEmpty()
    }

    suspend fun setValue(crmId: String, objectId: String, fieldId: String, value: String) {
        api.setValue(crmId, objectId, fieldId, SetValueRequest(value)).unwrap()
    }

    // ---- Links ----

    data class LinksResult(val incoming: List<Link>, val outgoing: List<Link>)

    suspend fun getLinks(crmId: String, objectId: String): LinksResult {
        val response = api.getLinks(crmId, objectId).unwrap()
        return LinksResult(incoming = response.incoming, outgoing = response.outgoing)
    }

    suspend fun createLink(crmId: String, objectId: String, target: String, linktype: String) {
        api.createLink(crmId, objectId, target, linktype).unwrap()
    }

    suspend fun deleteLink(crmId: String, objectId: String, target: String, linktype: String) {
        api.deleteLink(crmId, objectId, target, linktype).unwrap()
    }

    // ---- Comments ----

    suspend fun getComments(crmId: String, objectId: String): List<Comment> =
        api.getComments(crmId, objectId).unwrap().comments

    suspend fun createComment(
        crmId: String,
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
        return api.createComment(crmId, objectId, contentBody, parentBody, fileParts).unwrap()
    }

    /**
     * Saves an edit of a comment: its text, the deletion of the attachments of
     * it [remove] names, and [files] added to them.
     */
    suspend fun updateComment(
        crmId: String,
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
        api.updateComment(crmId, objectId, commentId, contentBody, removeBody, fileParts).unwrap()
    }

    suspend fun deleteComment(crmId: String, objectId: String, commentId: String) {
        api.deleteComment(crmId, objectId, commentId).unwrap()
    }

    // ---- Attachments ----

    suspend fun getAttachments(crmId: String, objectId: String): List<Attachment> =
        api.getAttachments(crmId, objectId).unwrap().attachments

    suspend fun createAttachment(
        crmId: String,
        objectId: String,
        files: List<File>,
        tracker: UploadTracker? = null,
    ): List<Attachment> {
        val parts = fileStore.fileParts("files", files, tracker)
        return api.createAttachment(crmId, objectId, parts).unwrap().attachments
    }

    suspend fun deleteAttachment(crmId: String, objectId: String, attachmentId: String) {
        api.deleteAttachment(crmId, objectId, attachmentId).unwrap()
    }

    /** Copies [attachments] of other objects in the CRM onto [objectId], as a copy's Create does. */
    suspend fun copyAttachments(crmId: String, objectId: String, attachments: List<String>): List<Attachment> =
        api.copyAttachments(crmId, objectId, attachments.joinToString(",")).unwrap().attachments

    // ---- Activity ----

    /** [limit] of [objectId]'s activity entries from [offset], newest first. */
    suspend fun getActivity(crmId: String, objectId: String, limit: Int, offset: Int): List<Activity> =
        api.getActivity(crmId, objectId, limit, offset).unwrap().activities

    // ---- Watchers ----

    /** Whether the signed-in person watches [objectId]. */
    suspend fun getWatching(crmId: String, objectId: String): Boolean =
        api.getWatchers(crmId, objectId).unwrap().watching

    suspend fun addWatcher(crmId: String, objectId: String) {
        api.addWatcher(crmId, objectId).unwrap()
    }

    suspend fun removeWatcher(crmId: String, objectId: String) {
        api.removeWatcher(crmId, objectId).unwrap()
    }

    // ---- Design ----

    suspend fun exportDesign(crmId: String): JsonObject =
        api.exportDesign(crmId).unwrap()

    suspend fun importDesign(
        crmId: String,
        data: String? = null,
        template: String? = null,
        templateVersion: Int? = null
    ) {
        api.importDesign(crmId, data, template, templateVersion).unwrap()
    }

    /**
     * Stages the CRM's attachments for export; call again while the returned
     * `remaining` is above zero.
     */
    suspend fun warmExport(crmId: String): WarmExportResponse =
        api.warmExport(crmId).unwrap()

    /**
     * Streams the server-built backup zip into [destination]; true when the
     * whole zip was written.
     */
    suspend fun downloadExport(crmId: String, destination: Uri): Boolean {
        val body = api.exportData(crmId).unwrapRaw()
        return body.byteStream().use { stream -> fileStore.writeStream(destination, stream) }
    }

    /** Restores the objects held in a backup file, uploaded as a JSON part. */
    suspend fun importData(crmId: String, backupJson: String, tracker: UploadTracker? = null) {
        val part = fileStore.bytesPart(
            field = "file",
            fileName = "import.json",
            mimeType = "application/json",
            bytes = backupJson.toByteArray(),
            tracker = tracker,
        )
        api.importData(crmId, part).unwrap()
    }

    /**
     * Restores a whole backup archive: the file goes up untouched, and the
     * server applies the design it carries, then its objects and the
     * attachment bytes. Unwrapping the zip here would drop the attachments.
     */
    suspend fun importArchive(crmId: String, uri: Uri, tracker: UploadTracker? = null) {
        val file = stageFile(uri, "backup.zip") ?: throw IllegalStateException("cannot read backup")
        try {
            val part = fileStore.filePart("file", file, "application/zip", tracker)
            api.importData(crmId, part, "1".toRequestBody("text/plain".toMediaTypeOrNull())).unwrap()
        } finally {
            discardStaged(listOf(file))
        }
    }

    // ---- Views ----

    suspend fun createView(
        crmId: String,
        name: String,
        viewtype: String,
        columns: String? = null,
        rows: String? = null,
        filter: String? = null,
        sort: String? = null,
        direction: String? = null,
        classes: String? = null,
        border: String? = null
    ): CrmView = api.createView(crmId, name, viewtype, columns, rows, filter, sort, direction, classes, border).unwrap()

    suspend fun reorderViews(crmId: String, order: String) {
        api.reorderViews(crmId, order).unwrap()
    }

    suspend fun updateView(
        crmId: String,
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
            crmId,
            viewId,
            UpdateViewRequest(name, viewtype, columns, rows, filter, sort, direction, classes, border)
        ).unwrap()
    }

    suspend fun deleteView(crmId: String, viewId: String) {
        api.deleteView(crmId, viewId).unwrap()
    }

    // ---- Classes ----

    suspend fun createClass(crmId: String, name: String): CrmClass =
        api.createClass(crmId, name).unwrap()

    suspend fun updateClass(crmId: String, classId: String, name: String? = null, title: String? = null) {
        api.updateClass(crmId, classId, UpdateClassRequest(name = name, title = title)).unwrap()
    }

    suspend fun deleteClass(crmId: String, classId: String) {
        api.deleteClass(crmId, classId).unwrap()
    }

    // ---- Hierarchy ----

    /** Replaces the classes [classId] may sit under; an empty entry is the top level. */
    suspend fun setHierarchy(crmId: String, classId: String, parents: List<String>) {
        api.setHierarchy(crmId, classId, HierarchyRequest(hierarchyParameter(parents))).unwrap()
    }

    // ---- Fields ----

    suspend fun createField(
        crmId: String,
        classId: String,
        name: String,
        fieldtype: String,
        flags: String? = null,
    ): CrmField = api.createField(crmId, classId, name, fieldtype, flags).unwrap()

    suspend fun reorderFields(crmId: String, classId: String, order: String) {
        api.reorderFields(crmId, classId, order).unwrap()
    }

    suspend fun updateField(
        crmId: String,
        classId: String,
        fieldId: String,
        body: UpdateFieldRequest,
    ) {
        api.updateField(crmId, classId, fieldId, body).unwrap()
    }

    suspend fun deleteField(crmId: String, classId: String, fieldId: String) {
        api.deleteField(crmId, classId, fieldId).unwrap()
    }

    // ---- Options ----

    suspend fun createOption(
        crmId: String,
        classId: String,
        fieldId: String,
        name: String,
        colour: String? = null,
        icon: String? = null
    ): FieldOption = api.createOption(crmId, classId, fieldId, name, colour, icon).unwrap()

    suspend fun reorderOptions(crmId: String, classId: String, fieldId: String, order: String) {
        api.reorderOptions(crmId, classId, fieldId, order).unwrap()
    }

    suspend fun updateOption(
        crmId: String,
        classId: String,
        fieldId: String,
        optionId: String,
        name: String? = null,
        colour: String? = null,
        icon: String? = null
    ) {
        api.updateOption(crmId, classId, fieldId, optionId, UpdateOptionRequest(name, colour, icon)).unwrap()
    }

    suspend fun deleteOption(crmId: String, classId: String, fieldId: String, optionId: String) {
        api.deleteOption(crmId, classId, fieldId, optionId).unwrap()
    }
}
