// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.engine

/**
 * A position of a game: the board, the stones each side had taken by then, and
 * the point of the [move] that led to it, null at the start and after a pass.
 */
data class Position(
    val fen: String,
    val move: Pair<Int, Int>?,
    val capturesBlack: Int,
    val capturesWhite: Int,
)

/** One entry of a game's record: whose, and its point, or no point for a pass. */
private val ENTRY = Regex("""([BW])\[(?:(\d+),(\d+)|pass)]""")

private val SIZES = setOf(9, 13, 19)

private fun entries(record: String): List<String> = record.split(';').filter { entry -> entry.isNotEmpty() }

/**
 * The points a game's record plays, in order, as the board labels them: "D4",
 * or null for a pass. An entry that names no point of the board is left out.
 */
fun movePoints(record: String, size: Int): List<String?> = buildList {
    for (entry in entries(record)) {
        val match = ENTRY.matchEntire(entry) ?: continue
        if (match.groupValues[2].isEmpty()) {
            add(null)
            continue
        }
        val row = match.groupValues[2].toIntOrNull() ?: continue
        val col = match.groupValues[3].toIntOrNull() ?: continue
        if (row < size && col < size) add(GoGame.coordToLabel(row, col, size))
    }
}

/**
 * Every position of a game, the start first, for stepping through it once it
 * has ended. The record is what the players' clients wrote, so one that does
 * not play out to the stored position, [fen], gives no replay at all rather
 * than some other game's.
 */
fun replayPositions(size: Int, record: String, fen: String): List<Position> {
    val entries = entries(record)
    if (size !in SIZES || entries.isEmpty()) return emptyList()
    var game = GoGame(size)
    val positions = mutableListOf(position(game, null))
    for (entry in entries) {
        val match = ENTRY.matchEntire(entry) ?: return emptyList()
        if (match.groupValues[1].single() != game.turn.stoneChar) return emptyList()
        if (match.groupValues[2].isEmpty()) {
            game = game.pass()
            positions += position(game, null)
            continue
        }
        val row = match.groupValues[2].toIntOrNull() ?: return emptyList()
        val col = match.groupValues[3].toIntOrNull() ?: return emptyList()
        if (!game.isLegal(row, col)) return emptyList()
        game = game.place(row, col)
        positions += position(game, row to col)
    }
    return if (stones(positions.last().fen) == stones(fen)) positions else emptyList()
}

private fun position(game: GoGame, move: Pair<Int, Int>?) =
    Position(game.board, move, game.capturesBlack, game.capturesWhite)

private fun stones(fen: String): String = fen.trim().substringBefore(' ')
