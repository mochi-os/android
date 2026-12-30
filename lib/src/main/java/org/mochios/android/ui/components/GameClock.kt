// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/** One move from a game's chat: who played it, and when in unix seconds. */
data class GameMoveStamp(val member: String, val created: Long)

/**
 * The seconds each player of a game has used. On a live game the wait goes on:
 * [running] is the player to move, whose time counts from [since].
 */
data class GameTimes(
    val used: Map<String, Long> = emptyMap(),
    val running: String? = null,
    val since: Long = 0,
) {
    /** What [player] has used by [now]. */
    fun at(player: String, now: Long): Long {
        val waited = if (player == running) (now - since).coerceAtLeast(0) else 0
        return (used[player] ?: 0) + waited
    }
}

/**
 * The time each player has used, from when every move was made, the first timed
 * from the game's [start]. The wait after the last move leaves no row of its
 * own: it is [toMove]'s, still running on a [live] game, or up to [ended] on
 * one that stopped during it ([endedBetweenMoves]).
 */
fun gameTimes(
    moves: List<GameMoveStamp>,
    start: Long,
    toMove: String,
    live: Boolean,
    ended: Long? = null,
): GameTimes {
    val used = mutableMapOf<String, Long>()
    var previous = start
    for (move in moves) {
        // A peer's clock can run behind ours; a gap below zero is not time spent.
        used[move.member] = (used[move.member] ?: 0) + (move.created - previous).coerceAtLeast(0)
        previous = maxOf(previous, move.created)
    }
    if (live) return GameTimes(used, running = toMove, since = previous)
    if (ended != null) used[toMove] = (used[toMove] ?: 0) + (ended - previous).coerceAtLeast(0)
    return GameTimes(used)
}

/**
 * When a game stopped while a player was still to move: by resignation or an
 * [agreed] draw. Null for one a move ended, whose last gap that move already
 * accounts for. Both write the game's row, so its last change, [updated], is
 * the end. A status of "draw" covers stalemates and equal scores too, so only
 * the chat's draw_accept row tells an agreed one.
 */
fun endedBetweenMoves(status: String, updated: Long, agreed: Boolean): Long? =
    if (status == "resigned" || (status == "draw" && agreed)) updated else null

/** `0:42`, `12:05`, `1:02:05`. */
fun formatTimeUsed(seconds: Long): String {
    val whole = seconds.coerceAtLeast(0)
    val hours = whole / 3600
    val minutes = whole % 3600 / 60
    val rest = (whole % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:$rest" else "$minutes:$rest"
}

/** The time in unix seconds, kept to the second while [running] and the screen is started. */
@Composable
internal fun rememberNow(running: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    if (running) {
        WhileStarted {
            while (true) {
                val time = System.currentTimeMillis()
                now = time / 1000
                delay(1000 - time % 1000)
            }
        }
    }
    return now
}
