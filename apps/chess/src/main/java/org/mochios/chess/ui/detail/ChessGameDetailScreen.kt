// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.ui.detail

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Handshake
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import kotlinx.coroutines.flow.collect
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.push.VisibleEntityEffect
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.GameAction
import org.mochios.android.ui.components.GameActions
import org.mochios.android.ui.components.GameBoardFrame
import org.mochios.android.ui.components.GameChatColumn
import org.mochios.android.ui.components.GameChatMessage
import org.mochios.android.ui.components.GameChatState
import org.mochios.android.ui.components.GameMoveList
import org.mochios.android.ui.components.GameMoveStamp
import org.mochios.android.ui.components.GamePlayerBar
import org.mochios.android.ui.components.GameProgress
import org.mochios.android.ui.components.GameReplay
import org.mochios.android.ui.components.GameReplayControls
import org.mochios.android.ui.components.GameStatusBar
import org.mochios.android.ui.components.GameTimes
import org.mochios.android.ui.components.GameTopBarTitle
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiBottomSheet
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiSheetHeader
import org.mochios.android.ui.components.MissingGame
import org.mochios.android.ui.components.NotificationBell
import org.mochios.android.ui.components.rememberReopened
import org.mochios.android.ui.components.StoneColor
import org.mochios.android.ui.components.endedBetweenMoves
import org.mochios.android.ui.components.gameTimes
import org.mochios.android.ui.components.rememberGameReplay
import org.mochios.android.websocket.StreamWsEvent
import org.mochios.android.websocket.StreamWsStatus
import org.mochios.android.websocket.rememberStreamWebSocket
import org.mochios.chess.R
import org.mochios.chess.model.Game
import org.mochios.chess.model.GameMessage
import org.mochios.chess.model.playerAvatarUrl
import org.mochios.chess.navigation.ChessApp
import org.mochios.chess.ui.detail.board.CapturedPiecesStrip
import org.mochios.chess.ui.detail.board.ChessBoard
import org.mochios.chess.ui.detail.board.capturedPieces
import org.mochios.chess.ui.router.CHESS_FEATURE
import org.mochios.android.R as MochiR
import org.mochios.chess.engine.Position
import org.mochios.chess.engine.materialLead

