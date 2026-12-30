// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.engine

import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.PieceType
import com.github.bhlangonijr.chesslib.Side

/** A position of a game: its FEN, and the move that led to it, null at the start. */
data class Position(val fen: String, val move: Played?)

/**
 * A game's moves as its screen shows them.
 *
 * @property moves every move in order, in SAN.
 * @property start the position [played] starts from.
 * @property played the moves that replay to the game's position.
 * @property replayable whether [played] holds the same moves as [moves], so an
 *     ended game can be stepped through.
 */
data class Score(
    val moves: List<String> = emptyList(),
    val start: String = START,
    val played: List<Played> = emptyList(),
    val replayable: Boolean = true,
) {
    /** The squares of the move played last, for the board's highlight. */
    val last: Pair<String, String>? get() = played.lastOrNull()?.let { move -> move.from to move.to }

    /** Every position, the start first; none without moves, or without a replay. */
    val positions: List<Position> by lazy {
        if (!replayable || played.isEmpty()) {
            emptyList()
        } else {
            listOf(Position(start, null)) + played.map { move -> Position(move.fen, move) }
        }
    }

    /** This score with [move] played after it. */
    fun after(move: Played): Score = copy(moves = moves + move.san, played = played + move)
}

/**
 * The score of a game stored as [fen] and [pgn], from its record or, where
 * that is cut short, from its chat.
 *
 * Older web clients replaced the stored PGN with each move, leaving a record
 * that starts part way through, or none. Every move also left a row in the
 * chat with its SAN: [lines], in order, or empty while they have not all been
 * read. Played from the start they give the score back, trusted only when they
 * reach the stored position. Lines that do not are still what was played, so
 * they are listed, without a replay.
 */
fun gameScore(fen: String, pgn: String, lines: List<String>): Score {
    val stored = Record.resume(fen, pgn)
    if (stored != null && (lines.isEmpty() || stored.start == START)) return score(stored)
    if (stored == null && lines.isEmpty()) return Score(start = fen)
    val rebuilt = Record.of(lines)
    if (rebuilt != null && stored != null && rebuilt.fen == loadPosition(fen)?.let(::fen)) return score(rebuilt)
    return Score(
        moves = lines,
        start = stored?.start ?: fen,
        played = stored?.moves?.toList().orEmpty(),
        replayable = false,
    )
}

private fun score(record: Record): Score =
    Score(moves = record.moves.map { move -> move.san }, start = record.start, played = record.moves.toList())

/** How far White is ahead in material at [fen], in pawns; negative when Black is. */
fun materialLead(fen: String): Int {
    val board = loadPosition(fen) ?: return 0
    return VALUES.entries.sumOf { (type, value) ->
        val white = board.getPieceLocation(Piece.make(Side.WHITE, type)).size
        val black = board.getPieceLocation(Piece.make(Side.BLACK, type)).size
        (white - black) * value
    }
}

private val VALUES = mapOf(
    PieceType.PAWN to 1,
    PieceType.KNIGHT to 3,
    PieceType.BISHOP to 3,
    PieceType.ROOK to 5,
    PieceType.QUEEN to 9,
)
