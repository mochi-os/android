// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.Upload
import org.mochios.android.files.UploadTracker
import org.mochios.android.ui.components.findInThread
import org.mochios.android.ui.components.quote
import org.mochios.android.ui.components.quoteInto
import org.mochios.android.util.REFRESH_DEBOUNCE
import org.mochios.android.util.Resend
import org.mochios.android.util.UndoChain
import org.mochios.android.util.segment
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.REOPEN
import org.mochios.android.model.Comment
import org.mochios.android.model.WebSocketEvent
import org.mochios.feeds.R
import org.mochios.feeds.model.Permissions
import org.mochios.feeds.model.Post
import org.mochios.feeds.model.PublishAccount
import org.mochios.feeds.model.Tag
import org.mochios.feeds.repository.FeedsRepository
import javax.inject.Inject
import org.mochios.feeds.ui.component.applied
import org.mochios.feeds.ui.component.boostAccount
import org.mochios.feeds.ui.component.boostAccounts
import org.mochios.feeds.ui.component.boostedFrom
import org.mochios.feeds.ui.component.onFediverse
import org.mochios.feeds.ui.component.reactionOf
import org.mochios.feeds.ui.component.withReaction

@HiltViewModel
class PostDetailViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val repository: FeedsRepository,
    private val webSocket: MochiWebSocket,
    private val sessionManager: SessionManager,
) : ViewModel() {

    /** The picked file's real name, for labelling a draft attachment. */
    suspend fun fileName(uri: Uri): String = repository.fileName(uri)

    val feedId: String = savedStateHandle.get<String>("feedId") ?: ""
    val postId: String = savedStateHandle.get<String>("postId") ?: ""
    val serverUrl: String = sessionManager.getServerUrlBlocking().trimEnd('/')

    /**
     * The comment the post is opened on, shown alone with its replies, as a
     * shared link to it opens the post; null for the whole thread.
     */
    val focusedComment: StateFlow<String?> = savedStateHandle.getStateFlow(COMMENT, null)

    /** Open the post on [comment] and its replies, or on the whole thread for null. */
    fun openComment(comment: String?) {
        savedStateHandle[COMMENT] = comment
    }

    /**
     * The web address of one comment, which opens this post on it, as the web
     * client's Share builds it.
     */
    fun commentLink(comment: String): String {
        val feed = _post.value?.feedFingerprint?.takeIf { it.isNotEmpty() } ?: feedId
        return "$serverUrl/feeds/$feed/$postId?comment=${Uri.encode(comment)}"
    }

    /**
     * The web address of this post, as the web client's Share builds it, or
     * null where no address can carry its ids.
     */
    fun postLink(): String? {
        val feed = segment(_post.value?.feedFingerprint?.takeIf { it.isNotEmpty() } ?: feedId) ?: return null
        val post = segment(postId) ?: return null
        return "$serverUrl/feeds/$feed/$post"
    }

    private val _post = MutableStateFlow<Post?>(null)
    val post: StateFlow<Post?> = _post.asStateFlow()

    private val _permissions = MutableStateFlow(Permissions())
    val permissions: StateFlow<Permissions> = _permissions.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<MochiError?>(null)
    val error: StateFlow<MochiError?> = _error.asStateFlow()

    private val _isNotFound = MutableStateFlow(false)
    val isNotFound: StateFlow<Boolean> = _isNotFound.asStateFlow()

    private val _commentText = MutableStateFlow("")
    val commentText: StateFlow<String> = _commentText.asStateFlow()

    private val _commentAttachments = MutableStateFlow<List<Uri>>(emptyList())
    val commentAttachments: StateFlow<List<Uri>> = _commentAttachments.asStateFlow()

    private val _isSendingComment = MutableStateFlow(false)
    val isSendingComment: StateFlow<Boolean> = _isSendingComment.asStateFlow()

    private val commentTracker = UploadTracker()

    // A comment whose answer was lost was most likely made: the same comment
    // sent again goes under the same id, and the server answers with it.
    private val resend = Resend()

    /**
     * The send that last failed, while its draft is in the composer: what it
     * sent (its resend content), the id it went under, and the image it was
     * anchored to. A read of the post that lists the id settles it as made.
     */
    private data class Unsettled(val content: String, val id: String, val anchor: String?)

    private var unsettled: Unsettled? = null

    /** The files of the comment being sent, for the composer. */
    val commentUpload: StateFlow<Upload?> = commentTracker.state

    private val _replyingTo = MutableStateFlow<String?>(null)
    val replyingTo: StateFlow<String?> = _replyingTo.asStateFlow()

    private val _editingCommentId = MutableStateFlow<String?>(null)
    val editingCommentId: StateFlow<String?> = _editingCommentId.asStateFlow()

    private val _editCommentText = MutableStateFlow("")
    val editCommentText: StateFlow<String> = _editCommentText.asStateFlow()

    private val _tags = MutableStateFlow<List<Tag>>(emptyList())
    val tags: StateFlow<List<Tag>> = _tags.asStateFlow()

    private val _actionError = MutableStateFlow<MochiError?>(null)
    val actionError: StateFlow<MochiError?> = _actionError.asStateFlow()

    /** What an action that worked says, as a string resource. */
    private val _actionMessage = MutableStateFlow<Int?>(null)
    val actionMessage: StateFlow<Int?> = _actionMessage.asStateFlow()

    /**
     * The user's hosted accounts on the fediverse and Bluesky, read once a post
     * with a copy on the fediverse or from another network is shown: a boost
     * is made from the one on the post's own network.
     */
    private val _hosted = MutableStateFlow<List<PublishAccount>>(emptyList())
    val hosted: StateFlow<List<PublishAccount>> = _hosted.asStateFlow()

    private val _voting = MutableStateFlow(false)
    val voting: StateFlow<Boolean> = _voting.asStateFlow()

    // The viewer's own entity id, so comment items can offer edit/delete on the
    // viewer's own comments. Resolved once from the bound session identity.
    private val _currentUserId = MutableStateFlow<String?>(null)
    val currentUserId: StateFlow<String?> = _currentUserId.asStateFlow()

    private var subscriptionId: String? = null

    /** The pending or in-flight post fetch; cancelled when a newer one starts. */
    private var postJob: Job? = null

    // A pin and a comment reaction show on the tap and go back if the server
    // refuses, as on the web: only the pin, or only the reader's own
    // reaction, and only while it still shows the tap's guess.
    private val pins = UndoChain<Long>()
    private val reactions = UndoChain<String>()

    /** Taps still waiting on the server. */
    private var waiting = 0

    /** Whether a tap stopped a fetch of the post, which goes out once no tap waits. */
    private var stopped = false

    /**
     * A tap waits on the server. A fetch of the post on its way would land
     * after the guess and put the old value back, so it is stopped until no
     * tap waits.
     */
    private fun hold() {
        waiting += 1
        if (_post.value != null && postJob?.isActive == true) {
            postJob?.cancel()
            stopped = true
        }
    }

    /** A tap has its answer; a fetch it stopped goes out once none waits. */
    private fun release() {
        waiting -= 1
        if (waiting == 0 && stopped) {
            stopped = false
            refreshPost()
        }
    }

    init {
        loadPost()
        subscribeToWebSocket()
        viewModelScope.launch { _currentUserId.value = sessionManager.getBoundIdentity() }
    }

    fun loadPost() {
        postJob?.cancel()
        postJob = viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            _isNotFound.value = false
            try {
                val result = repository.getPost(feedId, postId)
                _post.value = result.post
                _permissions.value = result.permissions
                settle(result.post)
                loadTags()
                loadHosted(result.post)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val err = e.toMochiError()
                _error.value = err
                if (err is MochiError.NotFoundError) _isNotFound.value = true
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * Refetch the post in the background, without the spinner: socket frames
     * and our own actions. Cancels the pending fetch and waits
     * [REFRESH_DEBOUNCE] first, so an action and its echo frame make one
     * fetch.
     */
    private fun refreshPost() {
        postJob?.cancel()
        postJob = viewModelScope.launch {
            delay(REFRESH_DEBOUNCE)
            refreshSilently()
        }
    }

    /** Follow or unfollow the post: every reply and reaction in a followed
     *  one notifies. */
    fun setFollowing(following: Boolean) {
        viewModelScope.launch {
            try {
                repository.followPost(feedId, postId, following)
                _post.value = _post.value?.copy(following = following)
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }

    /** React to the post, "none" taking the reader's reaction back; a
     *  refusal leaves the post as it was and says why. */
    fun reactToPost(reaction: String) {
        viewModelScope.launch {
            try {
                repository.reactToPost(feedId, postId, reaction)
                _post.value = _post.value?.copy(myReaction = applied(reaction))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }

    fun setCommentText(text: String) {
        _commentText.value = text
        // The draft cleared is the failed send let go: the same words written
        // again later are a comment of their own.
        if (text.isBlank() && _commentAttachments.value.isEmpty()) forget()
    }

    /** Lets the send that failed go, its id with it. */
    private fun forget() {
        unsettled?.let { resend.done(it.content) }
        unsettled = null
    }

    /** What the draft as it stands would be sent as, for [Resend]. */
    private fun content(anchor: String?): String = Gson().toJson(
        listOf(feedId, postId, _replyingTo.value, _commentText.value.trim(), _commentAttachments.value.map { it.toString() }, anchor),
    )

    /**
     * A read of the post that lists the comment a failed send went under, made:
     * its answer was lost, but the owner took it. Its draft, still in the
     * composer as it was sent, is done with, so it is cleared rather than left
     * to be sent again. One listed pending is the copy this server kept of a
     * send the owner never answered: the draft keeps its id, to be sent again.
     */
    private fun settle(post: Post) {
        val failed = unsettled ?: return
        val listed = findInThread(post.comments, failed.id, { it.id }, { it.children }) ?: return
        if (listed.pending) return
        if (_isSendingComment.value) return
        if (content(failed.anchor) == failed.content) {
            _commentText.value = ""
            replyQuote = ""
            _commentAttachments.value = emptyList()
            _replyingTo.value = null
            _actionError.value = null
        }
        forget()
    }

    fun addCommentAttachment(uri: Uri) {
        _commentAttachments.value = _commentAttachments.value + uri
    }

    fun removeCommentAttachment(uri: Uri) {
        _commentAttachments.value = _commentAttachments.value - uri
    }

    fun setReplyingTo(commentId: String?) {
        _replyingTo.value = commentId
    }

    /** The quote the last Reply put at the head of the draft, which the next one replaces. */
    private var replyQuote = ""

    /**
     * Replies to [commentId], with [selected], the text the user had selected
     * on the page, quoted at the head of the draft as [quoteInto] has it.
     */
    fun startReply(commentId: String, selected: String?) {
        _replyingTo.value = commentId
        _commentText.value = quoteInto(_commentText.value, selected, replyQuote)
        replyQuote = quote(selected)
    }

    /**
     * Sends the draft. From the lightbox's comments panel, [anchor] is the
     * image the comment is about; a reply keeps its parent's context instead.
     */
    fun sendComment(anchor: String? = null) {
        val body = _commentText.value.trim()
        if (body.isEmpty()) return

        viewModelScope.launch {
            _isSendingComment.value = true
            _actionError.value = null
            try {
                val files = _commentAttachments.value
                val parent = _replyingTo.value
                val sent = content(anchor)
                // The id lives with the draft: the same draft sent again, its
                // first send shown on the post or not, is answered by the
                // first rather than made twice.
                val id = resend.id(sent)
                unsettled = null
                sending = id
                commentTracker.track(files) {
                    try {
                        repository.createComment(
                            feedId = feedId,
                            postId = postId,
                            body = body,
                            parent = parent,
                            files = files,
                            attachment = anchor,
                            tracker = commentTracker,
                            id = id,
                        )
                    } catch (e: Exception) {
                        unsettled = Unsettled(sent, id, anchor)
                        throw e
                    }
                    resend.done(sent)
                    _commentText.value = ""
                    replyQuote = ""
                    _commentAttachments.value = emptyList()
                    _replyingTo.value = null
                    // Inside the upload, so the files in flight give way to
                    // the comment with nothing blank between.
                    refreshPost()
                }
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            } finally {
                sending = null
                _isSendingComment.value = false
            }
        }
    }

    /** The id the composer's send goes under while it goes. */
    private var sending: String? = null

    /** The reader's unsent comments being sent again, by id. */
    private val _retrying = MutableStateFlow<Set<String>>(emptySet())
    val retrying: StateFlow<Set<String>> = _retrying.asStateFlow()

    /**
     * Sends again a comment of the reader's that the feed's owner never
     * answered, under its own id: the owner makes it, or answers with the one
     * it holds, and the read that follows lists it as made. Its files go from
     * where the first send kept them here, so none are sent again.
     */
    fun retryComment(comment: Comment) {
        if (!comment.pending || comment.id in _retrying.value || comment.id == sending) return
        _retrying.value = _retrying.value + comment.id
        viewModelScope.launch {
            _actionError.value = null
            try {
                repository.createComment(
                    feedId = feedId,
                    postId = postId,
                    body = comment.body.orEmpty(),
                    parent = comment.parent.ifEmpty { null },
                    files = emptyList(),
                    attachment = comment.anchor.ifEmpty { null },
                    id = comment.id,
                )
                refreshPost()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            } finally {
                _retrying.value = _retrying.value - comment.id
            }
        }
    }

    fun startEditComment(commentId: String, currentBody: String) {
        _editingCommentId.value = commentId
        _editCommentText.value = currentBody
    }

    fun cancelEditComment() {
        _editingCommentId.value = null
        _editCommentText.value = ""
    }

    fun setEditCommentText(text: String) {
        _editCommentText.value = text
    }

    fun saveEditComment() {
        val commentId = _editingCommentId.value ?: return
        val body = _editCommentText.value.trim()
        if (body.isEmpty()) return

        viewModelScope.launch {
            _actionError.value = null
            try {
                repository.editComment(feedId, postId, commentId, body)
                _editingCommentId.value = null
                _editCommentText.value = ""
                refreshPost()
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }

    fun deleteComment(commentId: String) {
        viewModelScope.launch {
            _actionError.value = null
            try {
                repository.deleteComment(feedId, postId, commentId)
                refreshPost()
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }

    /** The reaction shows on the tap and goes back, with the error, if the
     *  server refuses; the post is fetched again once the server has it. */
    fun reactToComment(commentId: String, reaction: String) {
        val mine = applied(reaction)
        val now = _post.value?.let { reactionOf(it.comments, commentId) }
        val step = if (now != null && now != mine) reactions.start(commentId) else null
        if (step != null && now != null) {
            step.remember(now)
            setReaction(commentId, mine)
        }
        hold()
        viewModelScope.launch {
            try {
                repository.reactToComment(feedId, postId, commentId, reaction)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val before = step?.refused()
                val shown = _post.value?.let { reactionOf(it.comments, commentId) }
                if (before != null && shown == mine) setReaction(commentId, before.value)
                _actionError.value = e.toMochiError()
                release()
                return@launch
            }
            step?.accepted()
            stopped = false
            release()
            refreshPost()
        }
    }

    private fun setReaction(commentId: String, reaction: String) {
        _post.value = _post.value?.let { post ->
            post.copy(comments = withReaction(post.comments, commentId, reaction))
        }
    }

    fun addTag(label: String, qid: String? = null) {
        viewModelScope.launch {
            _actionError.value = null
            try {
                repository.addTag(feedId, postId, label, qid)
                loadTags()
                refreshPost()
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }


    fun adjustInterest(tag: Tag, direction: String) {
        viewModelScope.launch {
            try {
                repository.adjustInterest(
                    feedId,
                    qid = tag.qid?.takeIf { it.isNotEmpty() },
                    label = if (tag.qid.isNullOrEmpty()) tag.label else null,
                    direction = direction
                )
                applyInterestLocally(tag.qid, direction)
            } catch (e: MochiError) {
                _actionError.value = e
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Silent — user can retry
            }
        }
    }

    /**
     * Optimistic local mirror of a server interest adjustment; the deltas and
     * clamp match the server's.
     */
    private fun applyInterestLocally(qid: String?, direction: String) {
        if (qid.isNullOrEmpty()) return
        fun adjust(current: Double?): Double? = when (direction) {
            "up" -> ((current ?: 0.0) + 15.0).coerceAtMost(100.0)
            "down" -> ((current ?: 0.0) - 20.0).coerceAtLeast(-100.0)
            else -> null
        }
        fun update(tags: List<Tag>): List<Tag> =
            tags.map { if (it.qid == qid) it.copy(interest = adjust(it.interest)) else it }
        _tags.value = update(_tags.value)
        _post.value = _post.value?.let { p ->
            if (p.tags.any { it.qid == qid }) p.copy(tags = update(p.tags)) else p
        }
    }

    fun deletePost(onSuccess: () -> Unit) {
        viewModelScope.launch {
            _actionError.value = null
            try {
                repository.deletePost(feedId, postId)
                onSuccess()
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }

    fun clearActionError() {
        _actionError.value = null
    }

    fun clearActionMessage() {
        _actionMessage.value = null
    }

    private fun loadHosted(post: Post) {
        if (!onFediverse(post) || _hosted.value.isNotEmpty()) return
        viewModelScope.launch {
            try {
                _hosted.value = boostAccounts(repository.networkAccounts())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Without them the post simply offers no boost.
            }
        }
    }

    /** Vote in the post's poll; the poll as recounted replaces the one shown. */
    fun vote(options: List<Int>) {
        if (_voting.value || options.isEmpty()) return
        _voting.value = true
        viewModelScope.launch {
            try {
                val (poll, voted) = repository.votePoll(feedId, postId, options)
                _post.value = _post.value?.let { current ->
                    current.copy(
                        voted = voted.ifEmpty { options },
                        data = poll?.let { current.data?.copy(poll = it) } ?: current.data,
                    )
                }
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            } finally {
                _voting.value = false
            }
        }
    }

    /** Pin the post of the owner's feed, or unpin it. The pin shows on the
     *  tap and goes back, with the error, if the server refuses. */
    fun togglePin() {
        val current = _post.value ?: return
        val pinning = current.pinned <= 0
        // `pinned` is when it was pinned, in seconds; 0 for not pinned.
        val guess = if (pinning) System.currentTimeMillis() / 1000 else 0L
        val step = pins.start(postId)
        step.remember(current.pinned)
        _post.value = current.copy(pinned = guess)
        hold()
        viewModelScope.launch {
            val pinned = try {
                repository.pinPost(feedId, postId, pinning)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val before = step.refused()
                if (before != null && _post.value?.pinned == guess) {
                    _post.value = _post.value?.copy(pinned = before.value)
                }
                _actionError.value = e.toMochiError()
                release()
                return@launch
            }
            step.accepted()
            // The time the server set, unless a later tap has changed it since.
            if (_post.value?.pinned == guess) _post.value = _post.value?.copy(pinned = pinned)
            release()
            _actionMessage.value = if (pinned > 0) R.string.feeds_post_pinned else R.string.feeds_post_unpinned
        }
    }

    /** Boost the post from another network from the hosted account on its own network, or take the boost back. */
    fun toggleBoost() {
        val current = _post.value ?: return
        val account = boostAccount(current, _hosted.value) ?: return
        val boosted = boostedFrom(current, account)
        viewModelScope.launch {
            try {
                val copies = repository.boostPost(feedId, postId, account.id, !boosted)
                _post.value = _post.value?.copy(copies = copies)
                _actionMessage.value = if (boosted) R.string.feeds_boost_taken_back else R.string.feeds_boosted
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
            }
        }
    }

    /** Block, mute or report the person on another network behind a
     *  comment; [onDone] says whether the server took it. */
    fun moderate(commentId: String, action: String, reason: String = "", onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.moderateCommenter(feedId, postId, commentId, action, reason.trim())
                _actionMessage.value = when (action) {
                    "block" -> R.string.feeds_commenter_blocked
                    "mute" -> R.string.feeds_commenter_muted
                    else -> R.string.feeds_commenter_reported
                }
                onDone(true)
            } catch (e: Exception) {
                _actionError.value = e.toMochiError()
                onDone(false)
            }
        }
    }

    // A failure goes on to the mention field, which says why nothing was found.
    suspend fun searchMembers(query: String): List<org.mochios.android.ui.components.MentionSuggestion> =
        repository.searchMembers(feedId, query).map {
            org.mochios.android.ui.components.MentionSuggestion(id = it.id, name = it.name)
        }

    private fun loadTags() {
        viewModelScope.launch {
            try {
                _tags.value = repository.getPostTags(feedId, postId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Tags are non-critical
            }
        }
    }

    /**
     * Frames arrive on the main thread, where the post's fetch and the taps'
     * holds are kept, so they are touched from one thread.
     */
    private fun subscribeToWebSocket() {
        if (feedId.isEmpty()) return
        val serverUrl = sessionManager.getServerUrlBlocking()
        subscriptionId = webSocket.subscribe(serverUrl, feedId, app = "feeds") { event -> onFrame(event) }
    }

    /**
     * Fetch the post again for a frame about it, for the socket opening again
     * after a gap, or for its feed read from the owner again. While a tap
     * waits on the server the fetch is held until none does, as a fetch
     * landing before the answer would put the old value back over the tap's
     * guess.
     */
    internal fun onFrame(event: WebSocketEvent) {
        // The socket was down, so a comment or reaction sent meanwhile is
        // gone; or a resync, whose frame names the feed and no post. Server
        // event types are slash-namespaced (feeds.star commit hook and
        // handlers).
        val whole = event.type == REOPEN || event.type == "feed/resynced"
        val about = whole || event.post == postId && event.type in FRAMES
        if (!about) return
        if (waiting > 0) stopped = true else refreshPost()
    }

    private suspend fun refreshSilently() {
        try {
            val result = repository.getPost(feedId, postId, shared = true)
            _post.value = result.post
            _permissions.value = result.permissions
            settle(result.post)
            loadHosted(result.post)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Silent refresh
        }
    }

    override fun onCleared() {
        super.onCleared()
        subscriptionId?.let { webSocket.unsubscribe(it) }
    }
}

/** The post route's argument naming the comment it is opened on. */
private const val COMMENT = "comment"

/** The frames that say something about a post has changed. */
private val FRAMES = setOf(
    "comment/create", "comment/delete", "comment/edit",
    "react/post", "react/comment", "post/edit",
    "tag/add", "tag/remove",
)
