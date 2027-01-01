// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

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
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.Upload
import org.mochios.android.files.UploadTracker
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
import org.mochios.projects.R
import org.mochios.projects.model.Activity
import org.mochios.projects.model.Branch
import org.mochios.projects.model.Link
import org.mochios.projects.model.MergeCheck
import org.mochios.projects.model.MergeRequest
import org.mochios.projects.model.ProjectObject
import org.mochios.projects.model.Repository
import org.mochios.projects.repository.ProjectsRepository
import java.io.File
import javax.inject.Inject

/** Entries in a page of an object's history, the server's default and the web's. */
internal const val ACTIVITY_PAGE = 100

/**
 * [first] then those of [second] it does not hold, by id: offset paging after
 * an edit repeats entries a page already brought.
 */
internal fun mergeActivity(first: List<Activity>, second: List<Activity>): List<Activity> =
    (first + second).distinctBy { entry -> entry.id }

data class ObjectDetailUiState(
    val obj: ProjectObject? = null,
    val comments: List<Comment> = emptyList(),
    /** Where the first reading of [comments] stands, so a failed one does not pass for an item with none. */
    val commentsLoad: LoadState = LoadState.Idle,
    /** The history read so far, newest first. */
    val activity: List<Activity> = emptyList(),
    /** Where reading the history's next page stands; the first page's failure included. */
    val activityLoad: LoadState = LoadState.Idle,
    /** Whether the server may hold older history than [activity]. */
    val activityMore: Boolean = true,
    val requests: List<MergeRequest> = emptyList(),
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
    val siblingObjects: List<ProjectObject> = emptyList(),
    val people: List<org.mochios.projects.model.Person> = emptyList(),
    val repositories: List<Repository> = emptyList()
)

