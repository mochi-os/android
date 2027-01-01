// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.`object`

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.files.Upload
import org.mochios.android.files.UploadTracker
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.model.WebSocketEvent
import org.mochios.android.ui.components.LoadState
import org.mochios.android.ui.components.SaveStatus
import org.mochios.android.util.REFRESH_DEBOUNCE
import org.mochios.android.util.UnsavedEdits
import org.mochios.android.util.catching
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.REOPEN
import org.mochios.crm.model.Activity
import org.mochios.crm.model.Link
import org.mochios.crm.model.CrmObject
import org.mochios.crm.repository.CrmsRepository
import java.io.File
import javax.inject.Inject

/**
 * An object's activity as far as it has been read, newest first.
 *
 * @property entries The entries read, each once.
 * @property load Where the next page stands; a failed first page is shown in
 *   place of the list, with a retry.
 * @property more Whether the server may hold entries older than the last read.
 * @property pages How many pages have been read, which the next one's offset
 *   counts from.
 */
data class ActivityPages(
    val entries: List<Activity> = emptyList(),
    val load: LoadState = LoadState.Idle,
    val more: Boolean = false,
    val pages: Int = 0,
)

data class ObjectDetailUiState(
    val obj: CrmObject? = null,
    val comments: List<Comment> = emptyList(),
    /** Where the first reading of [comments] stands, so a failed one does not pass for an item with none. */
    val commentsLoad: LoadState = LoadState.Idle,
    val activity: ActivityPages = ActivityPages(),
    val attachments: List<Attachment> = emptyList(),
    /** Where the first reading of [attachments] stands. */
    val attachmentsLoad: LoadState = LoadState.Idle,
    val outgoingLinks: List<Link> = emptyList(),
    val incomingLinks: List<Link> = emptyList(),
    val isWatching: Boolean = false,
    val isLoading: Boolean = false,
    val error: MochiError? = null,
    val selectedTab: Int = 0,
    val saveStatus: SaveStatus = SaveStatus.Idle,
    val access: String = "",
    val siblingObjects: List<CrmObject> = emptyList(),
    val people: List<org.mochios.crm.model.Person> = emptyList()
)

