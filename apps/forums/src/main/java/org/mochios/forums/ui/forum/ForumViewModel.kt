// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.forum

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.util.REFRESH_DEBOUNCE
import org.mochios.android.util.append
import org.mochios.android.util.mergeReload
import org.mochios.android.util.segment
import org.mochios.android.model.WebSocketEvent
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.share.Shared
import org.mochios.forums.R
import org.mochios.forums.api.ForumTagCount
import org.mochios.forums.api.NotificationSettings
import org.mochios.forums.model.Forum
import org.mochios.forums.model.forumServer
import org.mochios.forums.model.Post
import org.mochios.forums.model.forumPath
import org.mochios.forums.model.rejectMessage
import org.mochios.forums.model.unique
import org.mochios.forums.repository.ForumsRepository
import org.mochios.forums.repository.SavedRepository
import javax.inject.Inject

data class ForumUiState(
    val forum: Forum = Forum(),
    val posts: List<Post> = emptyList(),
    val canManage: Boolean = false,
    val canModerate: Boolean = false,
    val sort: String = "",
    val hasMore: Boolean = false,
    val nextCursor: Long? = null,
    /** Where the next page resumes, from a server that sends it. */
    val cursor: String? = null,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: MochiError? = null,
    val tags: List<ForumTagCount> = emptyList(),
    val currentTag: String? = null,
    /** The server has an AI account; the sort menu offers "AI" only then. */
    val hasAi: Boolean = false,
    /** Shown in place of the forum once its owner removed this user from it,
     *  or deleted it, while the screen was open. The replica is already gone. */
    @StringRes val gone: Int? = null,
    /** The user's activity notifications for this forum; null until loaded,
     *  and for the aggregate, which has no single forum to notify about. */
    val notifications: NotificationSettings? = null,
)

/**
 * One-shot side effects from [ForumViewModel]; navigation stays on the
 * composable side.
 */
sealed class ForumEvent {

    /** Copy this URL to the clipboard and confirm with a snackbar. */
    data class CopyRssUrl(val url: String) : ForumEvent()

    /** The user is no longer subscribed; the screen navigates away. */
    data object Unsubscribed : ForumEvent()

    /** The forum's RSS token was cleared; confirm with a snackbar. */
    data object RssRevoked : ForumEvent()

    /** Show a transient error snackbar. */
    data class ShowError(val error: MochiError) : ForumEvent()

    /** Show a transient snackbar for an already-translated message. */
    data class ShowMessage(@StringRes val message: Int) : ForumEvent()
}

/** What the server orders by when a request carries no sort. */
private const val DEFAULT_SORT = "new"

/** How many posts the server answers a request for a forum's posts with, unless asked for more. */
private const val PAGE = 20

/** The most posts the server answers one request with. */
private const val LIMIT = 100

/**
 * The list a reload of a forum's first page leaves when the reader holds more
 * than one request can read again: the [fresh] page, then the [held] posts
 * after the last one it also holds, as the reader paged to them - see
 * [mergeReload]. Null when the fresh page shares no post with the list, or
 * leaves nothing after it, and replaces the list, its paging with it.
 */
internal fun fold(held: List<Post>, fresh: List<Post>): List<Post>? {
    val ids = fresh.mapTo(HashSet()) { post -> post.id }
    val seam = held.indexOfLast { post -> post.id in ids }
    if (seam < 0) return null
    return mergeReload(fresh, held.subList(seam + 1, held.size), fresh.last().id) { post -> post.id }
}

