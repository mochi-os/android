// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.words.navigation

import androidx.compose.ui.res.painterResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import androidx.navigation.navDeepLink
import org.mochios.android.ui.components.GameStatsScreen
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.util.leaveRouter
import org.mochios.android.util.navigateFromDrawer
import org.mochios.words.R
import org.mochios.words.ui.list.WordsGameListScreen
import org.mochios.words.ui.newgame.NewWordsGameScreen
import org.mochios.words.ui.router.WordsRouter
import org.mochios.words.ui.stats.WordsStatsViewModel

object WordsApp {
    /** Launcher entry point — resolves the last-viewed game and steps aside. */
    const val HOME = "words"
    const val GAME = "words/{gameId}"

    /** Start-a-new-game screen (opponent picker + language). */
    const val NEW_GAME = "words/new"

    /** The user's finished games: totals, and each opponent's. */
    const val STATS = "words/stats"

    fun gameDetail(gameId: String) = "words/$gameId"
}

fun NavGraphBuilder.wordsNavGraph(
    navController: NavController,
    onOpenNotifications: () -> Unit,
    onOpenLink: (String) -> Unit = {},
) {
    composable(WordsApp.HOME) { entry ->
        WordsRouter(onResolve = { gameId ->
            navController.leaveRouter(entry, WordsApp.gameDetail(gameId))
        })
    }

    composable(WordsApp.NEW_GAME) {
        NewWordsGameScreen(
            onBack = { navController.popBackStack() },
            // Drop the new-game screen and open the game just started, so Back
            // from the board returns to the list rather than the picker.
            onCreated = { gameId ->
                navController.navigate(WordsApp.gameDetail(gameId)) {
                    popUpTo(WordsApp.NEW_GAME) { inclusive = true }
                }
            },
            onAddFriends = { onOpenLink("people?action=add") },
        )
    }

    composable(
        route = WordsApp.STATS,
        // Its own link, which would otherwise open as a game's.
        deepLinks = listOf(navDeepLink { uriPattern = "https://{host}/words/stats" }),
    ) {
        val viewModel: WordsStatsViewModel = hiltViewModel()
        GameStatsScreen(
            results = viewModel.results,
            icon = painterResource(R.mipmap.ic_words_foreground),
            onBack = { navController.popBackStack() },
            onOpenGame = { gameId -> navController.navigate(WordsApp.gameDetail(gameId)) },
        )
    }

    composable(
        route = WordsApp.GAME,
        arguments = listOf(navArgument("gameId") {
            type = NavType.StringType
            defaultValue = ""
            nullable = false
        }),
        deepLinks = listOf(
            navDeepLink { uriPattern = "https://{host}/words/{gameId}" },
        ),
    ) { backStackEntry ->
        WordsGameListScreen(
            gameId = backStackEntry.arguments?.getString("gameId").orEmpty(),
            onGameClick = { gameId ->
                navController.navigateFromDrawer(WordsApp.gameDetail(gameId))
            },
            onGameClosed = {
                navController.navigate(WordsApp.gameDetail(LastViewedStore.ALL)) {
                    popUpTo(WordsApp.GAME) { inclusive = true }
                }
            },
            onNewGame = { navController.navigate(WordsApp.NEW_GAME) },
            onStatistics = { navController.navigate(WordsApp.STATS) },
            onOpenNotifications = onOpenNotifications,
        )
    }
}