@HiltViewModel
class ObjectDetailViewModel @Inject constructor(
    private val repository: CrmsRepository,
    private val sessionManager: SessionManager,
    private val webSocket: MochiWebSocket
) : ViewModel() {

    private val _uiState = MutableStateFlow(ObjectDetailUiState())
    val uiState: StateFlow<ObjectDetailUiState> = _uiState.asStateFlow()

    private val _identity = MutableStateFlow<String?>(null)

    /** The signed-in person's id, to tell their own comments from others'. */
    val identity: StateFlow<String?> = _identity.asStateFlow()

    init {
        viewModelScope.launch {
            val identity = sessionManager.getBoundIdentity()
            _identity.value = identity
        }
    }

    /**
     * Comments typed but not yet sent, by object. Held here, not in the sheet,
     * so one survives the sheet closing or its tab changing.
     */
    val drafts = CommentDrafts()

    /** The attachment changes of the comment edits under way, beside [drafts]' text. */
    val edits = CommentEdits()

    // Uploads in flight, by object: the sheet can switch object while one is
    // still going, and the object switched to must not show it.
    private val attachmentUploads = mutableMapOf<String, UploadTracker>()
    private val commentUploads = mutableMapOf<String, UploadTracker>()

    // The files of comment edits being saved, by comment.
    private val editUploads = mutableMapOf<String, UploadTracker>()

    private val _commentSaves = MutableStateFlow<Set<String>>(emptySet())

    /** Comments whose edit is being saved, whose editor holds still until it is answered. */
    val commentSaves: StateFlow<Set<String>> = _commentSaves.asStateFlow()

    /** Attachments being uploaded to [objectId], for its attachments section. */
    fun attachmentUpload(objectId: String): StateFlow<Upload?> =
        attachmentUploads.getOrPut(objectId) { UploadTracker() }.state

    /** The files of a comment being sent on [objectId], for its composer. */
    fun commentUpload(objectId: String): StateFlow<Upload?> =
        commentUploads.getOrPut(objectId) { UploadTracker() }.state

    /** The files an edit of [commentId] is saving, for its editor. */
    fun editUpload(commentId: String): StateFlow<Upload?> =
        editUploads.getOrPut(commentId) { UploadTracker() }.state

    private var debounceJobs = mutableMapOf<String, Job>()

    /** Edits the server may not have yet, which every read of the object keeps. */
    private val unsaved = UnsavedEdits()

    // Auto-save runs on a scope deliberately NOT tied to viewModelScope: a
    // save scheduled just before the user leaves the screen must still
    // complete. viewModelScope would cancel it in onCleared().
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeSaves = 0
    private var savedResetJob: Job? = null

    private val _saveFailed = MutableSharedFlow<MochiError>(extraBufferCapacity = 1)
    /** Emits when an auto-save write fails — the screen shows a toast. */
    val saveFailed: SharedFlow<MochiError> = _saveFailed.asSharedFlow()

    private val _actionFailed = MutableSharedFlow<MochiError>(extraBufferCapacity = 4)
    /**
     * Comment, attachment, link and watch failures while the sheet is open;
     * uiState.error only renders when no object is loaded.
     */
    val actionFailed: SharedFlow<MochiError> = _actionFailed.asSharedFlow()

    private var currentCrmId: String = ""
    private var currentObjectId: String = ""

    /**
     * Counts the sheet's openings and closings, so a page of activity read for
     * one opening is not kept by the next, even of the same object: its page
     * count is the earlier opening's, and would skip a page.
     */
    private var activityEpoch = 0
    /** The in-flight detail fetch, cancelled when the sheet switches object. */
    private var loadJob: Job? = null

    /** Pending background refetches, one per slice of the object. */
    private val refreshJobs = mutableMapOf<String, Job>()

    private var wsSubscriptionId: String? = null
    private var wsSubscribedCrmId: String = ""

    /**
     * Forget the open object as the sheet closes, after a delete included, so
     * the project's frames stop refetching slices of an object off screen.
     */
    fun close() {
        currentObjectId = ""
        activityEpoch++
        refreshJobs.values.forEach { job -> job.cancel() }
        refreshJobs.clear()
    }

    override fun onCleared() {
        super.onCleared()
        wsSubscriptionId?.let { webSocket.unsubscribe(it) }
    }

    fun loadWithInitialObject(crmId: String, objectId: String, initialObject: CrmObject?, access: String = "") {
        currentCrmId = crmId
        currentObjectId = objectId
        // Reset rather than copy: the previous selection's comments,
        // attachments, links and watchers would otherwise stay on screen while
        // the new object's header loads. Projects does the same. An object is
        // carried over only when it is the one being opened, with its edits
        // still waiting on their saves over the copy opened from, which the
        // board read before them, so typing on carries the earlier edit.
        val carried = (initialObject ?: _uiState.value.obj?.takeIf { current -> current.id == objectId })
            ?.let { obj -> withUnsaved(objectId, obj, emptySet()) }
        _uiState.value = ObjectDetailUiState(
            obj = carried,
            access = access,
            isLoading = carried == null,
            commentsLoad = LoadState.Loading,
            attachmentsLoad = LoadState.Loading,
        )
        activityEpoch++
        subscribeWebSocket(crmId)
        // Cancel a fetch still in flight for the object we just left, or a slow
        // response for A lands after the sheet switched to B and puts one
        // object's header above another's tabs.
        loadJob?.cancel()
        // The tabs name the object by the route's id, so they are read beside
        // the object rather than after it.
        loadComments()
        loadActivity()
        loadAttachments()
        loadWatchers()
        loadLinks()
        loadSiblingObjects()
        loadPeople()
        val sent = unsaved.waiting(objectId)
        loadJob = viewModelScope.launch {
            try {
                val fetched = repository.getObject(crmId, objectId)
                // Cancellation is cooperative and the tab loaders read the
                // current ids, so re-check before writing anything.
                if (currentCrmId != crmId || currentObjectId != objectId) return@launch
                _uiState.value = _uiState.value.copy(obj = withUnsaved(objectId, fetched, sent), isLoading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentCrmId != crmId || currentObjectId != objectId) return@launch
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    private fun subscribeWebSocket(crmId: String) {
        if (crmId.isBlank() || crmId == wsSubscribedCrmId) return
        wsSubscriptionId?.let { webSocket.unsubscribe(it) }
        wsSubscribedCrmId = crmId
        viewModelScope.launch {
            val url = sessionManager.getServerUrlBlocking()
            wsSubscriptionId = webSocket.subscribe(url, crmId, app = "crm") { event ->
                handleWebSocketEvent(event)
            }
        }
    }

    /**
     * Run [load] in the background after [REFRESH_DEBOUNCE], replacing any
     * pending run for the same [slice]: one save sends values/update and
     * object/update, and our own comment, link or attachment echoes back, so
     * each burst makes one fetch per slice.
     */
    private fun refreshSlice(slice: String, load: () -> Unit) {
        refreshJobs[slice]?.cancel()
        refreshJobs[slice] = viewModelScope.launch {
            delay(REFRESH_DEBOUNCE)
            load()
        }
    }

    private fun handleWebSocketEvent(event: WebSocketEvent) {
        if (currentObjectId.isBlank()) {
            return
        }
        // Filter to events scoped to the object we're currently displaying.
        // Some server events use "object" for the affected object id (comment/*,
        // attachment/*) while others use "id" (values/update, object/update,
        // object/delete) — handle both keys per event type.
        when (event.type) {
            // The socket was down: every slice its frames keep current is read
            // again.
            REOPEN -> {
                refreshSlice("object") { loadObjectOnly() }
                refreshSlice("comments") { loadComments() }
                refreshSlice("activity") { loadActivity() }
                refreshSlice("attachments") { loadAttachments() }
                refreshSlice("links") { loadLinks() }
            }
            "comment/create", "comment/update", "comment/delete" -> {
                if (event.objectId == currentObjectId) {
                    refreshSlice("comments") { loadComments() }
                    refreshSlice("activity") { loadActivity() }
                }
            }
            "values/update" -> {
                if (event.id == currentObjectId) {
                    refreshSlice("object") { loadObjectOnly() }
                    refreshSlice("activity") { loadActivity() }
                }
            }
            "object/update" -> {
                if (event.id == currentObjectId) {
                    refreshSlice("object") { loadObjectOnly() }
                    refreshSlice("activity") { loadActivity() }
                }
            }
            "attachment/create", "attachment/add" -> {
                if (event.objectId == currentObjectId) {
                    refreshSlice("attachments") { loadAttachments() }
                }
            }
            "attachment/delete", "attachment/remove" -> {
                // No object id on these events — refetch our slice unconditionally.
                // The list endpoint is scoped to the current object so this is cheap.
                refreshSlice("attachments") { loadAttachments() }
            }
            "link/create", "link/delete" -> {
                if (event.source == currentObjectId || event.target == currentObjectId) {
                    refreshSlice("links") { loadLinks() }
                }
            }
        }
    }

    /**
     * Reads the open object again after a frame. An answer for an object the
     * sheet has left is dropped.
     */
    private fun loadObjectOnly() {
        val crmId = currentCrmId
        val objectId = currentObjectId
        val sent = unsaved.waiting(objectId)
        viewModelScope.launch {
            try {
                val fetched = repository.getObject(crmId, objectId)
                if (currentCrmId != crmId || currentObjectId != objectId) return@launch
                _uiState.value = _uiState.value.copy(obj = withUnsaved(objectId, fetched, sent))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    /**
     * [fetched] as the sheet should show it: the server's values and parent,
     * emptied ones included, except where an edit of [objectId] waited on its
     * save when the read was sent, or waits now, which stays as the user left
     * it - a read must not undo an edit the server had not yet had when it
     * answered.
     */
    private fun withUnsaved(objectId: String, fetched: CrmObject, sent: Set<String?>): CrmObject {
        val shown = _uiState.value.obj?.takeIf { obj -> obj.id == objectId }
        return fetched.copy(
            values = unsaved.values(objectId, fetched.values, shown?.values, sent),
            parent = unsaved.parent(objectId, fetched.parent, shown?.parent, sent),
        )
    }

    fun selectTab(index: Int) {
        _uiState.value = _uiState.value.copy(selectedTab = index)
    }

    // ---- Values ----
    // (The title is just the class's title field — edited via setValue below,
    // the same as web. There is no separate title-update path.)

    /**
     * Values as the server last had them, by save key, while edits to them are
     * unsaved: a refused save puts this back, however many quick edits it
     * stood for.
     */
    private val held = mutableMapOf<String, Any?>()

    /**
     * Shows [value] at once and saves it. A refusal puts back what the server
     * had for a value picked from an option, a date, a person or a tick, by
     * [fieldtype], as the web does; typed text stays as typed, so a refusal
     * never throws it away.
     */
    fun setValue(fieldId: String, value: String, fieldtype: String = "") {
        val obj = _uiState.value.obj ?: return
        val crmId = currentCrmId
        val objectId = currentObjectId
        // Keyed by object too: the sheet can switch object while a save waits.
        val key = "$objectId/value_$fieldId"
        val picked = fieldtype in PICKED_FIELD_TYPES
        if (picked && key !in held) held[key] = obj.values[fieldId]
        val newValues = obj.values.toMutableMap()
        newValues[fieldId] = value
        _uiState.value = _uiState.value.copy(
            obj = obj.copy(values = newValues)
        )
        val undo = if (!picked) null else {
            {
                val before = held[key]
                val now = _uiState.value.obj
                // A refetch since has shown the server's own value, which stays.
                if (now != null && now.id == objectId && now.values[fieldId] == value) {
                    val values = now.values.toMutableMap()
                    if (before == null) values.remove(fieldId) else values[fieldId] = before
                    _uiState.value = _uiState.value.copy(obj = now.copy(values = values))
                }
            }
        }
        scheduleSave(key, undo = undo, edit = unsaved.value(objectId, fieldId, value)) {
            repository.setValue(crmId, objectId, fieldId, value)
        }
    }

    // ---- Comments ----

    /**
     * Reads the comments: as the item opens, after a change to them, and from
     * Retry. A failure is said until they have been read once; after that it
     * leaves them as they were.
     */
    fun loadComments() {
        val objectId = currentObjectId
        if (_uiState.value.commentsLoad is LoadState.Failed) {
            _uiState.value = _uiState.value.copy(commentsLoad = LoadState.Loading)
        }
        viewModelScope.launch {
            try {
                val comments = repository.getComments(currentCrmId, objectId)
                if (objectId != currentObjectId) return@launch
                _uiState.value = _uiState.value.copy(comments = comments, commentsLoad = LoadState.Idle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (objectId != currentObjectId || _uiState.value.commentsLoad == LoadState.Idle) return@launch
                _uiState.value = _uiState.value.copy(commentsLoad = LoadState.Failed(e.toMochiError()))
            }
        }
    }

    /** Stages any picked attachments, then posts the comment. */
    fun createComment(content: String, parent: String? = null, uris: List<Uri> = emptyList()) {
        val crmId = currentCrmId
        val objectId = currentObjectId
        val tracker = commentUploads.getOrPut(objectId) { UploadTracker() }
        viewModelScope.launch {
            tracker.track(uris) {
                try {
                    val files = repository.stageFiles(uris)
                    try {
                        repository.createComment(crmId, objectId, content, parent, files, tracker)
                        // Fetched before the upload ends, so the comment takes
                        // the place of the files in flight.
                        val comments = catching {
                            repository.getComments(crmId, objectId)
                        }.getOrNull()
                        if (objectId == currentObjectId) {
                            if (comments != null) {
                                _uiState.value = _uiState.value.copy(comments = comments, commentsLoad = LoadState.Idle)
                            } else {
                                refreshSlice("comments") { loadComments() }
                            }
                        }
                    } finally {
                        repository.discardStaged(files)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _actionFailed.tryEmit(e.toMochiError())
                }
            }
        }
    }

    /** The picked file's real name, for labelling a draft attachment. */
    suspend fun fileName(uri: Uri): String = repository.fileName(uri)

    /**
     * Saves [edit]: the comment's text, the deletion of the attachments it
     * names, and its picked files, staged and added. [saved] runs once the
     * server has it, which ends the edit; a refusal is said and the edit stays
     * open as it was. A second Save of the same comment while one is sent is
     * ignored, so its files are not added twice.
     */
    fun updateComment(edit: CommentEdit, saved: () -> Unit = {}) {
        val crmId = currentCrmId
        val objectId = currentObjectId
        if (edit.comment in _commentSaves.value) return
        _commentSaves.value = _commentSaves.value + edit.comment
        val tracker = editUploads.getOrPut(edit.comment) { UploadTracker() }
        viewModelScope.launch {
            try {
                tracker.track(edit.files) {
                    val files = repository.stageFiles(edit.files)
                    try {
                        repository.updateComment(crmId, objectId, edit.comment, edit.text, edit.remove, files, tracker)
                        // Read before the edit closes, so the comment shows as
                        // saved rather than as it was.
                        val comments = catching {
                            repository.getComments(crmId, objectId)
                        }.getOrNull()
                        if (objectId == currentObjectId) {
                            if (comments != null) {
                                _uiState.value = _uiState.value.copy(comments = comments, commentsLoad = LoadState.Idle)
                            } else {
                                refreshSlice("comments") { loadComments() }
                            }
                        }
                    } finally {
                        repository.discardStaged(files)
                    }
                }
                saved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            } finally {
                _commentSaves.value = _commentSaves.value - edit.comment
            }
        }
    }

    fun deleteComment(commentId: String) {
        viewModelScope.launch {
            try {
                repository.deleteComment(currentCrmId, currentObjectId, commentId)
                refreshSlice("comments") { loadComments() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    // ---- Activity ----

    /**
     * Reads the newest page of the activity: the first, or again after a
     * frame. Pages already read stay, so a change while the user reads older
     * entries does not take them away; an entry in both is kept once. A failed
     * read again leaves the list as it was; a failed first read is said.
     */
    private fun loadActivity() {
        val crmId = currentCrmId
        val objectId = currentObjectId
        val epoch = activityEpoch
        if (_uiState.value.activity.pages == 0) {
            setActivity { it.copy(load = LoadState.Loading) }
        }
        viewModelScope.launch {
            try {
                val page = repository.getActivity(crmId, objectId, ACTIVITY_PAGE, 0)
                if (epoch != activityEpoch) return@launch
                setActivity { shown ->
                    shown.copy(
                        entries = (page + shown.entries).distinctBy { entry -> entry.id },
                        load = if (shown.pages == 0) LoadState.Idle else shown.load,
                        more = if (shown.pages <= 1) page.size >= ACTIVITY_PAGE else shown.more,
                        pages = maxOf(shown.pages, 1),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch != activityEpoch) return@launch
                setActivity { shown ->
                    if (shown.pages == 0) shown.copy(load = LoadState.Failed(e.toMochiError())) else shown
                }
            }
        }
    }

    /**
     * Reads the next, older page of the activity, as the list's end comes
     * into view, or the first page again when that read failed. The offset
     * counts the pages read, so an entry logged since is read twice rather
     * than one skipped, and kept once.
     */
    fun loadOlderActivity() {
        val shown = _uiState.value.activity
        if (shown.load == LoadState.Loading) return
        if (shown.pages == 0) {
            loadActivity()
            return
        }
        if (!shown.more) return
        val crmId = currentCrmId
        val objectId = currentObjectId
        val epoch = activityEpoch
        setActivity { it.copy(load = LoadState.Loading) }
        viewModelScope.launch {
            try {
                val page = repository.getActivity(crmId, objectId, ACTIVITY_PAGE, shown.pages * ACTIVITY_PAGE)
                if (epoch != activityEpoch) return@launch
                setActivity { now ->
                    now.copy(
                        entries = (now.entries + page).distinctBy { entry -> entry.id },
                        load = LoadState.Idle,
                        more = page.size >= ACTIVITY_PAGE,
                        pages = shown.pages + 1,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch != activityEpoch) return@launch
                setActivity { now -> now.copy(load = LoadState.Failed(e.toMochiError())) }
            }
        }
    }

    private fun setActivity(change: (ActivityPages) -> ActivityPages) {
        _uiState.value = _uiState.value.copy(activity = change(_uiState.value.activity))
    }

    // A failure goes on to the mention field, which says why nothing was found.
    suspend fun searchUsers(query: String): List<org.mochios.android.ui.components.MentionSuggestion> =
        repository.searchUsers(query).map {
            org.mochios.android.ui.components.MentionSuggestion(id = it.id.toString(), name = it.name)
        }

    // PersonPicker expects List<User>. Person.id is an entity-id string; we
    // round-trip it via User.fingerprint since User.id is a (numeric) Int.
    suspend fun searchPeople(query: String): List<org.mochios.android.model.User> {
        return try {
            repository.searchUsers(query).map {
                org.mochios.android.model.User(id = 0, name = it.name, fingerprint = it.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- Attachments ----

    /** Reads the files, as [loadComments] does the comments. */
    fun loadAttachments() {
        val objectId = currentObjectId
        if (_uiState.value.attachmentsLoad is LoadState.Failed) {
            _uiState.value = _uiState.value.copy(attachmentsLoad = LoadState.Loading)
        }
        viewModelScope.launch {
            try {
                val attachments = repository.getAttachments(currentCrmId, objectId)
                if (objectId != currentObjectId) return@launch
                _uiState.value = _uiState.value.copy(attachments = attachments, attachmentsLoad = LoadState.Idle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (objectId != currentObjectId || _uiState.value.attachmentsLoad == LoadState.Idle) return@launch
                _uiState.value = _uiState.value.copy(attachmentsLoad = LoadState.Failed(e.toMochiError()))
            }
        }
    }

    /** Stages the picked files, then uploads them as attachments in one request. */
    fun createAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val crmId = currentCrmId
        val objectId = currentObjectId
        val tracker = attachmentUploads.getOrPut(objectId) { UploadTracker() }
        viewModelScope.launch {
            tracker.track {
                try {
                    val files = repository.stageFiles(uris)
                    try {
                        repository.createAttachment(crmId, objectId, files, tracker)
                        // Fetched before the upload ends, so the files go from
                        // in flight to the gallery with nothing blank between.
                        val attachments = catching {
                            repository.getAttachments(crmId, objectId)
                        }.getOrNull()
                        if (objectId == currentObjectId) {
                            if (attachments != null) {
                                _uiState.value =
                                    _uiState.value.copy(attachments = attachments, attachmentsLoad = LoadState.Idle)
                            } else {
                                refreshSlice("attachments") { loadAttachments() }
                            }
                        }
                    } finally {
                        repository.discardStaged(files)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _actionFailed.tryEmit(e.toMochiError())
                }
            }
        }
    }

    fun deleteAttachment(attachmentId: String) {
        viewModelScope.launch {
            try {
                repository.deleteAttachment(currentCrmId, currentObjectId, attachmentId)
                refreshSlice("attachments") { loadAttachments() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    // ---- Links ----

    private fun loadLinks() {
        val objectId = currentObjectId
        viewModelScope.launch {
            try {
                val result = repository.getLinks(currentCrmId, objectId)
                if (objectId != currentObjectId) return@launch
                _uiState.value = _uiState.value.copy(
                    incomingLinks = result.incoming,
                    outgoingLinks = result.outgoing
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    fun createLink(target: String, linktype: String) {
        viewModelScope.launch {
            try {
                repository.createLink(currentCrmId, currentObjectId, target, linktype)
                refreshSlice("links") { loadLinks() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    fun createReverseLink(source: String, linktype: String) {
        // Creates a link FROM source TO the current object (e.g. for "blocked by")
        viewModelScope.launch {
            try {
                repository.createLink(currentCrmId, source, currentObjectId, linktype)
                refreshSlice("links") { loadLinks() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    fun deleteOutgoingLink(target: String, linktype: String) {
        viewModelScope.launch {
            try {
                repository.deleteLink(currentCrmId, currentObjectId, target, linktype)
                refreshSlice("links") { loadLinks() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    fun deleteIncomingLink(source: String, linktype: String) {
        // To delete an incoming link, ask the source object to delete its outgoing link to us
        viewModelScope.launch {
            try {
                repository.deleteLink(currentCrmId, source, currentObjectId, linktype)
                refreshSlice("links") { loadLinks() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    // ---- People (crm members, used for resolving user-field display names) ----

    private fun loadPeople() {
        viewModelScope.launch {
            try {
                val people = repository.getPeople(currentCrmId)
                _uiState.value = _uiState.value.copy(people = people)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    // ---- Sibling objects (for parent / link pickers) ----

    private fun loadSiblingObjects() {
        viewModelScope.launch {
            try {
                val cached = repository.getHeldObjects(currentCrmId)
                if (cached != null) {
                    _uiState.value = _uiState.value.copy(siblingObjects = cached)
                    return@launch
                }
                val objects = repository.getObjects(currentCrmId)
                _uiState.value = _uiState.value.copy(siblingObjects = objects)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    // ---- Parent ----

    /** Shows the new parent at once; a refusal puts back the one the server had. */
    fun updateParent(newParent: String) {
        val obj = _uiState.value.obj ?: return
        val crmId = currentCrmId
        val objectId = currentObjectId
        val key = "$objectId/parent"
        if (key !in held) held[key] = obj.parent
        _uiState.value = _uiState.value.copy(obj = obj.copy(parent = newParent))
        val undo = {
            val before = held[key] as? String
            val now = _uiState.value.obj
            if (before != null && now != null && now.id == objectId && now.parent == newParent) {
                _uiState.value = _uiState.value.copy(obj = now.copy(parent = before))
            }
        }
        scheduleSave(key, delayMs = 0, undo = undo, edit = unsaved.parent(objectId, newParent)) {
            repository.updateObject(crmId, objectId, parent = newParent)
        }
    }

    // ---- Watchers ----

    private fun loadWatchers() {
        val objectId = currentObjectId
        viewModelScope.launch {
            try {
                val watching = repository.getWatching(currentCrmId, objectId)
                if (objectId != currentObjectId) return@launch
                _uiState.value = _uiState.value.copy(isWatching = watching)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    /** Watching flips on the tap and back, with the error, if the server refuses. */
    fun toggleWatch() {
        val watching = _uiState.value.isWatching
        val crmId = currentCrmId
        val objectId = currentObjectId
        _uiState.value = _uiState.value.copy(isWatching = !watching)
        viewModelScope.launch {
            try {
                if (watching) {
                    repository.removeWatcher(crmId, objectId)
                } else {
                    repository.addWatcher(crmId, objectId)
                }
                loadWatchers()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A later tap has flipped it since, and its own answer settles it.
                if (objectId == currentObjectId && _uiState.value.isWatching != watching) {
                    _uiState.value = _uiState.value.copy(isWatching = watching)
                }
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    // ---- Helpers ----

    // Debounced auto-save: coalesces rapid edits to the same key, tracks
    // saveStatus for the indicator, and signals saveFailed (→ toast) when
    // the write throws. Runs on saveScope so a pending write survives the
    // user navigating away before the debounce elapses.
    private fun scheduleSave(
        key: String,
        delayMs: Long = 500,
        undo: (() -> Unit)? = null,
        // The edit saved, which reads of the object keep until it answers.
        edit: UnsavedEdits.Edit? = null,
        save: suspend () -> Unit,
    ) {
        debounceJobs[key]?.cancel()
        val job = saveScope.launch {
            delay(delayMs)
            savedResetJob?.cancel()
            activeSaves++
            _uiState.value = _uiState.value.copy(saveStatus = SaveStatus.Saving)
            val failure = try {
                save()
                null
            } catch (e: CancellationException) {
                // A newer edit to the same key superseded this write: not a
                // failure, and the newer job owns the status from here.
                activeSaves--
                throw e
            } catch (e: Exception) {
                e.toMochiError()
            }
            activeSaves--
            if (edit != null) {
                if (failure == null) unsaved.saved(edit) else unsaved.refused(edit)
            }
            if (failure != null) undo?.invoke()
            held.remove(key)
            if (failure != null) {
                _saveFailed.tryEmit(failure)
                _uiState.value = _uiState.value.copy(saveStatus = SaveStatus.Error)
            } else if (activeSaves == 0) {
                _uiState.value = _uiState.value.copy(saveStatus = SaveStatus.Saved)
                savedResetJob = saveScope.launch {
                    delay(2000)
                    if (_uiState.value.saveStatus == SaveStatus.Saved) {
                        _uiState.value = _uiState.value.copy(saveStatus = SaveStatus.Idle)
                    }
                }
            }
        }
        debounceJobs[key] = job
        // Only the job that owns the slot clears it: a superseded job finishing
        // late must not drop its successor's entry.
        job.invokeOnCompletion { if (debounceJobs[key] === job) debounceJobs.remove(key) }
    }
}

/**
 * Field types whose value is picked from an option, a date, a person or a
 * tick: a refused save of one puts the old value back. A typed value is left
 * as typed, as on the web.
 */
private val PICKED_FIELD_TYPES = setOf("enumerated", "date", "user", "checkbox")

/** Activity entries read at a time: the server's default page, and the web's. */
internal const val ACTIVITY_PAGE = 100
