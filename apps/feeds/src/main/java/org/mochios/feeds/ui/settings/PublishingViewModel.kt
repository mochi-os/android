// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.settings

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.files.Downloads
import org.mochios.android.util.NaturalCompare
import org.mochios.feeds.R
import org.mochios.feeds.model.Filter
import org.mochios.feeds.model.PublishAccount
import org.mochios.feeds.model.PublishState
import org.mochios.feeds.repository.FeedsRepository
import javax.inject.Inject

/** What the publishing and filters sections tell the owner, for the screen to put in words. */
sealed interface PublishEvent {
    /** An action failed; [fallback] names it where the error says nothing. */
    data class Failure(val error: MochiError, val fallback: Int) : PublishEvent

    data class Deleted(val count: Int) : PublishEvent

    data class Generator(val on: Boolean) : PublishEvent

    /** An import from an account: how many so far, and whether more follow. */
    data class Imported(val kind: String, val count: Int, val more: Boolean) : PublishEvent
}

/** The network an account publishes on: a linked Mastodon account's is the fediverse, as a hosted one's is. */
private fun networkOf(account: PublishAccount): String = if (account.type == "mastodon") "fediverse" else account.type

/** The networks the server offers that none of the owner's accounts is on, each with a way to set one up. */
internal fun unset(offered: List<String>, accounts: List<PublishAccount>): List<String> =
    offered.filter { network -> accounts.none { account -> networkOf(account) == network } }

/** The copies a feed keeps on an account that just left its list, offered for deletion. */
data class KeptCopies(val account: PublishAccount, val count: Int)

/**
 * The archive files kept for an account; [files] is null while they load.
 * [repository] says why the last backup kept no repository, if it kept none,
 * and [error] why the files could not be read.
 */
data class AccountBackups(
    val account: PublishAccount,
    val files: List<String>?,
    val repository: String = "",
    val error: MochiError? = null,
)

/**
 * Where a public feed publishes - the owner's accounts on other networks, each
 * switched on or off for the feed, with each account's history imported and
 * its archive downloaded - and the reader's keyword filters on the feed.
 */
