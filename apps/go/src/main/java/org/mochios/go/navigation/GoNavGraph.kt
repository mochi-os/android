// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.navigation

import androidx.compose.ui.res.painterResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import org.mochios.android.ui.components.GameStatsScreen
import org.mochios.android.util.leaveRouter
import org.mochios.go.R
import org.mochios.go.ui.list.GoGameListScreen
import org.mochios.go.ui.newgame.NewGoGameScreen
import org.mochios.go.ui.router.GoRouter
import org.mochios.go.ui.stats.GoStatsViewModel

object GoApp {
    /** Launcher entry point — resolves the last-viewed game and steps aside. */
    const val HOME = "go"
    const val GAME = "go/{gameId}"

    /** Start-a-new-game screen (opponent, board size, komi). */
    const val NEW_GAME = "go/new"

    /** The user's finished games: totals, and each opponent's. */
    const val STATS = "go/stats"

    fun gameDetail(gameId: String): String = "go/$gameId"
}

/**
 * Wire the Go screens into the parent graph; [onOpenLink] opens another app's
 * page, here People's add-friend screen from the new-game form.
 */
fun NavGraphBuilder.goNavGraph(
    navController: NavController,
    onOpenNotifications: () -> Unit,
    onOpenLink: (String) -> Unit = {},
) {
    composable(GoApp.HOME) { entry ->
        GoRouter(onResolve = { gameId ->
            navController.leaveRouter(entry, GoApp.gameDetail(gameId))
        })
    }

    composable(GoApp.NEW_GAME) {
        NewGoGameScreen(
            onBack = { navController.popBackStack() },
            // Drop the new-game screen and open the game just started, so Back
            // from the board returns to the list rather than the form.
            onCreated = { gameId ->
                navController.navigate(GoApp.gameDetail(gameId)) {
                    popUpTo(GoApp.NEW_GAME) { inclusive = true }
                }
            },
            onAddFriends = { onOpenLink("people?action=add") },
        )
    }

    composable(GoApp.STATS) {
        val viewModel: GoStatsViewModel = hiltViewModel()
        GameStatsScreen(
            results = viewModel.results,
            icon = painterResource(R.mipmap.ic_go_foreground),
            onBack = { navController.popBackStack() },
            onOpenGame = { gameId -> navController.navigate(GoApp.gameDetail(gameId)) },
        )
    }

    composable(
        route = GoApp.GAME,
        arguments = listOf(navArgument("gameId") { type = NavType.StringType }),
    ) { backStackEntry ->
        GoGameListScreen(
            navController = navController,
            gameId = backStackEntry.arguments?.getString("gameId").orEmpty(),
            onOpenNotifications = onOpenNotifications,
        )
    }
}
