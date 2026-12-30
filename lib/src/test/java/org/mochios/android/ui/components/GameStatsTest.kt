// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GameStatsTest {

    @get:Rule
    val rule = createComposeRule()

    @Before
    fun begin() = AppContext.set(RuntimeEnvironment.getApplication())

    private fun game(id: String, ended: Long, winner: String?, vararg players: Pair<String, String>, deleted: Boolean = false) =
        GameResult(
            id = id,
            players = (listOf("me" to "Me") + players).map { (player, name) -> GameResultPlayer(player, name) },
            status = "finished",
            winner = winner,
            ended = ended,
            deleted = deleted,
        )

    private val results = listOf(
        game("g1", 10, "me", "bo" to "Bo"),
        game("g2", 40, "bo", "bo" to "Robert"),
        game("g3", 30, "", "cy" to "Cy"),
        game("g4", 20, "me", "bo" to "Bo", "cy" to "Cy", deleted = true),
        game("g5", 50, null, "di" to "Di"),
    )

    @Test
    fun `totals and opponents, most games first and then the most recent`() {
        val stats = summariseGames(results, "me")
        assertEquals(GameTally(won = 2, lost = 1, drawn = 2), stats.tally)
        assertEquals(listOf("bo", "cy", "di"), stats.opponents.map { row -> row.id })
        val bo = stats.opponents.first()
        assertEquals("the newest game names them", "Robert", bo.name)
        assertEquals(GameTally(won = 2, lost = 1), bo.tally)
        assertEquals(listOf("g2", "g4", "g1"), stats.against("bo").map { row -> row.id })
    }

    @Test
    fun `an opponent opens their games, and a deleted one is no link`() {
        val opened = mutableListOf<String>()
        val source = GameResults(CoroutineScope(Dispatchers.Main), identity = { "me" }, fetch = { results })
        rule.setContent {
            GameStatsScreen(source, ColorPainter(Color.Black), onBack = {}, onOpenGame = { id -> opened += id })
        }
        rule.waitUntil(5_000) { source.state.value.stats != null }
        rule.onNodeWithText("Statistics").assertExists()
        rule.onNodeWithText("Robert").performClick()
        rule.onNodeWithText("Statistics").assertDoesNotExist()

        rule.onAllNodesWithText("Won")[0].assertHasNoClickAction()
        rule.onNodeWithText("Lost").assertHasClickAction().performClick()
        assertEquals(listOf("g2"), opened)

        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Statistics").assertExists()
    }

    @Test
    fun `a player with no finished games is told so`() {
        val source = GameResults(CoroutineScope(Dispatchers.Main), identity = { "me" }, fetch = { emptyList() })
        rule.setContent { GameStatsScreen(source, ColorPainter(Color.Black), onBack = {}, onOpenGame = {}) }
        rule.waitUntil(5_000) { source.state.value.stats != null }
        rule.onNodeWithText("No completed games").assertExists()
    }
}
