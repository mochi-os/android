// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplayTest {

    private fun fen(record: String): String {
        var game = GoGame(9)
        for (point in Regex("""\[(?:(\d+),(\d+)|pass)]""").findAll(record)) {
            game = if (point.groupValues[1].isEmpty()) {
                game.pass()
            } else {
                game.place(point.groupValues[1].toInt(), point.groupValues[2].toInt())
            }
        }
        return game.board
    }

    @Test
    fun `every position from the empty board, with its last move and captures`() {
        // White's stone in the corner is taken by Black's second.
        val record = "B[0,1];W[0,0];B[1,0];W[pass]"
        val positions = replayPositions(9, record, fen(record))
        assertEquals(5, positions.size)
        assertEquals(GoGame(9).board, positions.first().fen)
        assertEquals(listOf(null, 0 to 1, 0 to 0, 1 to 0, null), positions.map { position -> position.move })
        assertEquals(listOf(0, 0, 0, 1, 1), positions.map { position -> position.capturesBlack })
    }

    @Test
    fun `a record that is not this game's gives no replay`() {
        val whole = "B[0,1];W[0,0]"
        val stored = fen(whole)
        for (record in listOf("", "W[0,1];B[0,0]", "B[0,1];W[0,1]", "B[0,1];W[9,0]", "B[0,1];W[?]", "B[0,1]", "B[0,1];W[5,5]")) {
            assertEquals(record, emptyList<Position>(), replayPositions(9, record, stored))
        }
        assertEquals("a size the game is not played on", emptyList<Position>(), replayPositions(10, whole, stored))
        assertEquals(3, replayPositions(9, whole, stored).size)
    }

    @Test
    fun `moves are listed by their points, a pass as none`() {
        assertEquals(listOf("A9", "J1", null), movePoints("B[0,0];W[8,8];B[pass]", 9))
        assertEquals("what names no point is left out", listOf("A9"), movePoints("B[0,0];W[9,9];junk", 9))
        assertEquals(emptyList<String?>(), movePoints("", 9))
    }
}
