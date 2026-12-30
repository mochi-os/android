// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoreTest {

    private val lines = listOf("e4", "e5", "Nf3", "Nc6", "Bb5")

    private fun played(moves: List<String>): Record = Record.of(moves)!!

    /** What older web clients stored: the last [kept] moves, from the position they were made in. */
    private fun cut(kept: Int): Pair<String, String> {
        val record = Record.resume(played(lines.dropLast(kept)).fen, "")!!
        for (move in played(lines).moves.takeLast(kept)) record.play(move.from, move.to)
        return record.fen to record.pgn
    }

    @Test
    fun `a whole record needs nothing from the chat, though the chat is a move behind`() {
        val record = played(lines)
        assertEquals(lines, gameScore(record.fen, record.pgn, emptyList()).moves)
        assertEquals(lines, gameScore(record.fen, record.pgn, lines.dropLast(1)).moves)
    }

    @Test
    fun `a record cut short is made whole from the chat`() {
        for (kept in listOf(1, 3)) {
            val (fen, pgn) = cut(kept)
            assertEquals(kept, gameScore(fen, pgn, emptyList()).moves.size)
            val score = gameScore(fen, pgn, lines)
            assertEquals(lines, score.moves)
            assertTrue(score.replayable)
            assertEquals(START, score.positions.first().fen)
            assertEquals(lines.size + 1, score.positions.size)
            assertEquals(fen, score.positions.last().fen)
        }
        assertEquals(lines, gameScore(played(lines).fen, "", lines).moves)
    }

    @Test
    fun `lines that do not reach the position are listed without a replay`() {
        val (fen, pgn) = cut(1)
        for (wrong in listOf(listOf("e4", "?", "Nf3", "Nc6", "Bb5"), lines.dropLast(1))) {
            val score = gameScore(fen, pgn, wrong)
            assertEquals(wrong, score.moves)
            assertFalse(score.replayable)
            assertEquals(emptyList<Position>(), score.positions)
            assertEquals("the last move is still the record's", "f1" to "b5", score.last)
        }
    }

    @Test
    fun `a position that does not load has only the chat's moves`() {
        assertEquals(emptyList<String>(), gameScore("", "", emptyList()).moves)
        val score = gameScore("not a position", "", lines)
        assertEquals(lines, score.moves)
        assertEquals(emptyList<Position>(), score.positions)
    }

    @Test
    fun `a move played now is added to a score its record does not hold whole`() {
        val (fen, pgn) = cut(1)
        val record = Record.resume(fen, pgn)!!
        val score = gameScore(fen, pgn, lines).after(record.play("a7", "a6")!!)
        assertEquals(lines + "a6", score.moves)
        assertEquals("a7" to "a6", score.last)
    }

    @Test
    fun `the lead is in pawns, White's positive`() {
        assertEquals(0, materialLead(START))
        assertEquals(9, materialLead("rnb1kbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"))
        assertEquals(-5, materialLead("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/1NBQKBNR w Kkq - 0 1"))
        assertEquals(0, materialLead("not a position"))
    }
}