/**
 * Game detail for `chess/{gameId}`: two-pane (board and chat) from 600 dp, chat
 * in a bottom sheet below that. WebSocket events trigger a full refresh.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChessGameDetailScreen(
    navController: NavController,
    onOpenDrawer: () -> Unit,
    onOpenNotifications: () -> Unit,
    viewModel: ChessGameViewModel = hiltViewModel(),
) {

    val state by viewModel.uiState.collectAsState()
    val chat by viewModel.chat.state.collectAsState()
    val context = LocalContext.current
    val reopened = rememberReopened(CHESS_FEATURE, viewModel.gameId)
    // One draft for the side panel and the phone's sheet, kept across both.
    val draft = rememberSaveable { mutableStateOf("") }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var showResignDialog by rememberSaveable { mutableStateOf(false) }
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var showMobileChat by rememberSaveable { mutableStateOf(false) }
    val mobileChatSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // Frames that land while the app is backgrounded are gone by the time it
    // comes back — the socket reconnects but replays nothing — so refetch on
    // resume rather than leaving the board on the position it had.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onScreenResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // ---- WebSocket ----

    val wsKey = state.game?.key?.takeIf { it.isNotBlank() }
    val controller = rememberStreamWebSocket(wsKey, app = "chess")

    // The board's stream is what makes dropping the tray row honest, and it
    // subscribes with the game record's key, not the id in the link.
    VisibleEntityEffect(
        "chess",
        viewModel.gameId,
        socketKey = wsKey.orEmpty(),
        marksRead = true,
    )
    LaunchedEffect(controller) {
        if (controller != null) {
            controller.events.collect { _: StreamWsEvent ->
                // Trade per-event surgery for a single refresh: chess
                // events arrive at human pace (~1/min in an active game)
                // so the round-trip overhead is negligible and we always
                // converge on the server's view.
                viewModel.onWebsocketEvent()
            }
        }
    }

    // ---- Side-effect events from the ViewModel ----

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ChessGameEvent.Toast -> snackbarHostState.showSnackbar(event.message)
                is ChessGameEvent.OpenGame -> {
                    // Pop the current game and push the new one — same
                    // shape as the web's `navigate({to: '/$gameId'})`. The
                    // router pops HOME on the way in, so popping to it here
                    // matched nothing and left the finished game underneath.
                    navController.navigate(ChessApp.gameDetail(event.gameId)) {
                        popUpTo(ChessApp.GAME) { inclusive = true }
                        launchSingleTop = true
                    }
                }
                is ChessGameEvent.NavigateUp -> {
                    LastViewedStore.clear(context, CHESS_FEATURE)
                    navController.navigate(ChessApp.gameDetail(LastViewedStore.ALL)) {
                        popUpTo(ChessApp.GAME) { inclusive = true }
                    }
                }
            }
        }
    }

    val game = state.game
    val myIdentity = state.identity
    val myColor = if (game?.white == myIdentity) 'w' else 'b'
    // Derive turn / check from the FEN every render — chesslib is cheap
    // and the FEN is the single source of truth.
    val turnState = remember(game?.fen, myIdentity, game?.white) {
        try {
            val board = Board()
            board.loadFromFen(game?.fen.orEmpty())
            val mySide = if (myColor == 'w') Side.WHITE else Side.BLACK
            (board.sideToMove == mySide) to board.isKingAttacked
        } catch (_: Exception) {
            false to false
        }
    }
    val isMyTurn = turnState.first
    val opponentName = game?.opponentName(myIdentity).orEmpty()
    val opponentId = game?.opponentId(myIdentity).orEmpty()
    val live = game?.status == "active"
    // An ended game can be stepped through; a live one shows its position.
    val positions = if (game == null || live) emptyList() else state.score.positions
    val replay = rememberGameReplay(positions.size)
    val shown = if (replay.atEnd) null else positions.getOrNull(replay.index)
    val times = remember(chat.messages, chat.complete, game, isMyTurn) {
        if (game == null || !chat.complete) {
            null
        } else {
            gameTimes(
                moves = chat.messages
                    .filter { message -> message.type == "move" }
                    .map { message -> GameMoveStamp(message.member, message.created) },
                start = game.created,
                toMove = if (isMyTurn) myIdentity else opponentId,
                live = live,
                ended = endedBetweenMoves(
                    status = game.status,
                    updated = game.updated,
                    agreed = chat.messages.any { message ->
                        message.type == "system" && message.event == "draw_accept"
                    },
                ),
            )
        }
    }
    // The moves have their own list, so the chat leaves them out.
    val talk = remember(chat) { chat.only { message -> message.type != "move" } }
    val moveList: @Composable () -> Unit = {
        GameMoveList(
            moves = state.score.moves,
            current = if (positions.isEmpty()) state.score.moves.size else replay.index,
            onSelect = if (positions.isEmpty()) null else { move ->
                replay.show(move)
                showMobileChat = false
            },
        )
    }
    // The server does not reliably record a winner on a resignation, and the
    // status would then tell whoever did not resign that they had. The system
    // row names the player who did, so it decides when it is loaded.
    val resignedBy = chat.messages.lastOrNull { message ->
        message.type == "system" && message.event == "resign"
    }?.member
    val statusText = if (game != null) {
        chessStatusText(game, myIdentity, isMyTurn, turnState.second, resignedBy)
    } else {
        ""
    }
    // The board pane keeps its own BoxWithConstraints for layout; the top bar
    // needs the same answer a composition earlier, so it asks the window.
    val twoPane = LocalConfiguration.current.screenWidthDp >= 600

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    if (game != null) {
                        GameTopBarTitle(title = opponentName)
                    } else {
                        Text(stringResource(R.string.chess_app_title))
                    }
                },
                navigationIcon = {
                    MochiIconButton(onClick = onOpenDrawer) {
                        Icon(
                            imageVector = Icons.Default.Menu,
                            contentDescription = stringResource(R.string.chess_open_sidebar),
                        )
                    }
                },
                actions = {
                    NotificationBell(onClick = onOpenNotifications)
                    if (game != null) {
                        if (!twoPane) {
                            MochiIconButton(onClick = { showMobileChat = true }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Message,
                                    contentDescription = stringResource(R.string.chess_open_chat),
                                )
                            }
                        }
                        if (live) {
                            GameActionsMenu(
                                game = game,
                                drawOffering = state.isDrawOffering,
                                resigning = state.isResigning,
                                onOfferDraw = viewModel::offerDraw,
                                onResign = { showResignDialog = true },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                // The tablet layout's chat bar takes the navigation-bar inset
                // itself; consume the Scaffold's so it is not counted twice.
                .consumeWindowInsets(padding)
                .padding(padding),
        ) {
            when {
                state.isLoading && game == null -> LoadingState()
                state.error is MochiError.NotFoundError && game == null -> MissingGame(
                    feature = CHESS_FEATURE,
                    id = viewModel.gameId,
                    reopened = reopened,
                    onEmpty = {
                        navController.navigate(ChessApp.gameDetail(LastViewedStore.ALL)) {
                            popUpTo(ChessApp.GAME) { inclusive = true }
                        }
                    },
                )
                state.error != null && game == null -> ErrorState(
                    message = state.error?.userMessage()
                        ?: stringResource(MochiR.string.error_unexpected),
                    onRetry = { viewModel.load() },
                )
                game == null -> EmptyState()
                else -> {
                    GameContent(
                        chat = talk,
                        draft = draft,
                        myIdentity = myIdentity,
                        moveList = moveList,
                        onSendChat = viewModel::sendChat,
                        onLoadMoreChat = viewModel::loadMoreOlder,
                        onRetryChat = viewModel.chat::load,
                        wsStatus = controller?.status?.collectAsState(initial = StreamWsStatus.CONNECTING)?.value,
                    ) {
                        BoardPane(
                            state = state,
                            game = game,
                            myColor = myColor,
                            isMyTurn = isMyTurn,
                            statusText = statusText,
                            times = times,
                            shown = shown,
                            replay = replay,
                            onMove = viewModel::submitMove,
                            onAcceptDraw = viewModel::acceptDraw,
                            onDeclineDraw = viewModel::declineDraw,
                            onRematch = viewModel::rematch,
                            onDelete = { showDeleteDialog = true },
                        )
                    }
                }
            }
        }
    }

    // ---- Dialogs ----

    if (showResignDialog) {
        val opponentName = state.game?.opponentName(state.identity).orEmpty()
        MochiAlertDialog(
            onDismissRequest = { showResignDialog = false },
            title = stringResource(R.string.chess_resign_title),
            text = stringResource(R.string.chess_resign_message, opponentName),
            confirmText = stringResource(R.string.chess_resign_confirm),
            onConfirm = {
                showResignDialog = false
                viewModel.resign()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    if (showDeleteDialog) {
        MochiAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = stringResource(R.string.chess_delete_title),
            text = stringResource(R.string.chess_delete_message),
            confirmText = stringResource(R.string.chess_delete_confirm),
            onConfirm = {
                showDeleteDialog = false
                viewModel.deleteGame()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    if (showMobileChat) {
        MochiBottomSheet(
            sheetState = mobileChatSheetState,
            onDismissRequest = { showMobileChat = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.85f)) {
                MochiSheetHeader(
                    title = stringResource(R.string.chess_chat_title),
                )
                moveList()
                GameChatColumn(
                    chat = talk,
                    message = GameMessage::toChatMessage,
                    currentUserIdentity = state.identity,
                    onLoadMore = viewModel::loadMoreOlder,
                    onRetry = viewModel.chat::load,
                    onSend = viewModel::sendChat,
                    modifier = Modifier.weight(1f),
                    draft = draft,
                )
            }
        }
    }
}

// ---------- Layout ----------

/** The [board] pane, with the moves and the chat beside it where there is room. */
@Composable
private fun GameContent(
    chat: GameChatState<GameMessage>,
    draft: MutableState<String>,
    myIdentity: String,
    moveList: @Composable () -> Unit,
    onSendChat: (String, (Boolean) -> Unit) -> Unit,
    onLoadMoreChat: () -> Unit,
    onRetryChat: () -> Unit,
    wsStatus: StreamWsStatus?,
    board: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // Phone: board only; moves and chat live behind the top bar's chat icon.
        if (maxWidth < 600.dp) {
            board()
            return@BoxWithConstraints
        }
        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                board()
            }
            Column(
                modifier = Modifier
                    .width(320.dp)
                    .fillMaxHeight()
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                    ),
            ) {
                moveList()
                ChatHeader(wsStatus = wsStatus)
                GameChatColumn(
                    chat = chat,
                    message = GameMessage::toChatMessage,
                    currentUserIdentity = myIdentity,
                    onLoadMore = onLoadMoreChat,
                    onRetry = onRetryChat,
                    onSend = onSendChat,
                    modifier = Modifier.weight(1f),
                    draft = draft,
                    composerWindowInsets = ComposeBarDefaults.WindowInsets,
                )
            }
        }
    }
}

