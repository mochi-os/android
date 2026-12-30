// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.ui.detail.board

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.PieceType
import com.github.bhlangonijr.chesslib.Side
import org.mochios.chess.R
import org.mochios.chess.engine.loadPosition
import org.mochios.android.i18n.LocalFormat
import org.mochios.chess.engine.Played

/**
 * Least valuable first; mirrors the web's `CAPTURED_PIECE_ORDER`.
 */
private val CAPTURED_ORDER = listOf(
    PieceType.PAWN,
    PieceType.KNIGHT,
    PieceType.BISHOP,
    PieceType.ROOK,
    PieceType.QUEEN,
)

private val STRIP_TEXT = Color(0xFF111827)

private val STARTING_COUNTS: Map<PieceType, Int> = mapOf(
    PieceType.PAWN to 8,
    PieceType.KNIGHT to 2,
    PieceType.BISHOP to 2,
    PieceType.ROOK to 2,
    PieceType.QUEEN to 1,
)

/**
 * One captured type; [count] is at least 1, zero-count types are omitted.
 */
data class CapturedPiece(val type: PieceType, val count: Int)

/**
 * (captured by White, captured by Black) after [moves] from [start]: the moves
 * that took something, on top of whatever that position already lacked.
 * Counting the position reached alone credits a promoted pawn as a capture. A
 * record lost to an older client starts at the position, which then gives its
 * count alone.
 */
fun capturedPieces(start: String, moves: List<Played>): Pair<List<CapturedPiece>, List<CapturedPiece>> {
    val (white, black) = missing(start)
    for (move in moves) {
        val type = move.captured ?: continue
        // White taking a piece leaves Black without it, and the other way round.
        val loser = if (move.side == Side.WHITE) black else white
        loser[type] = (loser[type] ?: 0) + 1
    }
    return pieces(black) to pieces(white)
}

/**
 * What White and Black lack of their starting sets in [fen]. A piece above its
 * starting count is a promoted pawn, so it is counted back as that pawn rather
 * than as a pawn taken.
 */
private fun missing(fen: String): Pair<MutableMap<PieceType, Int>, MutableMap<PieceType, Int>> {
    val board = loadPosition(fen) ?: return mutableMapOf<PieceType, Int>() to mutableMapOf()
    fun side(side: Side): MutableMap<PieceType, Int> {
        val have = CAPTURED_ORDER.associateWith { type -> board.getPieceLocation(Piece.make(side, type)).size }
        val gone = mutableMapOf<PieceType, Int>()
        var promoted = 0
        for (type in CAPTURED_ORDER) {
            if (type == PieceType.PAWN) continue
            val start = STARTING_COUNTS.getValue(type)
            promoted += (have.getValue(type) - start).coerceAtLeast(0)
            gone[type] = (start - have.getValue(type)).coerceAtLeast(0)
        }
        gone[PieceType.PAWN] = (STARTING_COUNTS.getValue(PieceType.PAWN) - have.getValue(PieceType.PAWN) - promoted)
            .coerceAtLeast(0)
        return gone
    }
    return side(Side.WHITE) to side(Side.BLACK)
}

private fun pieces(counts: Map<PieceType, Int>): List<CapturedPiece> =
    CAPTURED_ORDER.mapNotNull { type ->
        val count = counts[type] ?: 0
        if (count > 0) CapturedPiece(type, count) else null
    }

/**
 * The pieces one side has taken, on its player's row: a glyph for each type
 * with its `×N`, in the colour of the pieces taken (the opponent of
 * [capturedByColor]). Nothing at all while there are none. They sit on the
 * board square colour they contrast with - white on the dark square, black on
 * the light - since the glyphs carry no outline and a theme surface can match
 * either.
 */
@Composable
fun CapturedPiecesStrip(
    capturedByColor: Char,
    pieces: List<CapturedPiece>,
    modifier: Modifier = Modifier,
) {
    if (pieces.isEmpty()) return
    val side = if (capturedByColor == 'w') Side.BLACK else Side.WHITE
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (side == Side.WHITE) DARK_SQUARE else LIGHT_SQUARE)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (entry in pieces) CapturedPieceCell(side = side, entry = entry)
    }
}

@Composable
private fun CapturedPieceCell(side: Side, entry: CapturedPiece) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            ChessPieceIcon(
                piece = Piece.make(side, entry.type),
                // Sized to its box, whatever the user's text size.
                fontSize = with(LocalDensity.current) { 15.dp.toSp() },
                // Its line is taller than the box, which would otherwise show the line's top.
                modifier = Modifier.wrapContentHeight(unbounded = true),
            )
        }
        if (entry.count > 1) {
            Text(
                text = stringResource(R.string.chess_captured_multiplier, LocalFormat.current.formatNumber(entry.count)),
                style = MaterialTheme.typography.labelSmall,
                color = STRIP_TEXT,
                maxLines = 1,
            )
        }
    }
}
