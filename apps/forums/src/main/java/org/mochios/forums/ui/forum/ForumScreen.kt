// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.forum

import org.mochios.android.api.OwnedAddress
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.ShowChart
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Balance
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.ThumbsUpDown
import androidx.compose.material.icons.outlined.Whatshot
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatRelativeTime
import org.mochios.android.launcher.AddToHomeItem
import org.mochios.android.push.VisibleEntityEffect
import org.mochios.android.ui.components.DrawerPlaceholderScreen
import org.mochios.android.ui.components.RssRevokeDialog
import org.mochios.android.ui.components.DrawerActionRow
import org.mochios.android.ui.components.DrawerTitle
import org.mochios.android.ui.components.EntityAvatar
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.DrawerItem
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiListDrawer
import org.mochios.android.ui.components.HtmlContent
import org.mochios.android.ui.components.ForgetGone
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuDivider
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiDropdownSubmenu
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.NotFoundState
import org.mochios.android.ui.components.NotificationBell
import org.mochios.android.ui.components.RefreshButton
import org.mochios.android.ui.components.rememberCopier
import org.mochios.android.share.ShareSheet
import org.mochios.android.util.shareLink
import org.mochios.forums.R
import org.mochios.forums.model.communityHandle
import org.mochios.forums.model.forumPath
import org.mochios.forums.ui.components.ForumLabel
import org.mochios.forums.ui.components.ForumTitle
import org.mochios.forums.api.NotificationSettings
import org.mochios.forums.model.Forum
import org.mochios.forums.model.Post
import org.mochios.forums.ui.components.PostBadges
import org.mochios.forums.ui.components.authorAvatars
import org.mochios.forums.ui.components.postAvatar
import org.mochios.forums.ui.components.PostLinkCard
import org.mochios.forums.ui.components.SensitiveBadge
import org.mochios.forums.ui.components.SensitiveCover
import org.mochios.forums.ui.forumlist.ForumListViewModel
import org.mochios.forums.ui.router.FORUMS_FEATURE
import org.mochios.forums.ui.router.forgetForum
import org.mochios.forums.ui.router.forumMissing
import org.mochios.forums.ui.router.forumNames
import org.mochios.android.R as MochiR

/**
 * Width of a post card's action strip, sized for the full set so hiding a
 * zero-count entry never shifts the byline.
 */
private val ACTION_STRIP_WIDTH = 218.dp

/** A post-sort choice as rendered in the forum overflow menu. */
private data class SortOption(
    val key: String,
    val labelRes: Int,
    val icon: ImageVector,
)

private val SORT_OPTIONS = listOf(
    SortOption("interests", R.string.forums_sort_interests, Icons.Outlined.StarOutline),
    SortOption("new", R.string.forums_sort_new, Icons.Outlined.Schedule),
    SortOption("hot", R.string.forums_sort_hot, Icons.Outlined.Whatshot),
    SortOption("top", R.string.forums_sort_top, Icons.Outlined.EmojiEvents),
    // The sorts communities on other networks offer.
    SortOption("active", R.string.forums_sort_active, Icons.AutoMirrored.Outlined.ShowChart),
    SortOption("scaled", R.string.forums_sort_scaled, Icons.Outlined.Balance),
    SortOption("controversial", R.string.forums_sort_controversial, Icons.Outlined.ThumbsUpDown),
    SortOption("old", R.string.forums_sort_old, Icons.Outlined.History),
    SortOption("comments", R.string.forums_sort_comments, Icons.Outlined.Forum),
)

/** The AI sort, offered only where the server has an AI account to run it. */
private val AI_SORT =
    SortOption("ai", R.string.forums_sort_ai, Icons.Outlined.AutoAwesome)

/**
 * One of a forum's activity notifications, as the server names its kind.
 * [covered] is true while another kind that includes this one's notices is
 * on: the option then shows ticked and fixed, keeping its own stored choice
 * for when that kind is turned off.
 */
private data class NotificationOption(
    val kind: String,
    val labelRes: Int,
    val covered: (NotificationSettings) -> Boolean = { false },
    val enabled: (NotificationSettings) -> Boolean,
)