@HiltViewModel
class ForumViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ForumsRepository,
    private val savedRepository: SavedRepository,
    private val webSocket: MochiWebSocket,
    private val sessionManager: SessionManager,
) : ViewModel() {

    private val forumId: String = savedStateHandle["forumId"] ?: ""

    /** True for the aggregate "All forums" view (posts across every subscribed
     *  forum), served first-page-only by the class-level `-/list` endpoint —
     *  no per-forum entity, tags, sort persistence, or live subscription. */
    val isAll: Boolean = forumId == LastViewedStore.ALL

    private val _uiState = MutableStateFlow(ForumUiState())
    val uiState: StateFlow<ForumUiState> = _uiState.asStateFlow()

    private val _shares = MutableSharedFlow<Shared>(extraBufferCapacity = 1)

    /** The forum, readied for the system share sheet. */
    val shares: SharedFlow<Shared> = _shares.asSharedFlow()

    /** Set of post ids the user has saved, mirrored from [SavedRepository] so
     *  each post card can show its bookmark filled/empty without awaiting. */
    val savedIds: StateFlow<Set<String>> = savedRepository.savedIds

    /** Count of real-time new posts, written in the bar beside the refresh
     *  button rather than injected into the list while the user is reading. */
    private val _newPostsCount = MutableStateFlow(0)
    val newPostsCount: StateFlow<Int> = _newPostsCount.asStateFlow()

    /** The posts [_newPostsCount] counts, so each is counted once and one that
     *  goes again before the reader asks for it no longer is. */
    private val waiting = HashSet<String>()

    /** One-shot side effects for the screen — see [ForumEvent]. */
    private val _events = MutableSharedFlow<ForumEvent>()
    val events: SharedFlow<ForumEvent> = _events.asSharedFlow()

    private var subscriptionId: String? = null

    /** Set while the list is catching up with a post this user just made — see
     *  [observeRefreshRequests]. Cleared as soon as the post lands in the list. */
    private var awaitingOwnPost = false

    /** The pending or in-flight list refresh; cancelled when a newer one starts. */
    private var refreshJob: Job? = null

    /** The latest fetch of each post a frame changed - see [patch]. */
    private val patches = HashMap<String, Job>()

    /** The pending fetch of the forum's tags after a change to a post. */
    private var tagsJob: Job? = null

    /** The next page in flight, cancelled when the list loads in another order or tag. */
    private var loadMoreJob: Job? = null

    private var resumedBefore = false

    /** Set while another screen covers this one. Frames then leave the list
     *  alone: the refresh on coming back reads every change at once. */
    @Volatile
    private var hidden = false

    /** Set when the screen comes back, until a refresh has read the saved sort
     *  again; a refresh that replaces that one before it lands inherits it. */
    private var resolving = false

    init {
        load()
        loadTags()
        clearNotifications()
        loadNotifications()
        viewModelScope.launch { savedRepository.load() }
        observeOwnPosts()
    }

    /**
     * Refresh as soon as this user posts to the forum on screen. The create
     * call can return before the list query sees the post, so [awaitingOwnPost]
     * lets the following `post/create` event refresh instead of counting.
     */
    private fun observeOwnPosts() {
        viewModelScope.launch {
            repository.postCreated.collect { postedForum ->
                if (isAll || postedForum == forumId || postedForum == uiState.value.forum.id) {
                    awaitingOwnPost = true
                    if (!hidden) {
                        refreshLatest()
                    }
                }
            }
        }
    }

    // Mark this forum's notifications read on the server (clear/object) when the
    // forum is opened, so the bell clears on web / other devices — matching
    // web's entity-forum-page. Local tray dismissal happens separately in
    // ForumScreen.
    fun clearNotifications() {
        if (forumId.isBlank() || isAll) return
        viewModelScope.launch {
            try {
                repository.clearNotifications(forumId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort — a failed clear shouldn't disrupt the forum view.
            }
        }
    }

    private fun loadNotifications() {
        if (forumId.isBlank() || isAll) return
        viewModelScope.launch {
            try {
                val settings = repository.getNotifications(forumId)
                _uiState.value = _uiState.value.copy(notifications = settings)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The menu leaves the notifications out until they load.
            }
        }
    }

    /** Turn one of this forum's activity notifications on or off: [kind] is
     *  "post", "reply" or "comment". The tick moves on the tap and goes back
     *  if the server refuses; the server's answer then replaces it, along with
     *  any kind the change covers. */
    fun setNotification(kind: String, enabled: Boolean) {
        if (forumId.isBlank() || isAll) return
        val before = _uiState.value.notifications
        if (before != null) _uiState.value = _uiState.value.copy(notifications = before.with(kind, enabled))
        viewModelScope.launch {
            try {
                val settings = repository.setNotification(forumId, kind, enabled)
                _uiState.value = _uiState.value.copy(notifications = settings)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A later tap has moved it since, and its own answer settles it.
                val now = _uiState.value.notifications
                if (before != null && now != null && now.of(kind) == enabled) {
                    _uiState.value = _uiState.value.copy(notifications = now.with(kind, before.of(kind)))
                }
                _events.emit(ForumEvent.ShowError(e.toMochiError()))
            }
        }
    }

    private fun subscribeWebSocket(forumKey: String) {
        if (forumKey.isBlank() || subscriptionId != null) return
        val serverUrl = sessionManager.getServerUrlBlocking()
        // The socket hands each frame over on the main thread, where every
        // other change to this screen's state is made.
        subscriptionId = webSocket.subscribe(serverUrl, forumKey, app = "forums") { event -> frame(event) }
    }

    private fun frame(event: WebSocketEvent) {
        // The forum was left, deleted or renamed: the held roster no longer
        // says so, and the drawer reads it again.
        if (event.type.orEmpty().startsWith("forum/")) repository.forget()
        // The owner removed this user from the forum, or deleted it. The
        // local replica is already purged, so a refresh would only fail.
        if (event.type == "forum/removed" || event.type == "forum/deleted") {
            _uiState.value = _uiState.value.copy(
                gone = if (event.type == "forum/removed") {
                    R.string.forums_removed_from_forum
                } else {
                    R.string.forums_forum_deleted
                },
            )
            return
        }
        // New posts queue behind the count so the list doesn't shift.
        if (event.type == "post/create") {
            // The user's own post shouldn't hide behind a count they'd have to
            // tap. It arrives here when the create response beat the list
            // query — pull it in rather than counting it.
            if (isListed(event.post)) {
                awaitingOwnPost = false
            } else if (awaitingOwnPost) {
                if (!hidden) {
                    refreshLatest()
                }
            } else {
                count(event.post)
            }
        } else {
            // A rejection deletes the author's optimistic copy on the
            // subscriber's server, so their post would just vanish. Name the
            // owner's reason first.
            if (event.type == "post/reject" || event.type == "comment/reject") {
                val message = rejectMessage(event.reason, event.type == "comment/reject")
                viewModelScope.launch { _events.emit(ForumEvent.ShowMessage(message)) }
            }
            if (!hidden) {
                change(event)
            }
        }
    }

    /**
     * Show the change [event] tells of. One about a post changes that post
     * where it stands: reading the list again for it would bring in the posts
     * waiting behind the count, and end the count, before the reader asked.
     * Anything else reads the list again, as does a change that comes while
     * the list is being read, since the answer may predate it.
     */
    private fun change(event: WebSocketEvent) {
        val post = event.post
        if (post.isNullOrEmpty() || refreshJob?.isActive == true || _uiState.value.isLoading) {
            refreshLatest()
            return
        }
        when (event.type) {
            "post/delete", "post/reject" -> {
                uncount(post)
                drop(post)
            }
            // Its author and the moderators still see it, marked.
            "post/remove" -> {
                uncount(post)
                patch(post)
            }
            // Not in the list, it waits to be asked for as a new post does.
            "post/restore" -> if (isListed(post)) patch(post) else count(post)
            else -> patch(post)
        }
        if (!event.type.orEmpty().startsWith("comment/")) {
            tagsJob?.cancel()
            tagsJob = viewModelScope.launch {
                delay(REFRESH_DEBOUNCE)
                loadTags()
            }
        }
    }

    /**
     * Fetch [id] again and change it where it stands, or take it out where the
     * reader may no longer see it. Waits [REFRESH_DEBOUNCE] first, so a burst
     * of frames about one post - a frame per tag as it is tagged - makes one
     * fetch. A post that is not in the list has nothing to change.
     */
    private fun patch(id: String) {
        patches[id]?.cancel()
        patches[id] = viewModelScope.launch {
            delay(REFRESH_DEBOUNCE)
            if (!isListed(id)) return@launch
            val fresh = try {
                repository.listedPost(forumId, id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // After any other failure the post keeps what it showed.
                if (e.toMochiError() is MochiError.NotFoundError) drop(id)
                return@launch
            }
            _uiState.value = _uiState.value.copy(
                posts = _uiState.value.posts.map { post ->
                    // A post fetched by itself does not name its forum.
                    if (post.id == id) fresh.copy(fingerprint = post.fingerprint) else post
                },
            )
        }
    }

    /** Take the post [id] out of the list. */
    private fun drop(id: String) {
        patches.remove(id)?.cancel()
        _uiState.value = _uiState.value.copy(posts = _uiState.value.posts.filterNot { post -> post.id == id })
    }

    /** Count the post [id] among those waiting for the reader to ask. */
    private fun count(id: String?) {
        if (id.isNullOrEmpty() || waiting.add(id)) _newPostsCount.value += 1
    }

    /** The post [id] is gone: the reader has nothing left to ask for. */
    private fun uncount(id: String) {
        if (waiting.remove(id)) _newPostsCount.value -= 1
    }

    /** The list holds every post counted. */
    private fun clearCount() {
        waiting.clear()
        _newPostsCount.value = 0
    }

    /** Whether the post [id] names is already in the list, so a frame for it adds nothing. */
    private fun isListed(id: String?): Boolean {
        if (id.isNullOrEmpty()) {
            return false
        }
        return uiState.value.posts.any { post -> post.id == id }
    }

    /**
     * [refreshSilently] in the background after [REFRESH_DEBOUNCE], cancelling
     * the pending refresh, so a burst of frames - our own post or vote's echo
     * lands with its response - makes one fetch, and only the latest one
     * updates the list.
     */
    private fun refreshLatest(resolve: Boolean = false) {
        resolving = resolving || resolve
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            delay(REFRESH_DEBOUNCE)
            refreshSilently()
        }
    }

    /**
     * The sort to list this forum in, resolved the way web does - its own
     * saved sort, else the account's default, else "new" - from the roster the
     * drawer reads too, so the first page already comes in it. A roster that
     * cannot be read leaves "new": it is not worth failing the forum over.
     */
    private suspend fun preferred(): String {
        val roster = try {
            repository.forumsInformation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val held = roster?.forums?.firstOrNull { forum -> forum.id == forumId || forum.fingerprint == forumId }
        return held?.sort?.ifEmpty { null } ?: roster?.settings?.sort?.ifEmpty { null } ?: DEFAULT_SORT
    }

    /** The sort the user has saved for this forum: [override], the forum's
     *  own, else the account's default, else "new". Null when the default
     *  cannot be read, which leaves the list in the order it has. */
    private suspend fun saved(override: String): String? {
        if (override.isNotEmpty()) return override
        return try {
            repository.forumsInformation().settings.sort.ifEmpty { DEFAULT_SORT }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Read the list again silently (no spinner) and clear the new-posts count,
     * since the fresh list already incorporates any queued posts. Nobody asked
     * for it, so the pages the reader has loaded stay: one request reads them
     * all again where one can carry them, and past that the first page is read
     * and [fold]ed over them. It may have replaced a [refresh] under way, whose
     * spinner is then this one's to end.
     */
    private suspend fun refreshSilently() {
        try {
            val held = _uiState.value.posts
            // Pinned posts come with every first page, beside the page's own.
            val paged = held.count { post -> !post.pinned }
            val whole = paged <= LIMIT
            val r = repository.viewForum(
                forumId,
                sort = _uiState.value.sort.ifEmpty { null },
                tag = _uiState.value.currentTag,
                limit = if (whole) paged.takeIf { count -> count > PAGE } else LIMIT,
            )
            if (resolving) {
                // A sort saved elsewhere since lists the forum afresh in it.
                val sort = saved(r.forum.sort)
                resolving = false
                if (sort != null && sort != _uiState.value.sort.ifEmpty { DEFAULT_SORT }) {
                    load(sort)
                    return
                }
            }
            val fresh = unique(r.posts)
            val folded = if (whole) null else fold(held, fresh)
            _uiState.value = if (folded != null) {
                // The later pages stay, and so does where the next one resumes.
                _uiState.value.copy(
                    forum = r.forum,
                    posts = folded,
                    canManage = r.can_manage,
                    canModerate = r.can_moderate,
                    isRefreshing = false,
                )
            } else {
                _uiState.value.copy(
                    forum = r.forum,
                    posts = fresh,
                    canManage = r.can_manage,
                    canModerate = r.can_moderate,
                    hasMore = r.hasMore,
                    nextCursor = r.nextCursor,
                    cursor = r.cursor,
                    isRefreshing = false,
                )
            }
            // The awaited post has landed once the list holds one it did not;
            // anything arriving after this belongs to somebody else and gets counted.
            val known = held.mapTo(HashSet()) { post -> post.id }
            if (fresh.any { post -> post.id !in known }) awaitingOwnPost = false
            clearCount()
            loadTags()
        } catch (e: CancellationException) {
            // Cancelled, a newer refresh has the state now.
            throw e
        } catch (_: Exception) {
            _uiState.value = _uiState.value.copy(isRefreshing = false)
        }
    }

    /**
     * The screen's ON_RESUME. The first arrives as the screen opens, while
     * init is already loading, so only a later one - back from settings, say -
     * refreshes, reading the saved sort again on the way.
     */
    fun reloadOnForeground() {
        hidden = false
        if (forumId.isBlank()) return
        if (!resumedBefore) {
            resumedBefore = true
            return
        }
        // A sort saved on another device since the roster was read must show.
        repository.forget()
        if (isAll) loadAll(null, refreshing = false, quiet = true) else refreshLatest(resolve = true)
    }

    /** The screen's ON_PAUSE: a post or settings screen opened over it, or the
     *  app left. The [reloadOnForeground] that follows refreshes the list. */
    fun pauseLiveRefresh() {
        hidden = true
    }

    override fun onCleared() {
        super.onCleared()
        subscriptionId?.let { webSocket.unsubscribe(it) }
    }

    fun load(sort: String? = null) {
        if (isAll) {
            loadAll(sort, refreshing = false)
            return
        }
        loadMoreJob?.cancel()
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                isLoadingMore = false,
                error = null,
            )
            try {
                // The server orders by its own "new" default unless asked, so
                // the saved sort is resolved first and the list matches the
                // checkmark the menu will show.
                var resolved = sort ?: preferred()
                val tag = _uiState.value.currentTag
                var r = repository.viewForum(forumId, sort = resolved, tag = tag)
                // The answer carries the forum's own sort: one the roster did
                // not hold, or saved elsewhere since it was read, lists again.
                if (sort == null && r.forum.sort.isNotEmpty() && r.forum.sort != resolved) {
                    resolved = r.forum.sort
                    r = repository.viewForum(forumId, sort = resolved, tag = tag)
                }
                _uiState.value = _uiState.value.copy(
                    forum = r.forum,
                    posts = unique(r.posts),
                    canManage = r.can_manage,
                    canModerate = r.can_moderate,
                    hasAi = r.hasAi,
                    sort = resolved,
                    hasMore = r.hasMore,
                    nextCursor = r.nextCursor,
                    cursor = r.cursor,
                    isLoading = false,
                )
                // The fresh list holds the queued posts, unless they lack the
                // tag it is filtered by: those still wait to be shown.
                if (tag == null) clearCount()
                subscribeWebSocket(r.forum.fingerprint)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    fun refresh() {
        if (isAll) {
            loadAll(_uiState.value.sort.ifEmpty { null }, refreshing = true)
            return
        }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRefreshing = true)
            try {
                val r = repository.viewForum(forumId, sort = _uiState.value.sort.ifEmpty { null }, tag = _uiState.value.currentTag)
                _uiState.value = _uiState.value.copy(
                    forum = r.forum,
                    posts = unique(r.posts),
                    canManage = r.can_manage,
                    canModerate = r.can_moderate,
                    hasMore = r.hasMore,
                    nextCursor = r.nextCursor,
                    cursor = r.cursor,
                    isRefreshing = false,
                    error = null
                )
                // The fresh list incorporates any queued posts — a count left
                // up would just promise posts the user now has.
                clearCount()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e.toMochiError())
            }
        }
    }

    /**
     * A refresh or a page that failed: over posts already shown it is said in
     * a snackbar and the list stays; with none, the screen shows it in their place.
     */
    private suspend fun failed(error: MochiError) {
        if (_uiState.value.posts.isEmpty()) {
            _uiState.value = _uiState.value.copy(isRefreshing = false, isLoadingMore = false, error = error)
        } else {
            _uiState.value = _uiState.value.copy(isRefreshing = false, isLoadingMore = false)
            _events.emit(ForumEvent.ShowError(error))
        }
    }

    /** Load the aggregate "All forums" feed from the class-level `-/list`
     *  endpoint. First page only — the endpoint takes no cursor, so there is no
     *  load-more, live subscription, or per-forum tag filter. A null [sort]
     *  lists in the account's saved default; [quiet], the screen coming back,
     *  shows no spinner. */
    private fun loadAll(sort: String?, refreshing: Boolean, quiet: Boolean = false) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = !refreshing && !quiet,
                isRefreshing = refreshing,
                error = null,
            )
            try {
                // The list is in "new" order unless asked otherwise. Opening, the
                // saved default comes from the roster the drawer reads too;
                // coming back, the list is asked for in the order it is in.
                var resolved = sort ?: if (quiet) _uiState.value.sort.ifEmpty { DEFAULT_SORT } else preferred()
                var r = repository.listForums(resolved)
                // The answer carries the saved default: one saved elsewhere
                // since lists again in it.
                if (sort == null) {
                    val saved = r.settings.sort.ifEmpty { DEFAULT_SORT }
                    if (saved != resolved) {
                        resolved = saved
                        r = repository.listForums(resolved)
                    }
                }
                // The aggregate mixes every subscribed forum, and the rows
                // carry only the forum id — the card's "which forum is this?"
                // line needs the name, which the same response already lists.
                val names = r.forums.associate { forum -> forum.id to forum.name }
                // And a community's server beside its name, as two communities can share one.
                val servers = r.forums.associate { forum -> forum.id to forumServer(forum) }
                _uiState.value = _uiState.value.copy(
                    forum = Forum(),
                    posts = unique(r.posts).map { post ->
                        val named = if (post.forumName.isNotBlank()) post else post.copy(forumName = names[post.forum].orEmpty())
                        named.copy(forumServer = servers[post.forum].orEmpty())
                    },
                    canManage = false,
                    canModerate = false,
                    sort = resolved,
                    hasAi = r.hasAi,
                    hasMore = false,
                    nextCursor = null,
                    cursor = null,
                    tags = emptyList(),
                    currentTag = null,
                    isLoading = false,
                    isRefreshing = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e.toMochiError()
                when {
                    !refreshing && !quiet -> _uiState.value = _uiState.value.copy(isLoading = false, error = error)
                    // Coming back reads the list for nobody who asked; a failure
                    // leaves the posts shown, and says nothing.
                    quiet && _uiState.value.posts.isNotEmpty() -> _uiState.value = _uiState.value.copy(isRefreshing = false)
                    else -> failed(error)
                }
            }
        }
    }

    fun loadMore() {
        // The server's cursor names the next page exactly; a server that
        // predates it is asked by before, from nextCursor.
        val cursor = _uiState.value.cursor
        val before = _uiState.value.nextCursor
        if (cursor == null && before == null) return
        if (_uiState.value.isLoadingMore || _uiState.value.isLoading) return
        val sort = _uiState.value.sort.ifEmpty { null }
        val tag = _uiState.value.currentTag
        loadMoreJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoadingMore = true)
            try {
                val r = repository.viewForum(
                    forumId,
                    before = if (cursor == null) before else null,
                    cursor = cursor,
                    sort = sort,
                    tag = tag,
                )
                _uiState.value = _uiState.value.copy(
                    // A server before the cursor repeats pinned posts on every
                    // page, and a scored list paged by position can repeat a
                    // post that moved up; duplicate ids would be duplicate
                    // LazyColumn keys, which Compose throws on.
                    posts = _uiState.value.posts.append(unique(r.posts)) { it.id },
                    hasMore = r.hasMore,
                    nextCursor = r.nextCursor,
                    cursor = r.cursor,
                    isLoadingMore = false
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e.toMochiError())
            }
        }
    }

    /**
     * Persist [sort] server-side, then reload. The aggregate writes the
     * class-level default that `-/list` reads back; a forum writes its own
     * override. Each forum gets a fresh ViewModel that re-reads the sort, so an
     * unpersisted choice would reset on switching.
     */
    fun setSort(sort: String) {
        viewModelScope.launch {
            try {
                if (isAll) {
                    repository.setDefaultSort(sort)
                } else {
                    repository.setForumSort(forumId, sort)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed persist still leaves the list sorted for this session.
            }
        }
        load(sort)
    }

    /** Narrow the list to [tag]; the tag already set clears the filter. */
    fun setTagFilter(tag: String?) {
        val next = if (tag == _uiState.value.currentTag) null else tag
        _uiState.value = _uiState.value.copy(currentTag = next)
        load(sort = _uiState.value.sort.ifEmpty { null })
    }

    private fun loadTags() {
        if (isAll) return
        viewModelScope.launch {
            try {
                // Await before reading the state to copy from: as a copy()
                // argument the receiver `_uiState.value` is captured before the
                // suspend, and a late tag fetch would write back the pre-load
                // snapshot.
                val tags = repository.getForumTags(forumId)
                _uiState.value = _uiState.value.copy(tags = tags)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /** Toggle the saved ("read-later") state of a post. The bookmark fill
     *  updates optimistically via [savedIds]; a failed call reverts it. */
    fun toggleSave(post: Post) {
        viewModelScope.launch {
            try {
                savedRepository.toggle(post)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // SavedRepository already reverted the optimistic mirror update.
            }
        }
    }

    /**
     * Mint an RSS token in [mode] (`"posts"` or `"all"`) and emit the URL for
     * the clipboard; the aggregate tokenises the `*` entity. `-/rss/token`
     * answers the token alone, so the URL is assembled here.
     */
    fun copyRssUrl(mode: String) {
        if (forumId.isBlank()) return
        viewModelScope.launch {
            try {
                val entity = if (isAll) "*" else forumId
                val response = repository.getRssToken(entity, mode)
                val serverUrl = sessionManager.getServerUrlBlocking()
                val path = if (isAll) "forums/rss" else "forums/$forumId/rss"
                val url = "$serverUrl/$path?token=${response.token}"
                _events.emit(ForumEvent.CopyRssUrl(url))
            } catch (e: Exception) {
                _events.emit(ForumEvent.ShowError(e.toMochiError()))
            }
        }
    }

    /**
     * Clear the forum's RSS token, so every URL already handed out stops
     * working. Also the only way to rotate one: minting returns the existing
     * token unchanged.
     */
    fun revokeRssToken() {
        if (forumId.isBlank()) return
        viewModelScope.launch {
            try {
                repository.revokeRssToken(if (isAll) "*" else forumId)
                _events.emit(ForumEvent.RssRevoked)
            } catch (e: Exception) {
                _events.emit(ForumEvent.ShowError(e.toMochiError()))
            }
        }
    }

    /**
     * The web address of [post], as the web client's Share builds it, or null
     * where no address can carry its ids. A post in the aggregate names its
     * own forum.
     */
    fun postLink(post: Post): String? {
        val forum = segment(forumPath(post.fingerprint.ifEmpty { post.forum }.ifEmpty { forumId })) ?: return null
        val id = segment(post.id) ?: return null
        return sessionManager.getServerUrlBlocking().trimEnd('/') + "/forums/$forum/$id"
    }

    /**
     * Share the forum: by its name and address, and to other apps by its
     * `mochi://<peer>/<forum>` link, which the server assembles.
     */
    fun share() {
        if (forumId.isBlank()) return
        viewModelScope.launch {
            try {
                val link = repository.shareForum(forumId)
                val shown = _uiState.value.forum
                val address = sessionManager.getServerUrlBlocking().trimEnd('/') + "/forums/" + shown.fingerprint.ifEmpty { forumId }
                _shares.emit(Shared(text = shown.name, url = address, link = link))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.emit(ForumEvent.ShowError(e.toMochiError()))
            }
        }
    }

    /**
     * Block a community joined on another network through a linked account:
     * the server drops it and the account no longer follows it.
     */
    fun blockCommunity() {
        val forum = _uiState.value.forum
        if (isAll || forum.id.isBlank()) return
        viewModelScope.launch {
            try {
                repository.addBlock(forum.address.ifEmpty { forum.id })
                _events.emit(ForumEvent.Unsubscribed)
            } catch (e: Exception) {
                _events.emit(ForumEvent.ShowError(e.toMochiError()))
            }
        }
    }

    /** Unsubscribe from this forum, then signal the screen to navigate away. */
    fun unsubscribe() {
        if (forumId.isBlank() || isAll) return
        viewModelScope.launch {
            try {
                repository.unsubscribe(forumId)
                _events.emit(ForumEvent.Unsubscribed)
            } catch (e: Exception) {
                _events.emit(ForumEvent.ShowError(e.toMochiError()))
            }
        }
    }
}