/** The state of play, the board between its players and the game's actions; [shown] is a replayed position. */
@Composable
private fun BoardPane(
    state: ChessGameUiState,
    game: Game,
    myColor: Char,
    isMyTurn: Boolean,
    statusText: String,
    times: GameTimes?,
    shown: Position?,
    replay: GameReplay,
    onMove: (String, String, String?) -> Unit,
    onAcceptDraw: () -> Unit,
    onDeclineDraw: () -> Unit,
    onRematch: () -> Unit,
    onDelete: () -> Unit,
) {
    val myIdentity = state.identity
    val opponentName = game.opponentName(myIdentity)
    val live = game.status == "active"
    val fen = shown?.fen ?: game.fen
    val score = state.score
    val captured = remember(score, shown, replay.index) {
        capturedPieces(score.start, if (shown == null) score.played else score.played.take(replay.index))
    }
    val lead = remember(fen) { materialLead(fen) }

    @Composable
    fun row(player: String, name: String, initials: String, colour: Char) {
        val pieces = if (colour == 'w') captured.first else captured.second
        GamePlayerBar(
            player = player,
            name = name,
            initials = initials,
            colour = if (colour == 'w') StoneColor.WHITE else StoneColor.BLACK,
            label = stringResource(if (colour == 'w') R.string.chess_side_white else R.string.chess_side_black),
            avatarUrl = playerAvatarUrl(game.id, player),
            lead = if (colour == 'w') lead else -lead,
            times = times,
            captures = if (pieces.isEmpty()) null else {
                { CapturedPiecesStrip(capturedByColor = colour, pieces = pieces) }
            },
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        GameStatusBar(
            status = statusText,
            myTurn = if (live) isMyTurn else null,
            drawOffered = live && game.drawOffer == myIdentity,
        ) {
            GameProgress(moves = score.moves.size, start = game.created, end = if (live) null else game.updated)
        }

        // A game that ended some other way keeps its offer, which nobody can
        // then take: Accept comes back "Game is not active".
        if (live && !game.drawOffer.isNullOrEmpty() && game.drawOffer != myIdentity) {
            DrawBanner(
                opponentName = opponentName,
                onAccept = onAcceptDraw,
                onDecline = onDeclineDraw,
                acceptInFlight = state.isDrawAccepting,
                declineInFlight = state.isDrawDeclining,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
            )
        }

        GameBoardFrame(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
            opponent = {
                row(game.opponentId(myIdentity), opponentName, opponentName, if (myColor == 'w') 'b' else 'w')
            },
            viewer = {
                row(myIdentity, stringResource(MochiR.string.game_you), game.ownName(myIdentity), myColor)
            },
            below = {
                if (!live) {
                    GameActions(
                        listOf(
                            GameAction(
                                label = stringResource(R.string.chess_rematch),
                                icon = Icons.Outlined.Refresh,
                                enabled = !state.isRematching,
                                onClick = onRematch,
                            ),
                            GameAction(
                                label = stringResource(R.string.chess_delete_game),
                                icon = Icons.Outlined.Delete,
                                enabled = !state.isDeleting,
                                onClick = onDelete,
                            ),
                        ),
                    )
                }
                GameReplayControls(replay)
            },
        ) {
            ChessBoard(
                fen = fen,
                myColor = myColor,
                isMyTurn = isMyTurn,
                gameStatus = game.status,
                onMove = onMove,
                lastMove = if (shown == null) score.last else shown.move?.let { move -> move.from to move.to },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ---------- Header pieces ----------

/** What a live game's players can do beside moving. */
@Composable
private fun GameActionsMenu(
    game: Game,
    drawOffering: Boolean,
    resigning: Boolean,
    onOfferDraw: () -> Unit,
    onResign: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        MochiIconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.Filled.MoreHoriz,
                contentDescription = stringResource(R.string.chess_open_actions),
                modifier = Modifier.size(20.dp),
            )
        }
        MochiDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            if (game.canOfferDraw) {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.chess_offer_draw)) },
                    onClick = {
                        expanded = false
                        onOfferDraw()
                    },
                    leadingIcon = { Icon(Icons.Outlined.Handshake, contentDescription = null) },
                    enabled = !drawOffering,
                )
            }
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.chess_resign)) },
                onClick = {
                    expanded = false
                    onResign()
                },
                leadingIcon = { Icon(Icons.Outlined.Flag, contentDescription = null) },
                enabled = !resigning,
            )
        }
    }
}