private val NOTIFICATION_OPTIONS = listOf(
    NotificationOption("post", R.string.forums_notifications_post) { it.post },
    NotificationOption("reply", R.string.forums_notifications_reply, covered = { it.comment }) { it.reply },
    NotificationOption("comment", R.string.forums_notifications_comment) { it.comment },
)

/**
 * Forum detail screen inside a [MochiListDrawer]; an empty [forumId] opens
 * the drawer over a placeholder.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForumScreen(
    forumId: String,
    onSelectForum: (String) -> Unit,
    onPostClick: (String, String) -> Unit,
    onNewPost: (String) -> Unit,
    onFindForums: () -> Unit,
    onCreateForum: () -> Unit,
    onSettings: (String) -> Unit,
    onModeration: (String) -> Unit = {},
    onNavigateToSaved: () -> Unit = {},
    onOpenNotifications: () -> Unit,
    listViewModel: ForumListViewModel = hiltViewModel(),
) {
    val drawerState = rememberDrawerState(
        if (forumId.isEmpty()) DrawerValue.Open else DrawerValue.Closed
    )
    val drawerScope = rememberCoroutineScope()
    val listUiState by listViewModel.uiState.collectAsState()
    val context = LocalContext.current

    // The drawer reads its forums again each time the screen comes back: a
    // forum renamed, joined or left elsewhere since. The first resume arrives
    // as the screen opens, behind the drawer's own first read.
    val drawerLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(drawerLifecycleOwner) {
        var resumed = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (resumed) listViewModel.refresh()
                resumed = true
            }
        }
        drawerLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { drawerLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    VisibleEntityEffect("forums", forumId, socketKey = forumId)

    val drawerItems = remember(listUiState.forums) {
        listUiState.forums.map { forum ->
            DrawerItem(
                id = forum.fingerprint.ifEmpty { forum.id },
                title = forum.name,
                icon = Icons.Outlined.Forum,
            )
        }
    }
    val drawerAll = DrawerItem(
        id = LastViewedStore.ALL,
        title = stringResource(R.string.forums_all_forums),
        icon = Icons.Outlined.Forum,
    )

    MochiListDrawer(
        drawerState = drawerState,
        header = { DrawerTitle(stringResource(R.string.forums_list_title)) },
        items = drawerItems,
        allItem = drawerAll,
        selectedId = forumId,
        onItemClick = { item ->
            drawerScope.launch { drawerState.close() }
            // Picking a forum in the drawer, the one on screen too, makes it
            // the one Forums opens on; opening one from a notification or a
            // link does not.
            LastViewedStore.set(context, FORUMS_FEATURE, item.id)
            if (item.id != forumId) onSelectForum(item.id)
        },
        actions = {
            DrawerActionRow(
                title = stringResource(R.string.forums_saved_title),
                icon = Icons.Outlined.BookmarkBorder,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onNavigateToSaved()
                },
            )
            DrawerActionRow(
                title = stringResource(R.string.forums_list_find),
                icon = Icons.Outlined.Search,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onFindForums()
                },
            )
            DrawerActionRow(
                title = stringResource(R.string.forums_create_title),
                icon = Icons.Outlined.Add,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onCreateForum()
                },
            )
        },
    ) {
        if (forumId.isEmpty()) {
            DrawerPlaceholderScreen(
                title = stringResource(R.string.forums_list_title),
                message = stringResource(R.string.forums_list_empty),
                onOpenDrawer = { drawerScope.launch { drawerState.open() } },
            )
        } else {
            ForumContent(
                forumId = forumId,
                forums = listUiState.forums,
                forumsLoaded = listUiState.loaded,
                onOpenDrawer = { drawerScope.launch { drawerState.open() } },
                onPostClick = onPostClick,
                onNewPost = onNewPost,
                onSettings = onSettings,
                onModeration = onModeration,
                onOpenNotifications = onOpenNotifications,
                onUnsubscribed = {
                    // The forum just left the user's list — drop it from the
                    // drawer and fall back to the aggregate view.
                    listViewModel.load()
                    onSelectForum(LastViewedStore.ALL)
                },
                onAll = { onSelectForum(LastViewedStore.ALL) },
            )
        }
    }

}

/** Whether a forum is a community read through a linked account, which may be blocked there. */
internal fun blockableCommunity(forum: Forum): Boolean =
    forum.id.isNotEmpty() && forum.account.isNotEmpty() && forum.address.isNotEmpty() && forum.hosted.isEmpty()