@HiltViewModel
class ObjectDetailViewModel @Inject constructor(
    private val repository: ProjectsRepository,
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
     * Failures of what the open sheet does - comments, attachments, links,
     * merge requests; uiState.error only renders when no object is loaded.
     */
    val actionFailed: SharedFlow<MochiError> = _actionFailed.asSharedFlow()

    private var currentProjectId: String = ""
    private var currentObjectId: String = ""
    /** The in-flight detail fetch, cancelled when the sheet switches object. */
    private var loadJob: Job? = null

    /** Pending background refetches, one per slice of the object. */
    private val refreshJobs = mutableMapOf<String, Job>()

    /** The in-flight repository fetch, so [ensureRepositories] runs once. */
    private var repositoriesJob: Job? = null

    private var wsSubscriptionId: String? = null
    private var wsSubscribedProjectId: String = ""

    /**
     * Forget the open object as the sheet closes, after a delete included, so
     * the project's frames stop refetching slices of an object off screen.
     */
    fun close() {
        currentObjectId = ""
        refreshJobs.values.forEach { job -> job.cancel() }
        refreshJobs.clear()
    }

    override fun onCleared() {
        super.onCleared()
        wsSubscriptionId?.let { webSocket.unsubscribe(it) }
    }

    fun loadWithInitialObject(projectId: String, objectId: String, initialObject: ProjectObject?, access: String = "") {
        currentProjectId = projectId
        currentObjectId = objectId
        // Only carry over the object being opened; a previous selection's
        // detail would otherwise render until the fetch returns. Its edits
        // still waiting on their saves go over the copy opened from, which
        // the board read before them, so typing on carries the earlier edit.
        val carried = (initialObject ?: _uiState.value.obj?.takeIf { current -> current.id == objectId })
            ?.let { obj -> withUnsaved(objectId, obj, emptySet()) }
        _uiState.value = ObjectDetailUiState(
            obj = carried,
            access = access,
            isLoading = carried == null,
            commentsLoad = LoadState.Loading,
            attachmentsLoad = LoadState.Loading,
            // The signed-in person's repositories, not this object's: kept for
            // the next object, which ensureRepositories will not fetch again.
            repositories = _uiState.value.repositories,
        )
        activityPages = 0
        activityEpoch++
        subscribeWebSocket(projectId)
        // Cancel the previous object's fetch, or its late response overwrites
        // the header of the object now shown.
        loadJob?.cancel()
        // The tabs name the object by the route's id, so they are read beside
        // the object rather than after it.
        loadComments()
        loadActivity()
        loadRequests()
        loadAttachments()
        loadWatchers()
        loadLinks()
        loadSiblingObjects()
        loadPeople()
        val sent = unsaved.waiting(objectId)
        loadJob = viewModelScope.launch {
            try {
                val fetched = repository.getObject(projectId, objectId)
                // Cancellation is cooperative and the tab loaders below read the
                // current ids, so re-check before writing anything.
                if (currentProjectId != projectId || currentObjectId != objectId) return@launch
                _uiState.value = _uiState.value.copy(obj = withUnsaved(objectId, fetched, sent), isLoading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentProjectId != projectId || currentObjectId != objectId) return@launch
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    private fun subscribeWebSocket(projectId: String) {
        if (projectId.isBlank() || projectId == wsSubscribedProjectId) return
        wsSubscriptionId?.let { webSocket.unsubscribe(it) }
        wsSubscribedProjectId = projectId
        viewModelScope.launch {
            val url = sessionManager.getServerUrlBlocking()
            wsSubscriptionId = webSocket.subscribe(url, projectId, app = "projects") { event ->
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
                refreshSlice("requests") { loadRequests() }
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
            "request/create", "request/update" -> {
                // Event payload nests the request object under "request" which the
                // shared model doesn't expose. Refetch unconditionally — the list
                // endpoint is scoped to the current object server-side.
                refreshSlice("requests") { loadRequests() }
            }
            "request/delete" -> {
                if (event.objectId == null || event.objectId == currentObjectId) {
                    refreshSlice("requests") { loadRequests() }
                }
            }
            "link/create", "link/delete" -> {
                if (event.source == currentObjectId || event.target == currentObjectId) {
                    refreshSlice("links") { loadLinks() }
                }
            }
        }
    }

    private fun loadObjectOnly() {
        val projectId = currentProjectId
        val objectId = currentObjectId
        val sent = unsaved.waiting(objectId)
        viewModelScope.launch {
            try {
                val fetched = repository.getObject(projectId, objectId)
                // The sheet may have moved to another object while this was asked.
                if (currentProjectId != projectId || currentObjectId != objectId) return@launch
                _uiState.value = _uiState.value.copy(obj = withUnsaved(objectId, fetched, sent))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    /**
     * [fetched] as the sheet should show it: the server's values and parent,
     * except where an edit of [objectId] waited on its save when the read was
     * sent, or waits now, which stays as the user left it - a read must not
     * undo an edit the server had not yet had when it answered.
     */
    private fun withUnsaved(objectId: String, fetched: ProjectObject, sent: Set<String?>): ProjectObject {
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
        val projectId = currentProjectId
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
            repository.setValue(projectId, objectId, fieldId, value)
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
                val comments = repository.getComments(currentProjectId, objectId)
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
        val projectId = currentProjectId
        val objectId = currentObjectId
        val tracker = commentUploads.getOrPut(objectId) { UploadTracker() }
        viewModelScope.launch {
            tracker.track(uris) {
                try {
                    val files = repository.stageFiles(uris)
                    try {
                        repository.createComment(projectId, objectId, content, parent, files, tracker)
                        // Fetched before the upload ends, so the comment takes
                        // the place of the files in flight.
                        val comments = catching {
                            repository.getComments(projectId, objectId)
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
        val projectId = currentProjectId
        val objectId = currentObjectId
        if (edit.comment in _commentSaves.value) return
        _commentSaves.value = _commentSaves.value + edit.comment
        val tracker = editUploads.getOrPut(edit.comment) { UploadTracker() }
        viewModelScope.launch {
            try {
                tracker.track(edit.files) {
                    val files = repository.stageFiles(edit.files)
                    try {
                        repository.updateComment(projectId, objectId, edit.comment, edit.text, edit.remove, files, tracker)
                        // Read before the edit closes, so the comment shows as
                        // saved rather than as it was.
                        val comments = catching {
                            repository.getComments(projectId, objectId)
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
                repository.deleteComment(currentProjectId, currentObjectId, commentId)
                refreshSlice("comments") { loadComments() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    // ---- Activity ----

    /** Pages of the open object's history asked for and answered; the next page's offset counts them. */
    private var activityPages = 0

    /** Counts the objects opened, so a page read for one is not kept for the next. */
    private var activityEpoch = 0

    /**
     * Reads the history's first page. Once pages are held, the page read is
     * merged ahead of them, so a change shows at the top and the older pages
     * the user scrolled to stay.
     */
    private fun loadActivity() {
        val projectId = currentProjectId
        val objectId = currentObjectId
        val epoch = activityEpoch
        val first = activityPages == 0
        if (first) _uiState.value = _uiState.value.copy(activityLoad = LoadState.Loading)
        viewModelScope.launch {
            try {
                val page = repository.getActivity(projectId, objectId, ACTIVITY_PAGE, 0)
                if (epoch != activityEpoch) return@launch
                val state = _uiState.value
                if (activityPages == 0) activityPages = 1
                _uiState.value = state.copy(
                    activity = mergeActivity(page, state.activity),
                    activityLoad = if (first) LoadState.Idle else state.activityLoad,
                    activityMore = if (first) page.size >= ACTIVITY_PAGE else state.activityMore,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch != activityEpoch) return@launch
                // A failed first read is not an empty history; a failed
                // refresh leaves what is shown.
                if (first) _uiState.value = _uiState.value.copy(activityLoad = LoadState.Failed(e.toMochiError()))
            }
        }
    }

    /**
     * Reads the next page of the history as the list reaches its end, or the
     * first again after it failed.
     */
    fun loadMoreActivity() {
        val state = _uiState.value
        if (state.activityLoad == LoadState.Loading) return
        if (activityPages == 0) {
            loadActivity()
            return
        }
        if (!state.activityMore) return
        val projectId = currentProjectId
        val objectId = currentObjectId
        val epoch = activityEpoch
        val offset = activityPages * ACTIVITY_PAGE
        _uiState.value = state.copy(activityLoad = LoadState.Loading)
        viewModelScope.launch {
            try {
                val page = repository.getActivity(projectId, objectId, ACTIVITY_PAGE, offset)
                if (epoch != activityEpoch) return@launch
                activityPages++
                _uiState.value = _uiState.value.copy(
                    activity = mergeActivity(_uiState.value.activity, page),
                    activityLoad = LoadState.Idle,
                    activityMore = page.size >= ACTIVITY_PAGE,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch != activityEpoch) return@launch
                _uiState.value = _uiState.value.copy(activityLoad = LoadState.Failed(e.toMochiError()))
            }
        }
    }

    // ---- Requests ----

    private fun loadRequests() {
        val objectId = currentObjectId
        viewModelScope.launch {
            try {
                val requests = repository.getRequests(currentProjectId, objectId)
                if (objectId != currentObjectId) return@launch
                _uiState.value = _uiState.value.copy(requests = requests)
                if (requests.isNotEmpty()) {
                    ensureRepositories()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    /**
     * Opens a merge request; [onDone] reports whether the server took it, so
     * its dialog closes on success and keeps what was typed on a refusal.
     */
    fun createRequest(
        repository: String,
        source: String,
        target: String,
        title: String,
        description: String?,
        draft: Boolean,
        onDone: (Boolean) -> Unit = {},
    ) {
        val projectId = currentProjectId
        val objectId = currentObjectId
        viewModelScope.launch {
            try {
                this@ObjectDetailViewModel.repository.createRequest(
                    projectId, objectId,
                    repository, source, target, title, description, draft
                )
                onDone(true)
                refreshSlice("requests") { loadRequests() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onDone(false)
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    fun updateRequest(requestId: String, title: String?, description: String?, status: String?, draft: Boolean?) {
        viewModelScope.launch {
            try {
                repository.updateRequest(
                    currentProjectId, currentObjectId, requestId,
                    title, description, status, draft
                )
                refreshSlice("requests") { loadRequests() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    /**
     * Fills [ObjectDetailUiState.repositories] once, so a request can name the
     * repository it runs against instead of showing the bare id it stores.
     * Safe to call on every open; a fetch already made is not repeated.
     */
    fun ensureRepositories() {
        if (repositoriesJob != null || _uiState.value.repositories.isNotEmpty()) return
        repositoriesJob = viewModelScope.launch {
            try {
                val repositories = repository.getRepositories()
                _uiState.value = _uiState.value.copy(repositories = repositories)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                repositoriesJob = null
            }
        }
    }

    suspend fun loadBranches(repo: String): List<Branch> = try {
        repository.getBranches(repo)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    fun deleteRequest(requestId: String) {
        viewModelScope.launch {
            try {
                repository.deleteRequest(currentProjectId, currentObjectId, requestId)
                refreshSlice("requests") { loadRequests() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    private val _mergeCheck = MutableStateFlow<MergeCheck?>(null)
    val mergeCheck: StateFlow<MergeCheck?> = _mergeCheck.asStateFlow()

    private val _isCheckingMerge = MutableStateFlow(false)
    val isCheckingMerge: StateFlow<Boolean> = _isCheckingMerge.asStateFlow()

    /** Why the last merge check could not compare the branches, shown in place of its answer. */
    private val _mergeCheckError = MutableStateFlow<MochiError?>(null)
    val mergeCheckError: StateFlow<MochiError?> = _mergeCheckError.asStateFlow()

    private val _mergeSuccess = MutableStateFlow(false)
    val mergeSuccess: StateFlow<Boolean> = _mergeSuccess.asStateFlow()

    fun checkMerge(repo: String, source: String, target: String) {
        viewModelScope.launch {
            _isCheckingMerge.value = true
            _mergeCheck.value = null
            _mergeCheckError.value = null
            try {
                _mergeCheck.value = repository.checkMerge(repo, source, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _mergeCheckError.value = e.toMochiError()
            } finally {
                _isCheckingMerge.value = false
            }
        }
    }

    /**
     * Merges the request's branches, and has the server record the request
     * merged in the same call, which alone may set it merged. A merge that
     * met conflicts the check did not see is said, with them; one done whose
     * request is not recorded yet is said too.
     */
    fun performMerge(repo: String, source: String, target: String, message: String, method: String, requestId: String) {
        // Taken now: the sheet may close while the merge runs, and close()
        // forgets the open object.
        val projectId = currentProjectId
        viewModelScope.launch {
            try {
                val answer = repository.merge(projectId, repo, source, target, message, method, requestId)
                if (!answer.success) {
                    // The branches moved since the check: Merge is no longer
                    // offered, and the conflicts are listed in its place.
                    _mergeCheck.value = (_mergeCheck.value ?: MergeCheck()).copy(canMerge = false, conflicts = answer.conflicts)
                    _actionFailed.tryEmit(MochiError.Local(R.string.projects_request_merge_failed))
                    return@launch
                }
                if (answer.recorded != true) {
                    _actionFailed.tryEmit(MochiError.Local(R.string.projects_request_merge_unrecorded))
                }
                _mergeSuccess.value = true
                refreshSlice("requests") { loadRequests() }
            } catch (e: Exception) {
                // uiState.error only renders while no object is loaded; the
                // sheet toasts this flow.
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    fun clearMergeState() {
        _mergeCheck.value = null
        _mergeCheckError.value = null
        _mergeSuccess.value = false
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
                val attachments = repository.getAttachments(currentProjectId, objectId)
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
        val projectId = currentProjectId
        val objectId = currentObjectId
        val tracker = attachmentUploads.getOrPut(objectId) { UploadTracker() }
        viewModelScope.launch {
            tracker.track {
                try {
                    val files = repository.stageFiles(uris)
                    try {
                        repository.createAttachment(projectId, objectId, files, tracker)
                        // Fetched before the upload ends, so the files go from
                        // in flight to the gallery with nothing blank between.
                        val attachments = catching {
                            repository.getAttachments(projectId, objectId)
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
                repository.deleteAttachment(currentProjectId, currentObjectId, attachmentId)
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
                val result = repository.getLinks(currentProjectId, objectId)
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
                repository.createLink(currentProjectId, currentObjectId, target, linktype)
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
                repository.createLink(currentProjectId, source, currentObjectId, linktype)
                refreshSlice("links") { loadLinks() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    fun deleteOutgoingLink(target: String, linktype: String) {
        viewModelScope.launch {
            try {
                repository.deleteLink(currentProjectId, currentObjectId, target, linktype)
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
                repository.deleteLink(currentProjectId, source, currentObjectId, linktype)
                refreshSlice("links") { loadLinks() }
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

    // ---- People (project members, used for resolving user-field display names) ----

    private fun loadPeople() {
        viewModelScope.launch {
            try {
                val people = repository.getPeople(currentProjectId)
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
                val cached = repository.getHeldObjects(currentProjectId)
                if (cached != null) {
                    _uiState.value = _uiState.value.copy(siblingObjects = cached)
                    return@launch
                }
                val objects = repository.getObjects(currentProjectId)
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
        val projectId = currentProjectId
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
            repository.updateObject(projectId, objectId, parent = newParent)
        }
    }

    // ---- Watchers ----

    private fun loadWatchers() {
        val objectId = currentObjectId
        viewModelScope.launch {
            try {
                val watching = repository.isWatching(currentProjectId, objectId)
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
        val projectId = currentProjectId
        val objectId = currentObjectId
        _uiState.value = _uiState.value.copy(isWatching = !watching)
        viewModelScope.launch {
            try {
                if (watching) {
                    repository.removeWatcher(projectId, objectId)
                } else {
                    repository.addWatcher(projectId, objectId)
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