/** The opponent's offer of a draw, with its two answers. */
@Composable
private fun DrawBanner(
    opponentName: String,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    acceptInFlight: Boolean,
    declineInFlight: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.chess_draw_offered, opponentName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            MochiOutlinedButton(
                onClick = onDecline,
                enabled = !declineInFlight,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(stringResource(R.string.chess_draw_decline))
            }
            Spacer(modifier = Modifier.width(6.dp))
            MochiButton(
                onClick = onAccept,
                enabled = !acceptInFlight,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.chess_draw_accept))
            }
        }
    }
}

// ---------- Chat ----------

@Composable
private fun ChatHeader(wsStatus: StreamWsStatus?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.chess_chat_title),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.weight(1f),
        )
        if (wsStatus != null && wsStatus != StreamWsStatus.CONNECTED) {
            Text(
                text = when (wsStatus) {
                    StreamWsStatus.CONNECTING -> stringResource(R.string.chess_ws_connecting)
                    StreamWsStatus.CONNECTED -> ""
                    StreamWsStatus.DISCONNECTED -> stringResource(R.string.chess_ws_disconnected)
                    StreamWsStatus.RECONNECTING -> stringResource(R.string.chess_ws_reconnecting)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    HorizontalDivider()
}

// ---------- Status text ----------

/**
 * Status line; mirrors the web's `useChessStatusText`.
 */
@Composable
private fun chessStatusText(
    game: Game,
    myIdentity: String,
    isMyTurn: Boolean,
    isCheck: Boolean,
    resignedBy: String?,
): String {
    val opponentName = game.opponentName(myIdentity)
    return when (game.status) {
        "checkmate" -> if (game.winner == myIdentity) {
            stringResource(R.string.chess_status_checkmate_you_win)
        } else {
            stringResource(R.string.chess_status_checkmate_opponent_wins, opponentName)
        }
        "stalemate" -> stringResource(R.string.chess_status_stalemate)
        "draw" -> stringResource(R.string.chess_status_draw)
        "resigned" -> when {
            resignedBy == myIdentity ->
                stringResource(R.string.chess_status_resigned_you, opponentName)
            !resignedBy.isNullOrBlank() ->
                stringResource(R.string.chess_status_resigned_opponent, opponentName)
            game.winner == myIdentity ->
                stringResource(R.string.chess_status_resigned_opponent, opponentName)
            else -> stringResource(R.string.chess_status_resigned_you, opponentName)
        }
        else -> {
            if (isCheck) {
                if (isMyTurn) stringResource(R.string.chess_status_check_your_move)
                else stringResource(R.string.chess_status_check_opponent_move, opponentName)
            } else {
                if (isMyTurn) stringResource(R.string.chess_status_your_move)
                else stringResource(R.string.chess_status_opponent_move, opponentName)
            }
        }
    }
}

// ---------- Loading / error / empty ----------

@Composable
private fun LoadingState() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}


@Composable
private fun EmptyState() {
    // Should never happen — the loading branch above keeps the screen busy
    // until the first `view` response arrives. Render something neutral so
    // a malformed gameId path at least doesn't crash.
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.chess_detail_unavailable),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun GameMessage.toChatMessage(): GameChatMessage = GameChatMessage(
    id = id,
    game = game,
    member = member,
    name = name,
    body = body,
    type = type,
    event = event,
    created = created,
)
