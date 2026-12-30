// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.words.ui.list

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import org.mochios.android.ui.components.DrawerActionRow
import org.mochios.android.ui.components.EmptyState
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiListDrawer
import org.mochios.android.ui.components.NotificationBell
import org.mochios.words.R
import org.mochios.words.ui.detail.WordsGameDetailScreen
import org.mochios.words.ui.components.wordsDrawerItems
import org.mochios.words.ui.router.WORDS_FEATURE
import org.mochios.android.R as MochiR

/**
 * Words shell: the drawer holds every game, the pane beside it holds the
 * selected one. A [gameId] of [LastViewedStore.ALL] — or none at all — leaves
 * the empty state in that pane. The open game is remembered, so the next
 * launch reopens it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WordsGameListScreen(
    gameId: String,
    onGameClick: (String) -> Unit,
    onGameClosed: () -> Unit,
    onNewGame: () -> Unit,
    onStatistics: () -> Unit,
    onOpenNotifications: () -> Unit,
    viewModel: WordsGameListViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val context = LocalContext.current
    val selectedGameId = gameId.takeUnless { id -> id == LastViewedStore.ALL }.orEmpty()

    LaunchedEffect(selectedGameId) {
        if (selectedGameId.isNotEmpty()) {
            LastViewedStore.set(context, WORDS_FEATURE, selectedGameId)
        }
    }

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
        items = wordsDrawerItems(
            games = uiState.games,
            myIdentity = uiState.myIdentity,
        ),
        selectedId = selectedGameId,
        onItemClick = { item ->
            drawerScope.launch { drawerState.close() }
            if (item.id != selectedGameId) onGameClick(item.id)
        },
        actions = {
            DrawerActionRow(
                title = stringResource(R.string.words_sidebar_new_game),
                icon = Icons.Outlined.Add,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onNewGame()
                },
            )
            DrawerActionRow(
                title = stringResource(MochiR.string.game_stats_title),
                icon = Icons.Outlined.BarChart,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onStatistics()
                },
            )
        },
        emptyState = {
            Text(
                text = stringResource(R.string.words_sidebar_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
        },
    ) {
        if (selectedGameId.isNotEmpty()) {
            WordsGameDetailScreen(
                onBack = onGameClosed,
                onOpenGame = onGameClick,
                onOpenNotifications = onOpenNotifications,
                onOpenDrawer = { drawerScope.launch { drawerState.open() } },
            )
        } else {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.words_list_title)) },
                        navigationIcon = {
                            MochiIconButton(
                                onClick = { drawerScope.launch { drawerState.open() } },
                            ) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = stringResource(R.string.words_list_menu),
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
                    onRetry = viewModel::load,
                    onNewGame = onNewGame,
                    modifier = Modifier.fillMaxSize().padding(padding),
                )
            }
        }
    }
}

/**
 * The pane beside the drawer while no game is open, pulled down to read the
 * games again as chess and go do. The pull needs scrollable content to reach
 * it, so the pane is a one-item list filling the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GamesPane(
    uiState: WordsGameListUiState,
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
                        uiState.isLoading && uiState.games.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }
                        }
                        uiState.error != null && uiState.games.isEmpty() -> {
                            ErrorState(error = uiState.error, onRetry = onRetry)
                        }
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

/**
 * The pane beside the drawer while no game is open: an invitation to pick one
 * once there are games to pick, and the first-run prompt before that. Both
 * offer the new-game action.
 */
@Composable
private fun GamesEmptyPane(hasGames: Boolean, onNewGame: () -> Unit) {
    EmptyState(
        icon = painterResource(R.mipmap.ic_words_foreground),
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
                Text(stringResource(R.string.words_sidebar_new_game))
            }
        },
    )
}