@HiltViewModel
class PublishingViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: FeedsRepository,
    private val downloads: Downloads,
) : ViewModel() {

    val feedId: String = savedStateHandle.get<String>("feedId") ?: ""

    private val _publish = MutableStateFlow<PublishState?>(null)
    val publish: StateFlow<PublishState?> = _publish.asStateFlow()

    /** What changes are waiting or running for: an account, a filter, or "filter" for an add. */
    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    /**
     * Where an account's switch was moved to while its change goes, by
     * account: it moves when tapped, and shows the list the server answers
     * with once the change is done, or goes back if it is refused.
     */
    private val _moving = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val moving: StateFlow<Map<String, Boolean>> = _moving.asStateFlow()

    private val _kept = MutableStateFlow<KeptCopies?>(null)
    val kept: StateFlow<KeptCopies?> = _kept.asStateFlow()

    private val _backups = MutableStateFlow<AccountBackups?>(null)
    val backups: StateFlow<AccountBackups?> = _backups.asStateFlow()

    private val _filters = MutableStateFlow<List<Filter>>(emptyList())
    val filters: StateFlow<List<Filter>> = _filters.asStateFlow()

    private val _events = MutableSharedFlow<PublishEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<PublishEvent> = _events.asSharedFlow()

    /** The accounts in the order shown: by address. */
    fun accounts(state: PublishState?): List<PublishAccount> =
        state?.accounts.orEmpty().sortedWith(compareBy(NaturalCompare) { it.identifier })

    // The server's refusal to publish the feed anywhere: a private feed's,
    // which says only a public feed publishes, for Publish to to show.
    private val _refusal = MutableStateFlow<MochiError?>(null)
    val refusal: StateFlow<MochiError?> = _refusal.asStateFlow()

    // Any other failure to read it, shown on Publish to with a retry.
    private val _failure = MutableStateFlow<MochiError?>(null)
    val failure: StateFlow<MochiError?> = _failure.asStateFlow()

    /** Read where the feed publishes, for a public feed the user owns. */
    fun loadPublish() {
        viewModelScope.launch {
            try {
                _publish.value = repository.getPublish(feedId)
                _refusal.value = null
                _failure.value = null
            } catch (e: MochiError.ForbiddenError) {
                _publish.value = null
                _refusal.value = e
                _failure.value = null
            } catch (e: Exception) {
                _failure.value = e.toMochiError()
            }
        }
    }

    fun loadFilters() {
        viewModelScope.launch {
            try {
                _filters.value = sorted(repository.getFilters(feedId))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No filters to show.
            }
        }
    }

    /** Switch the feed's publishing to [account] on or off; turning it off offers to delete the copies kept there. */
    fun toggle(account: PublishAccount, on: Boolean) {
        if (_publish.value == null || account.id in _busy.value) return
        _moving.update { it + (account.id to on) }
        change(account.id, R.string.feeds_publish_failed) {
            try {
                // Only this account is sent, so a change made meanwhile in
                // another page or on another device is not undone; the list
                // shown is the one the server answers with.
                val state = _publish.value ?: return@change
                val saved = repository.setPublish(feedId, account.id, on)
                _publish.value = (_publish.value ?: state).copy(publish = saved.publish)
                val count = saved.kept[account.id] ?: 0
                if (!on && count > 0) _kept.value = KeptCopies(account, count)
            } finally {
                _moving.update { it - account.id }
            }
        }
    }

    fun keep() {
        _kept.value = null
    }

    /** Delete the copies the feed published on an account it no longer publishes to. */
    fun forget(account: PublishAccount) {
        _kept.value = null
        change(account.id, R.string.feeds_copies_delete_failed) {
            val deleted = repository.forgetCopies(feedId, account.id)
            _events.emit(PublishEvent.Deleted(deleted))
            _publish.value = repository.getPublish(feedId)
        }
    }

    /** Publish the feed as a Bluesky custom feed from a hosted Bluesky account, or stop. */
    fun generator(account: PublishAccount, on: Boolean) {
        change(account.id, R.string.feeds_generator_failed) {
            val generators = repository.setGenerator(feedId, account.id, on)
            _publish.value = _publish.value?.copy(generators = generators)
            _events.emit(PublishEvent.Generator(on))
        }
    }

    /** Bring an account's posts, bookmarks or follows into the feed. */
    fun importFrom(account: PublishAccount, kind: String) {
        change(account.id, R.string.feeds_import_failed) {
            val answer = repository.importAccount(feedId, account.id, kind)
            _events.emit(PublishEvent.Imported(kind, answer.imported, answer.more))
            // People on a server the app may not read yet: the user is asked
            // for each server now, and those allowed are added, the account
            // shown busy meanwhile.
            if (answer.waiting.isNotEmpty()) _asking.value = account.id
            asker.ask(answer.waiting.map { it.server })
        }
    }

    private val asker = WaitingAsker(
        viewModelScope, repository, feedId,
        added = { answer ->
            viewModelScope.launch { _events.emit(PublishEvent.Imported("follows", answer.imported, answer.more)) }
        },
        failed = { e ->
            viewModelScope.launch { _events.emit(PublishEvent.Failure(e.toMochiError(), R.string.feeds_import_failed)) }
        },
    )

    /** The permission a server people wait on needs, while the user is asked for it. */
    val waitingPermission: StateFlow<PendingPermission?> = asker.pending

    /** Whether people an import left waiting are being added, and from which account's import. */
    val addingWaiting: StateFlow<Boolean> = asker.working
    private val _asking = MutableStateFlow<String?>(null)
    val asking: StateFlow<String?> = _asking.asStateFlow()

    fun allowWaitingPermission() = asker.allow()

    fun denyWaitingPermission() = asker.decline()

    private var listing: Job? = null

    /** List the archive files kept for [account], from its menu and from Retry after a failure. */
    fun openBackups(account: PublishAccount) {
        listing?.cancel()
        _backups.value = AccountBackups(account, null)
        listing = viewModelScope.launch {
            _backups.value = try {
                val found = repository.backups(feedId, account.id)
                AccountBackups(account, found.files, found.repository)
            } catch (e: Exception) {
                AccountBackups(account, null, error = e.toMochiError())
            }
        }
    }

    fun closeBackups() {
        listing?.cancel()
        _backups.value = null
    }

    /**
     * Saves one archive file of [account] into [destination], through the feeds
     * client: the transfer outlives this screen, and says how it ended.
     */
    fun saveBackup(account: String, name: String, destination: Uri) {
        downloads.save(destination, name) { repository.backupFile(feedId, account, name) }
    }

    /** Add a keyword filter; [onAdded] runs once the server has it. */
    fun addFilter(phrase: String, onAdded: () -> Unit = {}) {
        val value = phrase.trim()
        if (value.isEmpty()) return
        change("filter", R.string.feeds_filter_add_failed) {
            _filters.value = sorted(repository.addFilter(feedId, value.take(100)))
            onAdded()
        }
    }

    fun removeFilter(filter: Filter) {
        change(filter.id, R.string.feeds_filter_remove_failed) {
            _filters.value = sorted(repository.removeFilter(feedId, filter.id))
        }
    }

    // Actions run one at a time, in the order tapped: one tapped while another
    // runs waits here instead of being dropped, and shows as busy meanwhile.
    private val queue = Mutex()

    private fun change(key: String, fallback: Int, block: suspend () -> Unit) {
        // The same action tapped again while it waits or runs is the one tap.
        if (key in _busy.value) return
        _busy.update { it + key }
        viewModelScope.launch {
            queue.withLock {
                try {
                    block()
                } catch (e: Exception) {
                    _events.emit(PublishEvent.Failure(e.toMochiError(), fallback))
                } finally {
                    _busy.update { it - key }
                }
            }
        }
    }

    private fun sorted(filters: List<Filter>) = filters.sortedWith(compareBy(NaturalCompare) { it.phrase })
}
