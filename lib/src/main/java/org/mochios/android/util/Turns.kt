// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Writes that wait their turn, one container at a time: a board's moves and
 * reparents, sent in the order they were made. Sent at once, a later drag
 * could reach the server first, and a drop beside a card whose own move had
 * not landed would go beside where it was.
 *
 * The writes run in a scope of their own, so those still waiting when the
 * screen that made them closes are sent all the same, and on the main thread,
 * where that screen reads what each answers. A write whose turn comes after
 * the signed-in account has changed is not sent, since each request carries
 * the account signed in when it goes: [generation] names the account the
 * writes are made as, changing whenever another signs in.
 */
class Turns(private val generation: () -> Int) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Each container's turn to write. */
    private val turns = ConcurrentHashMap<String, Mutex>()

    /**
     * Runs [write] once every write [queue]d for [container] before it has
     * run, or [dropped] in its place when the account has changed since.
     */
    fun queue(container: String, dropped: () -> Unit = {}, write: suspend () -> Unit): Job {
        val started = generation()
        return scope.launch {
            turns.computeIfAbsent(container) { Mutex() }.withLock {
                if (generation() != started) dropped() else write()
            }
        }
    }
}
