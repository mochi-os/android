// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError

/** A player as a game's result names them. */
data class GameResultPlayer(val id: String = "", val name: String = "")

/**
 * A finished game as a game app's `-/results` lists it. [players] includes the
 * caller; [winner] is empty on a draw; [ended] is in unix seconds. A [deleted]
 * game still counts, but has nothing left to open.
 */
data class GameResult(
    val id: String = "",
    val players: List<GameResultPlayer> = emptyList(),
    val status: String = "",
    val winner: String? = null,
    val ended: Long = 0,
    val deleted: Boolean = false,
)

enum class GameOutcome { WON, LOST, DRAWN }

data class GameTally(val won: Int = 0, val lost: Int = 0, val drawn: Int = 0) {
    val played: Int get() = won + lost + drawn

    operator fun plus(outcome: GameOutcome): GameTally = when (outcome) {
        GameOutcome.WON -> copy(won = won + 1)
        GameOutcome.LOST -> copy(lost = lost + 1)
        GameOutcome.DRAWN -> copy(drawn = drawn + 1)
    }
}

/** The games against one opponent, under the [name] the newest of them gives. */
data class GameOpponent(val id: String, val name: String, val tally: GameTally, val last: Long)

/** A player's results: [opponents] by most games, then the most recent; [games] newest first. */
data class GameStats(
    val tally: GameTally = GameTally(),
    val opponents: List<GameOpponent> = emptyList(),
    val games: List<GameResult> = emptyList(),
) {
    /** The games [opponent] played in, newest first. */
    fun against(opponent: String): List<GameResult> =
        games.filter { game -> game.players.any { player -> player.id == opponent } }
}

/** [me]'s result in [game]. The servers leave the winner empty on a draw. */
fun gameOutcome(game: GameResult, me: String): GameOutcome = when {
    game.winner.isNullOrEmpty() -> GameOutcome.DRAWN
    game.winner == me -> GameOutcome.WON
    else -> GameOutcome.LOST
}

/** [me]'s totals over [results], and one row for each other player in them. */
fun summariseGames(results: List<GameResult>, me: String): GameStats {
    val games = results.sortedByDescending { game -> game.ended }
    var tally = GameTally()
    val opponents = LinkedHashMap<String, GameOpponent>()
    for (game in games) {
        val outcome = gameOutcome(game, me)
        tally += outcome
        for (player in game.players) {
            if (player.id.isEmpty() || player.id == me) continue
            // Newest first, so the first game against them names them.
            val row = opponents[player.id] ?: GameOpponent(player.id, player.name, GameTally(), game.ended)
            opponents[player.id] = row.copy(name = row.name.ifEmpty { player.name }, tally = row.tally + outcome)
        }
    }
    return GameStats(
        tally = tally,
        opponents = opponents.values.sortedWith(
            compareByDescending<GameOpponent> { row -> row.tally.played }.thenByDescending { row -> row.last },
        ),
        games = games,
    )
}

/** What the statistics screen shows; [stats] is null until the results have been read. */
data class GameStatsState(
    val stats: GameStats? = null,
    val identity: String = "",
    val isLoading: Boolean = false,
    val error: MochiError? = null,
)

/**
 * The finished games of a chess, go or words player, for [GameStatsScreen].
 *
 * @param scope where the reads run; a view model's.
 * @param identity the player's entity id.
 * @param fetch reads the results.
 */
class GameResults(
    private val scope: CoroutineScope,
    private val identity: suspend () -> String,
    private val fetch: suspend () -> List<GameResult>,
) {
    private val _state = MutableStateFlow(GameStatsState(isLoading = true))
    val state: StateFlow<GameStatsState> = _state.asStateFlow()

    private var reading: Job? = null

    /** Read the results, keeping those shown until the new ones arrive. */
    fun load() {
        reading?.cancel()
        reading = scope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val me = identity()
                val stats = summariseGames(fetch(), me)
                _state.update { GameStatsState(stats = stats, identity = me) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = e.toMochiError()) }
            }
        }
    }
}
