// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.repository

import com.google.gson.JsonElement
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.catching
import java.util.concurrent.atomic.AtomicInteger
import com.google.gson.Gson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrap
import org.mochios.market.api.MarketApi
import org.mochios.market.model.Listing
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory mirror of the user's saved listings, hydrated from `-/saved/list`;
 * mutations write through optimistically and revert on failure. Rows are full
 * [Listing] snapshots, so the Saved screen renders straight off [saved].
 */
@Singleton
class SavedRepository @Inject constructor(
    private val api: MarketApi,
    session: SessionManager,
) {
    private val gson = Gson()
    private val mutex = Mutex()

    private val _saved = MutableStateFlow<List<Listing>>(emptyList())

    // The mirror holds one account's saved listings, so it is emptied whenever
    // the signed-in identity changes; the next account on the phone was
    // otherwise shown them until a read succeeded. A read or a revert begun
    // before the change does not write them back after it.
    private val generation = AtomicInteger()

    /** The identity the mirror holds saved listings for. */
    @Volatile
    private var holder: String? = null

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            session.boundIdentity.collect { identity ->
                // From no account to one there is nothing to clear: signing
                // out cleared it. Clearing then would also drop the first read
                // of a cold start.
                if (identity != holder) {
                    if (holder != null) {
                        generation.incrementAndGet()
                        _saved.value = emptyList()
                    }
                    holder = identity
                }
            }
        }
    }

    /** The current saved listings, most recently saved first. */
    val saved: StateFlow<List<Listing>> = _saved.asStateFlow()

    /** Stream of the saved listing ids as strings (for save-toggle UI on cards). */
    fun observeIds(): Flow<Set<String>> =
        _saved.map { list -> list.mapTo(mutableSetOf()) { it.id.toString() } }

    /**
     * Hydrate the mirror from the server; a failure (including a 401 before
     * login completes) leaves it untouched and is answered, for a screen that
     * shows the list to say why it is empty. Under the same lock as [toggle]
     * and [clear], so a read under way cannot put back what a toggle has just
     * changed.
     */
    suspend fun refresh(): MochiError? = mutex.withLock {
        val started = generation.get()
        try {
            val response = api.listSaved().unwrap()
            hold(response.saved, started)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.toMochiError()
        }
    }

    /**
     * Hold [listings] as the server has them, unless the account changed since
     * [started], when the mirror stays empty for the next one.
     */
    private fun hold(listings: List<Listing>, started: Int) {
        if (generation.get() == started) _saved.value = listings
    }

    /**
     * The saved listings a `saved/add` or `saved/remove` answered, in
     * `saved/list`'s shape; an older server answers a flag, and the optimistic
     * change then stands.
     */
    private fun answered(change: JsonElement?): List<Listing>? =
        change?.takeIf { element -> element.isJsonArray }?.let { element -> gson.fromJson(element, LISTINGS) }

    /**
     * Toggle saved state optimistically, reverting on failure; returns the new
     * state. Takes the full [Listing] because the server stores a snapshot.
     */
    suspend fun toggle(listing: Listing): Boolean = mutex.withLock {
        val id = listing.id
        val idString = id.toString()
        val started = generation.get()
        val previous = _saved.value
        return if (previous.any { it.id == id }) {
            _saved.value = previous.filterNot { it.id == id }
            // unwrap() turns a non-2xx answer into an exception, so a refused
            // write reverts the mirror instead of reporting success.
            settle(started, previous) {
                answered(api.removeSaved(idString).unwrap().saved)?.let { listings -> hold(listings, started) }
            }
            false
        } else {
            _saved.value = listOf(listing) + previous
            settle(started, previous) {
                answered(api.addSaved(idString, gson.toJson(listing)).unwrap().saved)?.let { listings -> hold(listings, started) }
            }
            true
        }
    }

    /** Remove every saved listing. Optimistic, with rollback on failure. */
    suspend fun clear() = mutex.withLock {
        val started = generation.get()
        val previous = _saved.value
        _saved.value = emptyList()
        settle(started, previous) { api.clearSaved().unwrap() }
    }

    /**
     * Sends [request], the server's half of a change the mirror already
     * shows, and waits for its answer whatever cancels the caller: cut short,
     * whether the change landed would be unknown, and putting [previous] back
     * would hide one the server made. A refusal puts [previous] back and is
     * thrown; a caller cancelled meanwhile is then thrown the cancellation,
     * the mirror as the server's answer left it.
     */
    private suspend fun settle(started: Int, previous: List<Listing>, request: suspend () -> Unit) {
        val outcome = withContext(NonCancellable) { catching { request() } }
        if (outcome.isFailure && generation.get() == started) _saved.value = previous
        currentCoroutineContext().ensureActive()
        outcome.getOrThrow()
    }

    private companion object {
        val LISTINGS: java.lang.reflect.Type = object : TypeToken<List<Listing>>() {}.type
    }
}
