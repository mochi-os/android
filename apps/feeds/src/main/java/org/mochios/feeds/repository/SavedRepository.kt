// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.repository

import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mochios.android.api.unwrap
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.catching
import org.mochios.feeds.api.FeedsApi
import org.mochios.feeds.model.Post
import org.mochios.feeds.model.SavedItem
import org.mochios.feeds.model.SavedKey
import org.mochios.feeds.model.SavedSnapshot
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory mirror of the user's saved posts (server-side, per-user database)
 * so cards read [isSaved] synchronously; mutations apply optimistically.
 * Mirrors web lib/saved.ts. [load] once on entering feeds (the router does
 * this). The posts are the signed-in account's own: signing out, or in as
 * somebody else, empties the mirror.
 */
@Singleton
class SavedRepository @Inject constructor(
    private val api: FeedsApi,
    private val gson: Gson,
    private val session: SessionManager,
) {
    private val _saved = MutableStateFlow<List<SavedItem>>(emptyList())
    val saved: StateFlow<List<SavedItem>> = _saved.asStateFlow()

    /** The saved posts by their feed and id, as the server keys them. */
    private val _savedKeys = MutableStateFlow<Set<SavedKey>>(emptySet())
    val savedKeys: StateFlow<Set<SavedKey>> = _savedKeys.asStateFlow()

    /** Guards the mirror's bookkeeping against the session's watcher. */
    private val lock = Any()

    /** The account whose saved posts the mirror was read for; null while it
     *  holds none read. */
    private var account: String? = null

    /** Whether the watcher has seen the signed-in identity yet, and which. */
    private var watching = false
    private var seen: String? = null

    /** Moved on as the account changes: a read or a revert begun for the
     *  previous account leaves the mirror alone. */
    private var generation = 0

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            session.boundIdentity.collect { identity -> watch(identity) }
        }
    }

    /**
     * Empties the mirror whenever the signed-in identity changes, to or from
     * none included. The first identity seen only empties a mirror read for
     * someone else: a read already under way for it is kept.
     */
    private fun watch(identity: String?) {
        synchronized(lock) {
            if (watching && identity == seen) return
            val first = !watching
            watching = true
            seen = identity
            if (first && account == identity) return
            if (!first) generation++
            account = null
            _saved.value = emptyList()
            _savedKeys.value = emptySet()
        }
    }

    /** Whether post [id] of feed [feed] is saved. */
    fun isSaved(feed: String, id: String): Boolean = _savedKeys.value.contains(SavedKey(feed, id))

    private fun started(): Int = synchronized(lock) { generation }

    /** Puts [saved] in the mirror, unless the account has changed since
     *  [started]; [identity] is the account it was read for. */
    private fun mirror(started: Int, saved: List<SavedItem>, identity: String? = null) {
        synchronized(lock) {
            if (generation != started) return
            _saved.value = saved
            _savedKeys.value = saved.mapTo(HashSet()) { item -> item.key }
            if (identity != null) account = identity
        }
    }

    /** Fetch the saved list and populate the mirror. Errors are swallowed so the
     *  bookmark UI degrades gracefully (e.g. before login completes). */
    suspend fun load() {
        // Read only for a known identity: read for none, a later sign-in
        // could not tell them from its own.
        val identity = session.getBoundIdentity() ?: return
        val started = started()
        try {
            // Read with the app's Gson, whose null guard gives a field a
            // snapshot leaves out or sends null (the web's leaves out an empty
            // caption) its default.
            val saved = api.listSaved().unwrap().saved
            // Signed out, or in as somebody else, before the watcher has seen it.
            if (session.getBoundIdentity() != identity) return
            mirror(started, saved, identity)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Leave the existing cache untouched on failure.
        }
    }

    /** Toggle saved state. Returns the new state (true = now saved). Throws on
     *  API failure, after reverting the optimistic update. */
    suspend fun toggle(post: Post): Boolean =
        if (isSaved(post.feed, post.id)) {
            remove(post.feed, post.id); false
        } else {
            add(post); true
        }

    suspend fun add(post: Post) {
        val key = SavedKey(post.feed, post.id)
        if (_savedKeys.value.contains(key)) return
        val snapshot = snapshotOf(post)
        val started = started()
        _saved.value = listOf(SavedItem(snapshot, System.currentTimeMillis() / 1000)) + _saved.value
        _savedKeys.value = _savedKeys.value + key
        settle(started, undo = { saved -> saved.filterNot { item -> item.key == key } }) {
            api.addSaved(post.id, gson.toJson(snapshot), post.feed).unwrap()
        }
    }

    /** Removes post [id] of feed [feed]: another feed's post sharing its id stays saved. */
    suspend fun remove(feed: String, id: String) {
        val key = SavedKey(feed, id)
        val previousSaved = _saved.value
        if (!_savedKeys.value.contains(key)) return
        val removed = previousSaved.filter { item -> item.key == key }
        val started = started()
        _saved.value = previousSaved.filterNot { item -> item.key == key }
        _savedKeys.value = _savedKeys.value - key
        settle(started, undo = { saved -> merged(saved, removed) }) { api.removeSaved(id, feed).unwrap() }
    }

    suspend fun clear() {
        val started = started()
        val previousSaved = _saved.value
        _saved.value = emptyList()
        _savedKeys.value = emptySet()
        settle(started, undo = { saved -> merged(saved, previousSaved) }) { api.clearSaved().unwrap() }
    }

    /**
     * Sends [request], the server's half of a change the mirror already
     * shows, and waits for its answer whatever cancels the caller: cut short,
     * whether the change landed would be unknown, and taking it back would
     * hide one the server made. A refusal takes back this change alone, by
     * [undo], and is thrown: the posts other screens saved or removed while
     * it waited stay as they are. A caller cancelled meanwhile is then thrown
     * the cancellation, the mirror as the server's answer left it.
     */
    private suspend fun settle(started: Int, undo: (List<SavedItem>) -> List<SavedItem>, request: suspend () -> Unit) {
        val outcome = withContext(NonCancellable) { catching { request() } }
        if (outcome.isFailure) revise(started, undo)
        currentCoroutineContext().ensureActive()
        outcome.getOrThrow()
    }

    /** Applies [change] to the mirror as it is now, unless the account has changed since [started]. */
    private fun revise(started: Int, change: (List<SavedItem>) -> List<SavedItem>) {
        synchronized(lock) {
            if (generation != started) return
            val saved = change(_saved.value)
            _saved.value = saved
            _savedKeys.value = saved.mapTo(HashSet()) { item -> item.key }
        }
    }

    /**
     * [saved] with each of [back] it does not hold put back by its own
     * [SavedItem.created], most recently saved first as the server lists
     * them. The rest keep their order: sorted again, a post saved here, timed
     * by the phone's clock, would move among those the server timed.
     */
    private fun merged(saved: List<SavedItem>, back: List<SavedItem>): List<SavedItem> {
        val result = saved.toMutableList()
        val held = saved.mapTo(HashSet()) { item -> item.key }
        for (item in back) {
            if (!held.add(item.key)) continue
            val place = result.indexOfFirst { other -> other.created < item.created }
            result.add(if (place < 0) result.size else place, item)
        }
        return result
    }

}

/**
 * Snapshot persisted for a post, in the web schema. The server's
 * `body_markdown` is the rendered HTML (feeds.star sets it to
 * `markdown(body)`), so it goes in [SavedSnapshot.bodyHtml] and `body` stays
 * the raw source - web maps it the same way.
 */
internal fun snapshotOf(post: Post): SavedSnapshot = SavedSnapshot(
    id = post.id,
    feedId = post.feed,
    feedFingerprint = post.feedFingerprint,
    feedName = post.feedName,
    author = post.source?.name?.takeIf { it.isNotBlank() } ?: post.feedName,
    created = post.created,
    body = post.body,
    bodyHtml = post.bodyMarkdown,
    data = post.data,
    attachments = post.attachments,
    tags = post.tags,
)
