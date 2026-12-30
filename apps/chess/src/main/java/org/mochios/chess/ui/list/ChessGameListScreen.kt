// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.ui.list

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import org.mochios.android.api.userMessage
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.DrawerActionRow
import org.mochios.android.ui.components.EmptyState
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiListDrawer
import org.mochios.android.ui.components.NotificationBell
import org.mochios.android.util.navigateFromDrawer
import org.mochios.chess.R
import org.mochios.chess.navigation.ChessApp
import org.mochios.chess.ui.detail.ChessGameDetailScreen
import org.mochios.chess.ui.components.chessDrawerItems
import org.mochios.chess.ui.router.CHESS_FEATURE
import org.mochios.android.R as MochiR

/**
 * Chess shell: the drawer holds every game, the pane beside it holds the
 * selected one. A [gameId] of [LastViewedStore.ALL] — or none at all — leaves
 * the empty state in that pane. The open game is remembered, so the next
 * launch reopens it. Reloads on foreground so a game started on
 * [ChessApp.NEW_GAME] appears in the drawer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChessGameListScreen(
    navController: NavController,
    gameId: String,
    onOpenNotifications: () -> Unit,
    viewModel: ChessGameListViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val context = LocalContext.current
    val selectedGameId = gameId.takeUnless { id -> id == LastViewedStore.ALL }.orEmpty()
    val openSidebarLabel = stringResource(R.string.chess_open_sidebar)

    LaunchedEffect(selectedGameId) {
        if (selectedGameId.isNotEmpty()) {
            LastViewedStore.set(context, CHESS_FEATURE, selectedGameId)
        }
    }

    // Reload when the screen returns to the foreground, most importantly after
    // starting a game on the new-game screen.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onScreenResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // A move made or received since the last read changes which games wait.
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) viewModel.refresh()
    }

    MochiListDrawer(
        drawerState = drawerState,
        items = chessDrawerItems(
            activeGames = uiState.activeSidebar,
            completedGames = uiState.completedSidebar,
        ),
        selectedId = selectedGameId,
        onItemClick = { item ->
            drawerScope.launch { drawerState.close() }
            if (item.id != selectedGameId) {
                navController.navigateFromDrawer(ChessApp.gameDetail(item.id))
            }
        },
        emptyState = {
            Text(
                text = stringResource(R.string.chess_empty_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
        },
        actions = {
            DrawerActionRow(
                title = stringResource(R.string.chess_sidebar_new_game),
                icon = Icons.Outlined.Add,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    navController.navigate(ChessApp.NEW_GAME)
                },
            )
            DrawerActionRow(
                title = stringResource(MochiR.string.game_stats_title),
                icon = Icons.Outlined.BarChart,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    navController.navigate(ChessApp.STATS)
                },
            )
        },
    ) {
        if (selectedGameId.isNotEmpty()) {
            ChessGameDetailScreen(
                navController = navController,
                onOpenDrawer = { drawerScope.launch { drawerState.open() } },
                onOpenNotifications = onOpenNotifications,
            )
        } else {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.chess_app_title)) },
                        navigationIcon = {
                            MochiIconButton(
                                onClick = { drawerScope.launch { drawerState.open() } },
                            ) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = openSidebarLabel,
                                )
                            }
                        },
                        actions = {
                            NotificationBell(onClick = onOpenNotifications)
                        },
                    )
                },
            ) { padding ->
                GamesPane(
                    uiState = uiState,
                    onRefresh = { viewModel.refresh() },
                    onRetry = { viewModel.load() },
                    onNewGame = { navController.navigate(ChessApp.NEW_GAME) },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                )
            }
        }
    }
}

/**
 * The pane beside the drawer while no game is open, pulled down to read the
 * games again. The pull needs scrollable content to reach it, so the pane is
 * a one-item list filling the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GamesPane(
    uiState: ChessGameListUiState,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onNewGame: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PullToRefreshBox(
        isRefreshing = uiState.isRefreshing,
        onRefresh = onRefresh,
        modifier = modifier,
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                Box(modifier = Modifier.fillParentMaxSize()) {
                    when {
                        uiState.isLoading && uiState.games.isEmpty() -> LoadingState()
                        uiState.error != null && uiState.games.isEmpty() -> ErrorState(
                            message = uiState.error.userMessage(),
                            onRetry = onRetry,
                        )
                        else -> GamesEmptyPane(
                            hasGames = uiState.games.isNotEmpty(),
                            onNewGame = onNewGame,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadingState() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}


/**
 * The pane beside the drawer while no game is open: an invitation to pick one
 * once there are games to pick, and the first-run prompt before that. Both
 * offer the new-game action.
 */
@Composable
private fun GamesEmptyPane(hasGames: Boolean, onNewGame: () -> Unit) {
    EmptyState(
        icon = painterResource(R.mipmap.ic_chess_foreground),
        title = if (hasGames) {
            stringResource(MochiR.string.game_select_title)
        } else {
            stringResource(MochiR.string.game_empty_title)
        },
        subtitle = if (hasGames) stringResource(MochiR.string.game_select_subtitle) else null,
        modifier = Modifier.padding(32.dp),
        action = {
            MochiButton(onClick = onNewGame) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.size(8.dp))
                Text(stringResource(R.string.chess_sidebar_new_game))
            }
        },
    )
}
