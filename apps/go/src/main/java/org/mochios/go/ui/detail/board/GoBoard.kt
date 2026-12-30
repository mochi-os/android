// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.ui.detail.board

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.mochios.go.R
import org.mochios.go.engine.GoGame
import org.mochios.go.engine.Territory
import org.mochios.go.engine.Stone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Star-point (hoshi) coordinates as 0-based (row, col); mirrors web's
 * `STAR_POINTS`.
 */
private val STAR_POINTS: Map<Int, List<Pair<Int, Int>>> = mapOf(
    9 to listOf(2 to 2, 2 to 6, 4 to 4, 6 to 2, 6 to 6),
    13 to listOf(3 to 3, 3 to 9, 6 to 6, 9 to 3, 9 to 9),
    19 to listOf(
        3 to 3, 3 to 9, 3 to 15,
        9 to 3, 9 to 9, 9 to 15,
        15 to 3, 15 to 9, 15 to 15,
    ),
)

/** The board's colours, the web's `--go-board-*` tokens in the light and the dark theme. */
private class BoardColours(val background: Color, val grid: Color, val label: Color)

private val LightBoard = BoardColours(Color(0xFFDCC091), Color(0xFF1D1D1D), Color(0xFF2E2E2E))
private val DarkBoard = BoardColours(Color(0xFFB6915F), Color(0xFF060606), Color(0xFF161616))

/** Black stone fill colour. */
private val BlackStoneFill = Color(0xFF1A1A1A)
/** Black stone outline colour. */
private val BlackStoneStroke = Color(0xFF000000)
/** White stone fill colour. */
private val WhiteStoneFill = Color(0xFFFAFAFA)
/** White stone outline colour. */
private val WhiteStoneStroke = Color(0xFF666666)
/** Last-move marker fill — vivid red for visibility on both stone colours. */
private val LastMoveMarker = Color(0xFFE53935)
/** Territory overlay fills, translucent so the grid stays readable beneath. */
private val BlackTerritory = Color(0x591A1A1A)
private val WhiteTerritory = Color(0x59FAFAFA)

/**
 * Column labels. I is skipped by Go convention, so the 19th column is T.
 * Matches the web board's `ABCDEFGHJKLMNOPQRST`.
 */
private const val COLUMN_LETTERS = "ABCDEFGHJKLMNOPQRST"

/** A stone shown but not yet played, on the position [fen]; a later one has moved on without it. */
private data class ShownStone(val row: Int, val col: Int, val fen: String)

/**
 * Canvas rendering of a 9/13/19 board, square and sized to its container. Taps
 * are honoured only when the game is active and it is the local player's turn.
 * A stone cannot be taken back, and a point of a 19×19 board is smaller than a
 * fingertip, so the first tap on a legal point shows the stone and a second on
 * the same point plays it: [onPlace] fires then, and the caller owns the
 * network round trip. [replaying] says [fen] is an earlier position than the
 * one the game ended on, which has no territory to show.
 */