/**
 * Whether [forum] is among [forums], those the user holds, as the drawer
 * lists them, rather than one only browsed. Only a held forum goes on the
 * home screen, as only those are kept in step with the list.
 */
internal fun holds(forums: List<Forum>, forum: Forum): Boolean = forums.any { held ->
    held.id == forum.id || (held.fingerprint.isNotEmpty() && held.fingerprint == forum.fingerprint)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ForumContent(
    forumId: String,
    forums: List<Forum>,
    forumsLoaded: Boolean,
    onOpenDrawer: () -> Unit,
    onPostClick: (String, String) -> Unit,
    onNewPost: (String) -> Unit,
    onSettings: (String) -> Unit,
    onModeration: (String) -> Unit,
    onOpenNotifications: () -> Unit,
    onUnsubscribed: () -> Unit,
    onAll: () -> Unit,
    viewModel: ForumViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val savedIds by viewModel.savedIds.collectAsState()
    val newPostsCount by viewModel.newPostsCount.collectAsState()
    // Set by a refresh the reader asked for - the button or the pull - which
    // lands on the first post, where the posts counted on the button are.
    val refreshToTop = remember { mutableStateOf(false) }
    val isAll = viewModel.isAll
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showRssSubmenu by remember { mutableStateOf(false) }
    var showNotificationsSubmenu by remember { mutableStateOf(false) }
    var revokeRssOpen by remember { mutableStateOf(false) }
    val rssRevokedMessage = stringResource(MochiR.string.rss_revoked)
    var showUnsubscribeConfirm by remember { mutableStateOf(false) }
    val forumIdForCallbacks = uiState.forum.fingerprint.ifEmpty { uiState.forum.id }
    // One avatar address per author across the listed posts, each under the
    // forum its card names.
    val avatars = remember(uiState.posts, forumIdForCallbacks) {
        authorAvatars(uiState.posts, { forumPath(it.forum.ifBlank { forumIdForCallbacks }) })
    }

    val snackbar = remember { SnackbarHostState() }
    val copier = rememberCopier()
    val context = LocalContext.current
    val resources = LocalResources.current
    val shareTitle = stringResource(MochiR.string.share_title)
    val rssClipboardLabel = stringResource(R.string.forums_rss_clipboard_label)
    val rssCopiedMessage = stringResource(R.string.forums_rss_copied)

    // The forum Forums opens on, gone from the user's forums since: deleted,
    // or left on another device. It is forgotten, and one the router reopened
    // gives way to every forum at once; one deleted while on screen keeps
    // saying so.
    ForgetGone(
        feature = FORUMS_FEATURE,
        id = forumId,
        missing = forumMissing(
            forumId,
            uiState.error is MochiError.NotFoundError && uiState.posts.isEmpty(),
            forums.takeIf { forumsLoaded },
        ),
        deleted = uiState.gone != null,
        names = { forumNames(uiState.forum) },
        onAll = onAll,
    )

    // Silently reload the forum when it returns to the foreground — e.g. after
    // editing the banner in settings — so the change shows without a manual
    // pull-to-refresh.
    val forumLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(forumLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.reloadOnForeground()
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                viewModel.pauseLiveRefresh()
            }
        }
        forumLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { forumLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ForumEvent.CopyRssUrl -> {
                    copier.copy(event.url, label = rssClipboardLabel, message = rssCopiedMessage)
                }

                is ForumEvent.Unsubscribed -> {
                    forgetForum(context, forumId, uiState.forum)
                    onUnsubscribed()
                }
                is ForumEvent.RssRevoked -> snackbar.showSnackbar(rssRevokedMessage)
                is ForumEvent.ShowError -> snackbar.showSnackbar(event.error.userMessage())
                is ForumEvent.ShowMessage ->
                    snackbar.showSnackbar(resources.getString(event.message))
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    ForumTitle(
                        name = if (isAll) {
                            stringResource(R.string.forums_all_forums)
                        } else {
                            uiState.forum.name.ifBlank { stringResource(R.string.forums_loading) }
                        },
                        handle = if (isAll) "" else communityHandle(uiState.forum.handle),
                    )
                },
                navigationIcon = {
                    MochiIconButton(onClick = onOpenDrawer) {
                        Icon(
                            Icons.Default.Menu,
                            contentDescription = stringResource(R.string.forums_list_title)
                        )
                    }
                },
                actions = {
                    RefreshButton(
                        count = newPostsCount,
                        label = pluralStringResource(
                            R.plurals.forums_new_posts, newPostsCount, LocalFormat.current.formatNumber(newPostsCount)
                        ),
                        onClick = {
                            refreshToTop.value = true
                            viewModel.refresh()
                        },
                    )
                    NotificationBell(onClick = onOpenNotifications)
                    // No forum to post to in the aggregate. Hidden, not
                    // disabled, matching feeds; a null `canPost` (response
                    // omitted it) keeps the button.
                    if (!isAll && uiState.forum.id.isNotEmpty() &&
                        uiState.forum.canPost != false) {
                        MochiIconButton(onClick = { onNewPost(forumIdForCallbacks) }) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = stringResource(R.string.forums_new_post)
                            )
                        }
                    }
                    Box {
                        MochiIconButton(onClick = { showOverflowMenu = true }) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = stringResource(
                                    MochiR.string.common_more_options
                                )
                            )
                        }
                        MochiDropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = {
                                showOverflowMenu = false
                                showRssSubmenu = false
                                showNotificationsSubmenu = false
                            }
                        ) {
                            // Sort options listed inline, each with its own
                            // icon and a trailing check on the active one.
                            Text(
                                text = stringResource(R.string.forums_sort_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    start = 16.dp, top = 8.dp, bottom = 4.dp
                                ),
                            )
                            val sorts =
                                if (uiState.hasAi) listOf(AI_SORT) + SORT_OPTIONS else SORT_OPTIONS
                            sorts.forEach { option ->
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(option.labelRes)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        viewModel.setSort(option.key)
                                    },
                                    leadingIcon = { Icon(option.icon, contentDescription = null) },
                                    selected = uiState.sort == option.key,
                                )
                            }

                            MochiDropdownMenuDivider()

                            // Moderation is a moderator's tool — a wider gate
                            // than Settings, which is managers only.
                            if (!isAll && uiState.canModerate && uiState.forum.id.isNotEmpty()) {
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.forums_moderation_title)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onModeration(forumIdForCallbacks)
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Gavel, contentDescription = null) },
                                )
                            }
                            // Each stays open on a tap so several can be set
                            // in one visit. Absent until the settings load.
                            val notifications = uiState.notifications
                            if (!isAll && notifications != null) {
                                MochiDropdownSubmenu(
                                    text = { Text(stringResource(MochiR.string.common_notifications)) },
                                    expanded = showNotificationsSubmenu,
                                    onExpandedChange = { showNotificationsSubmenu = it },
                                    leadingIcon = {
                                        Icon(Icons.Outlined.Notifications, contentDescription = null)
                                    },
                                ) {
                                    NOTIFICATION_OPTIONS.forEach { option ->
                                        val enabled = option.enabled(notifications)
                                        val covered = option.covered(notifications)
                                        MochiDropdownMenuItem(
                                            text = { Text(stringResource(option.labelRes)) },
                                            onClick = { viewModel.setNotification(option.kind, !enabled) },
                                            enabled = !covered,
                                            selected = enabled || covered,
                                        )
                                    }
                                }
                            }
                            // The aggregate exports a class-level RSS feed
                            // but has no single forum to unsubscribe from.
                            if (isAll || uiState.forum.id.isNotEmpty()) {
                                MochiDropdownSubmenu(
                                    text = { Text(stringResource(R.string.forums_rss_feed)) },
                                    expanded = showRssSubmenu,
                                    onExpandedChange = { showRssSubmenu = it },
                                    leadingIcon = { Icon(Icons.Outlined.RssFeed, contentDescription = null) },
                                ) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.forums_rss_mode_posts)) },
                                        onClick = {
                                            viewModel.copyRssUrl("posts")
                                            showRssSubmenu = false
                                            showOverflowMenu = false
                                        },
                                    )
                                    MochiDropdownMenuItem(
                                        text = {
                                            Text(stringResource(R.string.forums_rss_mode_posts_comments))
                                        },
                                        onClick = {
                                            viewModel.copyRssUrl("all")
                                            showRssSubmenu = false
                                            showOverflowMenu = false
                                        },
                                    )
                                    MochiDropdownMenuDivider()
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(MochiR.string.rss_revoke)) },
                                        onClick = {
                                            revokeRssOpen = true
                                            showRssSubmenu = false
                                            showOverflowMenu = false
                                        },
                                    )
                                }
                            }
                            // Sharing a forum is a manager's call, so this
                            // sits behind the same gate as Settings. The
                            // aggregate has no single forum to share.
                            if (!isAll && uiState.canManage && uiState.forum.id.isNotEmpty()) {
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(MochiR.string.share_title)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        viewModel.share()
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                                )
                            }
                            // Subscribers reach settings too — their view is
                            // the read-only identity card plus unsubscribe.
                            if (!isAll && uiState.forum.id.isNotEmpty()) {
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.forums_settings)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onSettings(forumIdForCallbacks)
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                                )
                            }
                            // The aggregate is the app's own icon.
                            if (!isAll && holds(forums, uiState.forum) && uiState.forum.id.isNotEmpty()) {
                                AddToHomeItem("forums", forumIdForCallbacks, uiState.forum.name) {
                                    showOverflowMenu = false
                                }
                            }
                            // Managers delete the forum from settings rather
                            // than unsubscribing from something they own.
                            if (!isAll && !uiState.canManage && uiState.forum.id.isNotEmpty()) {
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(
                                                R.string.forums_list_unsubscribe
                                            )) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showUnsubscribeConfirm = true
                                    },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null) },
                                )
                            }
                            // A community read through a linked account, which
                            // the user may block on that network.
                            if (!isAll && blockableCommunity(uiState.forum)) {
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.forums_block_community)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        viewModel.blockCommunity()
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                                )
                            }
                        }
                    }
                }
            )
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = {
                refreshToTop.value = true
                viewModel.refresh()
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (uiState.forum.banner.isNotBlank()) {
                    ForumBanner(
                        banner = uiState.forum.banner,
                        bannerHtml = uiState.forum.bannerHtml,
                        forumId = uiState.forum.id,
                    )
                }
                // The forum's own tags, which the load already fetches. Tapping
                // one narrows the list; tapping it again clears the filter.
                if (!isAll && uiState.tags.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        uiState.tags.forEach { tag ->
                            FilterChip(
                                selected = uiState.currentTag == tag.label,
                                onClick = { viewModel.setTagFilter(tag.label) },
                                label = { Text(tag.label) },
                            )
                        }
                    }
                }
                when {
                    uiState.isLoading && uiState.posts.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }

                    uiState.gone != null -> {
                        NotFoundState(
                            title = stringResource(uiState.gone!!),
                            onBack = onOpenDrawer,
                        )
                    }

                    uiState.error is MochiError.NotFoundError && uiState.posts.isEmpty() -> {
                        NotFoundState(
                            title = stringResource(R.string.forums_forum_not_found),
                            onBack = onOpenDrawer,
                        )
                    }

                    uiState.error != null && uiState.posts.isEmpty() -> {
                        ErrorState(
                            error = uiState.error!!,
                            onRetry = viewModel::load,
                        )
                    }

                    // A freshly subscribed forum has nothing yet because the
                    // owner is still pushing its initial sync, not because it
                    // is empty; `populated` is the server's own flag for that.
                    uiState.posts.isEmpty() && uiState.forum.populated == 0 && !isAll -> {
                        Box(
                            Modifier.fillMaxSize().padding(top = 64.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Text(
                                stringResource(R.string.forums_loading),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    uiState.posts.isEmpty() -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp)
                        ) {
                            item {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 64.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        stringResource(R.string.forums_no_posts),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                        TopEffect(listState, uiState.posts, uiState.isRefreshing, refreshToTop)
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(uiState.posts, key = { it.id }) { post ->
                                PostCard(
                                    post = post,
                                    // Aggregate rows each carry their own forum.
                                    forumId = forumPath(post.forum.ifBlank { forumIdForCallbacks }),
                                    avatars = avatars,
                                    isSaved = savedIds.contains(post.id),
                                    showForumName = isAll,
                                    onClick = {
                                        // Aggregate posts each belong to their own forum.
                                        val targetForum =
                                            if (isAll) forumPath(post.forum) else forumIdForCallbacks
                                        onPostClick(targetForum, post.id)
                                    },
                                    onToggleSave = { viewModel.toggleSave(post) },
                                    onShare = viewModel.postLink(post)?.let { link ->
                                        { shareLink(context, link, post.title.ifBlank { shareTitle }) }
                                    },
                                )
                            }
                            if (uiState.hasMore) {
                                item {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (uiState.isLoadingMore) {
                                            CircularProgressIndicator()
                                        } else {
                                            MochiTextButton(onClick = { viewModel.loadMore() }) {
                                                Text(stringResource(R.string.forums_load_more))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    ShareSheet(viewModel.shares)

    if (revokeRssOpen) {
        RssRevokeDialog(
            onConfirm = {
                revokeRssOpen = false
                viewModel.revokeRssToken()
            },
            onDismiss = { revokeRssOpen = false },
        )
    }

    if (showUnsubscribeConfirm) {
        MochiAlertDialog(
            onDismissRequest = { showUnsubscribeConfirm = false },
            title = stringResource(R.string.forums_list_unsubscribe_title),
            text = stringResource(R.string.forums_list_unsubscribe_message),
            confirmText = stringResource(R.string.forums_list_unsubscribe),
            onConfirm = {
                showUnsubscribeConfirm = false
                viewModel.unsubscribe()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

/**
 * Lands the list on its first post once a refresh the reader asked for ends,
 * [top] having been set as it started. The keyed list otherwise holds on to the
 * post at its head and leaves the new ones above it out of sight. [refreshing]
 * is a key so that a refresh which changes nothing still spends the request,
 * rather than leaving it for a later change the reader did not ask for.
 */
@Composable
internal fun TopEffect(
    listState: LazyListState,
    posts: List<Post>,
    refreshing: Boolean,
    top: MutableState<Boolean>,
) {
    LaunchedEffect(posts, refreshing) {
        if (top.value && !refreshing) {
            top.value = false
            listState.requestScrollToItem(0)
        }
    }
}

@Composable
private fun PostCard(
    post: Post,
    forumId: String,
    // One avatar address per author across the list (authorAvatars).
    avatars: Map<String, OwnedAddress>,
    isSaved: Boolean,
    onClick: () -> Unit,
    onToggleSave: () -> Unit,
    showForumName: Boolean = false,
    // Hand the post's address to the share sheet; null where it has none.
    onShare: (() -> Unit)? = null,
) {
    val format = LocalFormat.current
    MochiCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        // A tone, not a border, and the same tone every other card carries.
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // In the aggregate "All forums" view, label which forum each post
            // came from since the top bar no longer identifies a single one.
            if (showForumName && post.forumName.isNotBlank()) {
                ForumLabel(post.forumName, post.forumServer, Modifier.padding(bottom = 4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (post.pinned) {
                    Icon(
                        Icons.Default.PushPin,
                        contentDescription = stringResource(R.string.forums_post_pinned),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                }
                if (post.locked) {
                    Icon(
                        Icons.Default.Lock,
                        contentDescription = stringResource(R.string.forums_post_locked),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = post.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (post.sensitive != 0) {
                    SensitiveBadge(modifier = Modifier.padding(start = 8.dp))
                }
                // Status rides the title's trailing edge — the first thing read
                // on a card that isn't live yet.
                PostBadges(
                    status = post.status,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            // A sensitive post's text and link wait behind a cover.
            SensitiveCover(sensitive = post.sensitive != 0, key = post.id) {
                Column {
                    PostPreview(post = post, onClick = onClick)
                    if (post.url.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        PostLinkCard(post = post, compact = true)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The action strip keeps a fixed width whether or not the
                // zero-count entries render, so every card's byline begins at the
                // same x. The width fits a full row of six with 3-digit counts.
                Row(
                    modifier = Modifier.width(ACTION_STRIP_WIDTH),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Left to right: save · tags · like · dislike · comments · share.
                    // Save and Share act in place; every other action opens the post,
                    // where the vote and tag controls live. A zero-count entry
                    // drops out entirely.
                    val saveLabel = stringResource(
                        if (isSaved) R.string.forums_saved_remove else R.string.forums_saved_save
                    )
                    Icon(
                        if (isSaved) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                        contentDescription = saveLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onToggleSave)
                            .padding(horizontal = 4.dp, vertical = 4.dp)
                            .size(18.dp),
                    )
                    CountedAction(
                        icon = Icons.Default.LocalOffer,
                        contentDescription = stringResource(R.string.forums_post_tag_label),
                        count = post.tags.size,
                        onClick = onClick,
                    )
                    // `user_vote` picks the filled glyph for the viewer's own
                    // vote; the count is the post's tally either way.
                    CountedAction(
                        icon = if (post.userVote == "up") Icons.Filled.ThumbUp
                        else Icons.Outlined.ThumbUp,
                        contentDescription = stringResource(R.string.forums_post_vote_up),
                        count = post.up,
                        onClick = onClick,
                    )
                    CountedAction(
                        icon = if (post.userVote == "down") Icons.Filled.ThumbDown
                        else Icons.Outlined.ThumbDown,
                        contentDescription = stringResource(R.string.forums_post_vote_down),
                        count = post.down,
                        onClick = onClick,
                    )
                    CountedAction(
                        icon = Icons.Default.ChatBubble,
                        contentDescription = stringResource(R.string.forums_post_comments),
                        count = post.comments,
                        onClick = onClick,
                    )
                    // After the comments, as on the web's list card.
                    if (onShare != null) {
                        Icon(
                            Icons.Outlined.Share,
                            contentDescription = stringResource(MochiR.string.share_title),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onShare)
                                .padding(horizontal = 4.dp, vertical = 4.dp)
                                .size(18.dp),
                        )
                    }
                }

                // Byline, right of the strip: avatar · name · time.
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val authorName = post.name.ifBlank {
                        stringResource(R.string.forums_post_default_author)
                    }
                    EntityAvatar(
                        name = authorName,
                        // Served per post so remote authors resolve without a
                        // separate member lookup; falls back to seeded initials.
                        src = avatars[post.member] ?: postAvatar(forumId, post.id),
                        seed = post.member.ifEmpty { authorName },
                        size = 20.dp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = authorName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = format.formatRelativeTime(post.created),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * The opening of a post's text on its card, rendered from the markdown as the
 * post screen shows it rather than as the author typed it. A tap on the text
 * opens the post, as a tap anywhere else on the card does.
 */
@Composable
internal fun PostPreview(post: Post, onClick: () -> Unit) {
    val text = post.bodyMarkdown.ifBlank { post.body }
    if (text.isBlank()) return
    Spacer(Modifier.height(4.dp))
    HtmlContent(html = text, maxLines = 3, passThroughTouches = true, onClick = onClick)
}

/**
 * Action icon with its count, hidden while the count is zero (the save control
 * is exempt). Always the muted colour: the viewer's own vote is shown by
 * filling the glyph, not tinting it.
 */
@Composable
private fun CountedAction(
    icon: ImageVector,
    contentDescription: String,
    count: Int,
    onClick: (() -> Unit)? = null,
) {
    if (count == 0) return
    val clickable = if (onClick != null) {
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
    } else {
        Modifier
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = clickable.padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = LocalFormat.current.formatNumber(count),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

private fun bannerContentHash(content: String): String {
    var hash = 5381
    for (c in content) hash += (hash shl 5) + c.code
    return Integer.toHexString(hash)
}

@Composable
private fun ForumBanner(banner: String, bannerHtml: String, forumId: String) {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("forums_banner_dismissed", Context.MODE_PRIVATE)
    }
    val prefKey = remember(forumId) { "forum_$forumId" }
    val contentHash = remember(banner) { bannerContentHash(banner) }
    var dismissed by remember(prefKey, contentHash) {
        mutableStateOf(prefs.getString(prefKey, null) == contentHash)
    }
    if (dismissed) return

    MochiCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HtmlContent(
                html = bannerHtml.ifBlank { banner },
                modifier = Modifier.weight(1f),
            )
            MochiIconButton(
                onClick = {
                    prefs.edit { putString(prefKey, contentHash) }
                    dismissed = true
                },
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.forums_banner_dismiss),
                )
            }
        }
    }
}