@Composable
fun GoBoard(
    fen: String,
    previousFen: String?,
    boardSize: Int,
    myColor: Stone,
    isMyTurn: Boolean,
    gameStatus: String,
    onPlace: (row: Int, col: Int) -> Unit,
    lastMove: Pair<Int, Int>?,
    modifier: Modifier = Modifier,
    replaying: Boolean = false,
) {
    // Parsing is cheap and produces an immutable value, but cache against
    // the FEN so unrelated recompositions don't re-allocate the grid.
    val game = remember(fen, previousFen) {
        runCatching { GoGame(fen, previousFen) }.getOrNull()
    }
    val size = game?.size ?: boardSize
    val starPoints = STAR_POINTS[size] ?: emptyList()
    val isActive = gameStatus == "active"
    // A resignation ends the game before anything is counted, so the board had
    // no territory to show — it drew a marker on every empty point instead.
    val isScored = !replaying && gameStatus in setOf("finished", "draw", "scoring")
    val canPlay = isActive && isMyTurn && game != null
    var shown by remember { mutableStateOf<ShownStone?>(null) }
    val preview = shown?.takeIf { stone -> canPlay && stone.fen == fen }
    val place by rememberUpdatedState(onPlace)
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val colours = if (dark) DarkBoard else LightBoard
    val ring = MaterialTheme.colorScheme.primary

    // The canvas carried no semantics at all, so the board was invisible to a
    // screen reader. Web pairs role="application" with the same description.
    val description = when {
        !canPlay -> stringResource(R.string.go_board_a11y, size.toString())
        myColor == Stone.WHITE -> stringResource(R.string.go_board_a11y_turn_white, size.toString())
        else -> stringResource(R.string.go_board_a11y_turn_black, size.toString())
    }
    val previewed = preview?.let { stone ->
        val point = GoGame.coordToLabel(stone.row, stone.col, size)
        stringResource(R.string.go_board_shown, point.take(1), point.drop(1))
    }
    val textMeasurer = rememberTextMeasurer()
    // Territory is only meaningful once the game is scored, and only web showed
    // it — the engine has computed it all along with no reader.
    val territory = remember(fen, isScored) {
        if (!isScored || game == null) null else runCatching { game.territory() }.getOrNull()
    }

    BoxWithConstraints(modifier = modifier.aspectRatio(1f)) {
        val sidePx = with(androidx.compose.ui.platform.LocalDensity.current) {
            min(maxWidth.toPx(), maxHeight.toPx())
        }
        // The margin is a fraction of a cell, as on the web board, so the
        // coordinates and the outer stones keep their proportions at every size.
        val cellPx = sidePx / ((size - 1).coerceAtLeast(1) + MARGIN * 2)
        val padding = cellPx * MARGIN
        val boardPx = cellPx * (size - 1)

        // Map the tap to the nearest intersection; more than half a cell from a
        // line is ignored. canPlay implies game != null, but the smart cast
        // needs the explicit check inside the lambda.
        val tapModifier = if (canPlay) {
            Modifier.pointerInput(size, cellPx, padding, fen) {
                detectTapGestures(onTap = { tap ->
                    val col = ((tap.x - padding) / cellPx).roundToInt()
                    val row = ((tap.y - padding) / cellPx).roundToInt()
                    if (row !in 0 until size || col !in 0 until size) return@detectTapGestures
                    // Reject taps that landed too far from any intersection
                    // (e.g. on the coordinate margin); helps prevent the
                    // border tap from being interpreted as a 0,0 move.
                    val dx = tap.x - (padding + col * cellPx)
                    val dy = tap.y - (padding + row * cellPx)
                    val tolerance = cellPx * 0.5f
                    // Per-axis, not radial: roundToInt already picked the
                    // nearest intersection, and a radial test would leave the
                    // corners of every cell dead.
                    if (abs(dx) > tolerance || abs(dy) > tolerance) return@detectTapGestures
                    val point = ShownStone(row, col, fen)
                    when {
                        !game.isLegal(row, col) -> shown = null
                        shown == point -> {
                            shown = null
                            place(row, col)
                        }
                        else -> shown = point
                    }
                })
            }
        } else {
            Modifier
        }

        val shape = RoundedCornerShape(BOARD_CORNER)
        Canvas(
            modifier = Modifier
                .matchParentSize()
                .clip(shape)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                    shape = shape,
                )
                .semantics {
                    contentDescription = description
                    if (previewed != null) {
                        stateDescription = previewed
                        liveRegion = LiveRegionMode.Polite
                    }
                }
                .then(tapModifier)
        ) {
            // The board fills the whole composable rect.
            drawRect(color = colours.background)

            // Grid lines. The outermost lines get a thicker stroke than the
            // interior lines so the playing area reads as a framed box,
            // matching the web `strokeWidth={i === 0 || i === size - 1 ? 1.5 : 0.8}`.
            val outerStroke = max(1.5f, cellPx * 0.04f)
            val innerStroke = max(0.8f, cellPx * 0.02f)
            for (i in 0 until size) {
                val y = padding + i * cellPx
                val x = padding + i * cellPx
                val isOuter = i == 0 || i == size - 1
                val w = if (isOuter) outerStroke else innerStroke
                // Horizontal
                drawLine(
                    color = colours.grid,
                    start = Offset(padding, y),
                    end = Offset(padding + boardPx, y),
                    strokeWidth = w,
                )
                // Vertical
                drawLine(
                    color = colours.grid,
                    start = Offset(x, padding),
                    end = Offset(x, padding + boardPx),
                    strokeWidth = w,
                )
            }

            // Hoshi (star points). 5dp on web → ~12% of a cell scales nicely
            // across both small and large boards.
            val starRadius = max(2.dp.toPx(), cellPx * 0.12f)
            for ((r, c) in starPoints) {
                drawCircle(
                    color = colours.grid,
                    radius = starRadius,
                    center = Offset(padding + c * cellPx, padding + r * cellPx),
                )
            }

            // Stones. We pull the grid from the parsed engine instance;
            // when the FEN fails to parse we silently skip stones so the
            // board still renders rather than crashing the screen.
            if (game != null) {
                val stoneRadius = cellPx * 0.45f
                val stoneStrokeWidth = max(0.5f, cellPx * 0.02f)
                for (r in 0 until size) {
                    for (c in 0 until size) {
                        val stone = game.getStone(r, c)
                        if (stone == GoGame.EMPTY) continue
                        val cx = padding + c * cellPx
                        val cy = padding + r * cellPx
                        val (fill, ring) = if (stone == GoGame.BLACK) {
                            BlackStoneFill to BlackStoneStroke
                        } else {
                            WhiteStoneFill to WhiteStoneStroke
                        }
                        drawCircle(
                            color = fill,
                            radius = stoneRadius,
                            center = Offset(cx, cy),
                        )
                        drawCircle(
                            color = ring,
                            radius = stoneRadius,
                            center = Offset(cx, cy),
                            style = Stroke(width = stoneStrokeWidth),
                        )
                    }
                }

                // Territory overlay on a finished game: a translucent square at
                // each point the scoring counts, so the result is legible on the
                // board rather than only in the score line.
                if (territory != null) {
                    val half = cellPx * 0.16f
                    for (r in 0 until size) {
                        for (c in 0 until size) {
                            val owner = territory[r][c]
                            val fill = when (owner) {
                                Territory.BLACK -> BlackTerritory
                                Territory.WHITE -> WhiteTerritory
                                else -> null
                            } ?: continue
                            val cx = padding + c * cellPx
                            val cy = padding + r * cellPx
                            drawRect(
                                color = fill,
                                topLeft = Offset(cx - half, cy - half),
                                size = androidx.compose.ui.geometry.Size(half * 2, half * 2),
                            )
                        }
                    }
                }

                // The stone a second tap would play: fainter than a played one,
                // with a ring wider than a fingertip hides.
                if (preview != null) {
                    val centre = Offset(padding + preview.col * cellPx, padding + preview.row * cellPx)
                    drawCircle(
                        color = (if (myColor == Stone.BLACK) BlackStoneFill else WhiteStoneFill).copy(alpha = 0.6f),
                        radius = stoneRadius,
                        center = centre,
                    )
                    drawCircle(
                        color = ring,
                        radius = stoneRadius * 1.25f,
                        center = centre,
                        style = Stroke(width = cellPx * 0.1f),
                    )
                }

                // Last-move marker: a red dot reads on both stone colours (web
                // uses a ring).
                if (lastMove != null) {
                    val (lr, lc) = lastMove
                    // lastMove comes from the game's record, which names only
                    // points holding its stone; the check keeps any other
                    // caller's marker off a bare intersection too.
                    val stillThere = lr in 0 until size && lc in 0 until size &&
                        game.getStone(lr, lc) != GoGame.EMPTY
                    if (stillThere) {
                        val cx = padding + lc * cellPx
                        val cy = padding + lr * cellPx
                        drawCircle(
                            color = LastMoveMarker,
                            radius = max(2.dp.toPx(), cellPx * 0.18f),
                            center = Offset(cx, cy),
                        )
                    }
                }
            }

            // Coordinates sit centred in the margin the padding leaves, the
            // way the web board spaces them: letters above and below, numbers
            // to either side, none of them touching the grid or the edge.
            val labelStyle = TextStyle(color = colours.label, fontSize = (cellPx * 0.42f).toSp())
            val topBand = cellPx * 0.36f
            val bottomBand = sidePx - topBand
            for (i in 0 until size) {
                val letter = COLUMN_LETTERS.getOrNull(i)?.toString() ?: continue
                val number = (size - i).toString()
                val x = padding + i * cellPx
                val y = padding + i * cellPx
                val column = textMeasurer.measure(letter, labelStyle)
                val row = textMeasurer.measure(number, labelStyle)
                drawText(
                    column,
                    topLeft = Offset(
                        x - column.size.width / 2f,
                        topBand - column.size.height / 2f,
                    ),
                )
                drawText(
                    column,
                    topLeft = Offset(
                        x - column.size.width / 2f,
                        bottomBand - column.size.height / 2f,
                    ),
                )
                drawText(
                    row,
                    topLeft = Offset(
                        topBand - row.size.width / 2f,
                        y - row.size.height / 2f,
                    ),
                )
                drawText(
                    row,
                    topLeft = Offset(
                        bottomBand - row.size.width / 2f,
                        y - row.size.height / 2f,
                    ),
                )
            }
        }
    }
}

/** The margin around the grid, in cells. */
private const val MARGIN = 1.1f

/** Board corner radius, matching the chess and words boards. */
private val BOARD_CORNER = 6.dp
