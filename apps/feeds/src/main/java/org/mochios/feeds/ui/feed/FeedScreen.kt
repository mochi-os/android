// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.feed

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.mochios.android.util.attachmentModel
import org.mochios.android.api.MochiError
import org.mochios.android.api.OwnedAddress
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatRelativeTime
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.launcher.AddToHomeItem
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.push.VisibleEntityEffect
import org.mochios.android.ui.components.AttachmentCaptionScrim
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.DrawerActionRow
import org.mochios.android.ui.components.DrawerItem
import org.mochios.android.ui.components.DrawerTitle
import org.mochios.android.ui.components.EntityAvatar
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.FlipBook
import org.mochios.android.ui.components.HtmlContent
import org.mochios.android.ui.components.InlineErrorState
import org.mochios.android.ui.components.ForgetGone
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.LightboxScreen
import org.mochios.android.ui.components.LocationMapView
import org.mochios.android.ui.components.MediaGrid
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuDivider
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiDropdownSubmenu
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiImage
import org.mochios.android.ui.components.MochiListDrawer
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.NotFoundState
import org.mochios.android.ui.components.NotificationBell
import org.mochios.android.ui.components.ReactionBar
import org.mochios.android.ui.components.RefreshButton
import org.mochios.android.ui.components.RssRevokeDialog
import org.mochios.android.ui.components.TileVariant
import org.mochios.android.ui.components.videoFrame
import org.mochios.android.ui.components.VideoPlayer
import org.mochios.android.ui.components.mediumAddress
import org.mochios.android.ui.components.rememberCopier
import org.mochios.android.share.ShareSheet
import org.mochios.android.util.addressed
import org.mochios.android.util.attachmentAddress
import org.mochios.android.util.shareLink
import org.mochios.feeds.R
import org.mochios.feeds.model.Feed
import org.mochios.feeds.model.Post
import org.mochios.feeds.model.PublishAccount
import org.mochios.feeds.model.SavedKey
import org.mochios.feeds.model.Tag
import org.mochios.feeds.model.articleImage
import org.mochios.feeds.ui.component.PostBody
import org.mochios.feeds.ui.component.CopyItems
import org.mochios.feeds.ui.component.PostBoosts
import org.mochios.feeds.ui.component.PostHeadline
import org.mochios.feeds.ui.component.PostPublishing
import org.mochios.feeds.ui.component.PostMediaGrid
import org.mochios.feeds.ui.component.PostPollView
import org.mochios.feeds.ui.component.PostWarning
import org.mochios.feeds.ui.component.QuoteCard
import org.mochios.feeds.ui.component.boostAccount
import org.mochios.feeds.ui.component.boostedFrom
import org.mochios.feeds.ui.component.openable
import org.mochios.feeds.ui.component.PostTitle
import org.mochios.feeds.ui.component.countComments
import org.mochios.feeds.ui.component.commentAvatar
import org.mochios.feeds.ui.component.timelineAvatars
import org.mochios.feeds.ui.component.currentReactionType
import org.mochios.feeds.ui.component.rssDisplayTitle
import org.mochios.feeds.ui.component.stripHtml
import org.mochios.feeds.ui.component.toReactionCounts
import org.mochios.feeds.ui.feedlist.FeedListViewModel
import org.mochios.feeds.ui.post.PostTagsButton
import org.mochios.feeds.ui.router.FEEDS_FEATURE
import org.mochios.feeds.ui.router.feedMissing
import org.mochios.feeds.ui.router.feedNames
import org.mochios.feeds.ui.router.forgetFeed
import org.mochios.feeds.ui.router.pickFeed
import org.mochios.android.R as MochiR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen(
    onNavigateToPost: (feedId: String, postId: String, sourceUrl: String?, expandComments: Boolean) -> Unit,
    onNavigateToCreatePost: (String) -> Unit,
    onNavigateToEditPost: (String, String) -> Unit,
    onNavigateToSettings: (String) -> Unit,
    onNavigateToSources: (feedId: String, sourceUrl: String?) -> Unit = { _, _ -> },
    onNavigateToSaved: () -> Unit = {},
    onSelectFeed: (String) -> Unit,
    onNavigateToFindFeeds: () -> Unit,
    onNavigateToCreateFeed: () -> Unit,
    onOpenNotifications: () -> Unit,
    viewModel: FeedViewModel = hiltViewModel(),
    feedListViewModel: FeedListViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val shareTitle = stringResource(MochiR.string.share_title)
    val copier = rememberCopier()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val drawerFeeds by feedListViewModel.feeds.collectAsState()
    val drawerError by feedListViewModel.error.collectAsState()
    // The AI sort is offered only where the server has an AI account to run it.
    val hasAi by feedListViewModel.hasAi.collectAsState()

    // Interest-thumb feedback: confirm boosted/reduced/removed, or show the
    // error.
    val interestBoosted = stringResource(R.string.feeds_interest_boosted)
    val interestReduced = stringResource(R.string.feeds_interest_reduced)
    val interestRemoved = stringResource(R.string.feeds_interest_removed)
    val interestFailed = stringResource(R.string.feeds_interest_failed)
    val caughtUpMessage = stringResource(R.string.feeds_caught_up)
    val rssCopiedMessage = stringResource(R.string.feeds_rss_url_copied)
    val rssClipboardLabel = stringResource(R.string.feeds_clipboard_label_rss)
    val unsubscribedMessage = stringResource(R.string.feeds_unsubscribed)
    // True while the unsubscribe confirmation dialog is open. It stays open,
    // its button spinning, until the unsubscribe answers; only success closes it.
    var pendingUnsubscribe by remember { mutableStateOf(false) }
    var revokeRssOpen by remember { mutableStateOf(false) }
    val isUnsubscribing by viewModel.isUnsubscribing.collectAsState()
    // Turn one-shot overflow-menu actions into a clipboard write, a toast, or a
    // jump back to the "All feeds" aggregate after unsubscribing.
    LaunchedEffect(Unit) {
        viewModel.actionEvents.collect { event ->
            when (event) {
                is FeedActionEvent.RssUrlReady -> {
                    copier.copy(event.url, label = rssClipboardLabel, message = rssCopiedMessage)
                }

                is FeedActionEvent.Unsubscribed -> {
                    pendingUnsubscribe = false
                    Toast.makeText(context, unsubscribedMessage, Toast.LENGTH_SHORT).show()
                    forgetFeed(context, viewModel.feedId, viewModel.feedInfo.value)
                    onSelectFeed(LastViewedStore.ALL)
                }

                is FeedActionEvent.Failure -> {
                    event.error?.userMessage()?.let { message ->
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                }

                is FeedActionEvent.Done -> {
                    Toast.makeText(context, resources.getString(event.message), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.interestFeedback.collectLatest { fb ->
            val msg = when (fb) {
                is InterestFeedback.Success -> when (fb.direction) {
                    "up" -> interestBoosted
                    "down" -> interestReduced
                    else -> interestRemoved
                }

                is InterestFeedback.Failure -> fb.error?.message ?: interestFailed
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }
    // Reload when the screen returns to the foreground — most importantly after
    // creating a post here, so the new (or first) post shows without a manual
    // pull-to-refresh - and the drawer's unread counts with it, back from a
    // post read meanwhile.
    val feedLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(feedLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.reloadOnForeground()
                feedListViewModel.onScreenResumed()
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                feedListViewModel.onScreenPaused()
            }
        }
        feedLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { feedLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(viewModel.feedId) {
        if (viewModel.feedId.isNotBlank()) {
            // Mark the feed's notifications read on the server so the bell
            // clears on web / other devices, not just the local tray.
            viewModel.clearNotifications()
        }
    }
    VisibleEntityEffect("feeds", viewModel.feedId, socketKey = viewModel.feedId)

    val posts by viewModel.posts.collectAsState()
    val feedInfo by viewModel.feedInfo.collectAsState()
    val notifications by viewModel.notifications.collectAsState()
    val permissions by viewModel.permissions.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val isLoadingMore by viewModel.isLoadingMore.collectAsState()
    val hasMore by viewModel.hasMore.collectAsState()
    val loadMoreError by viewModel.loadMoreError.collectAsState()
    val error by viewModel.error.collectAsState()
    val isNotFound by viewModel.isNotFound.collectAsState()
    val gone by viewModel.gone.collectAsState()
    // The feed Feeds opens on, gone from the user's feeds since: deleted, or
    // left on another device. It is forgotten, and one the router reopened
    // gives way to every feed at once, as the web's does; one deleted while
    // on screen keeps saying so.
    val drawerLoaded by feedListViewModel.loaded.collectAsState()
    ForgetGone(
        feature = FEEDS_FEATURE,
        id = viewModel.feedId,
        missing = feedMissing(viewModel.feedId, isNotFound, drawerFeeds.takeIf { drawerLoaded }),
        deleted = gone != null,
        names = { feedNames(viewModel.feedInfo.value) },
        onAll = { onSelectFeed(LastViewedStore.ALL) },
    )
    val currentSort by viewModel.currentSort.collectAsState()
    val currentTag by viewModel.currentTag.collectAsState()
    val unreadOnly by viewModel.unreadOnly.collectAsState()
    val savedKeys by viewModel.savedKeys.collectAsState()
    val postImages by viewModel.postImages.collectAsState()
    val hosted by viewModel.hosted.collectAsState()
    val voting by viewModel.voting.collectAsState()
    LaunchedEffect(posts) { viewModel.loadHostedIfNeeded(posts) }
    val newPostsCount by viewModel.newPostsCount.collectAsState()

    var showOverflowMenu by remember { mutableStateOf(false) }
    // Whether the overflow menu is showing its nested "RSS feed" submenu.
    var showRssSubmenu by remember { mutableStateOf(false) }
    var showNotificationsSubmenu by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Post?>(null) }
    // (feedId, postId, commentId) of a comment pending delete confirmation.
    val pagerState = rememberPagerState(pageCount = { posts.size })

    // "You're all caught up": when the reader is on the last post with nothing
    // more to load and flips up (drags toward a next post that doesn't exist),
    // the over-scroll is unconsumed and surfaces here. Rate-limited so a sustained
    // drag shows the toast once.
    val latestPosts by rememberUpdatedState(posts)
    val latestHasMore by rememberUpdatedState(hasMore)
    var lastCaughtUpToastAt by remember { mutableLongStateOf(0L) }
    val endOverscrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                // available.y < 0 is an unconsumed forward (toward-next) drag.
                val atFeedEnd = latestPosts.isNotEmpty() &&
                    pagerState.currentPage == latestPosts.lastIndex && !latestHasMore
                if (available.y < -1f && atFeedEnd) {
                    val now = System.currentTimeMillis()
                    if (now - lastCaughtUpToastAt > 1500L) {
                        lastCaughtUpToastAt = now
                        Toast.makeText(context, caughtUpMessage, Toast.LENGTH_SHORT).show()
                    }
                }
                return Offset.Zero
            }
        }
    }

    // Set by a refresh the reader asked for - the button or the pull - which
    // lands on the first post, where the posts counted on the button are.
    val refreshToTop = remember { mutableStateOf(false) }
    TopEffect(pagerState, posts, isRefreshing, refreshToTop)

    // Freeze guard: a pager resting at a fractional offset (interrupted settle)
    // would leave the fold stuck mid-flip, so snap it to the nearest page.
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress }
            .collectLatest { inProgress ->
                if (!inProgress &&
                    kotlin.math.abs(pagerState.currentPageOffsetFraction) > 0.01f
                ) {
                    pagerState.scrollToPage(pagerState.currentPage)
                }
            }
    }

    // Mark read as soon as the swipe settles: currentPage only flips once the
    // user commits to a page, so no debounce is needed.
    LaunchedEffect(pagerState, posts.size) {
        snapshotFlow { pagerState.currentPage }
            .distinctUntilChanged()
            .collectLatest { page ->
                val current = posts.getOrNull(page) ?: return@collectLatest
                viewModel.onPostBottomViewed(current.id)
                // Prefetch the lazy og:image for the current page and its
                // immediate neighbours so the picture is ready when the
                // user flips. Server caches per post, so duplicate calls
                // on subsequent flips are cheap.
                viewModel.loadPostImageIfMissing(current.id)
                posts.getOrNull(page + 1)?.let { viewModel.loadPostImageIfMissing(it.id) }
                posts.getOrNull(page - 1)?.let { viewModel.loadPostImageIfMissing(it.id) }
            }
    }

    LoadMoreEffect(pagerState, posts.size, hasMore, isLoading, isLoadingMore, viewModel::loadMore)

    val totalUnread = drawerFeeds.sumOf { it.unread }
    val allId = LastViewedStore.ALL
    val allLabel = stringResource(R.string.feeds_all_feeds)
    val drawerItems = remember(drawerFeeds) {
        drawerFeeds.map { feed ->
            DrawerItem(
                id = feed.fingerprint.ifEmpty { feed.id },
                title = feed.name,
                unread = feed.unread,
                icon = Icons.Outlined.RssFeed,
            )
        }
    }
    val drawerAll = DrawerItem(
        id = allId,
        title = allLabel,
        unread = totalUnread,
        icon = Icons.Outlined.RssFeed,
    )
    val currentDrawerId = if (viewModel.feedId == allId) allId else viewModel.feedId

    MochiListDrawer(
        drawerState = drawerState,
        header = { DrawerTitle(stringResource(R.string.feeds_title)) },
        items = drawerItems,
        allItem = drawerAll,
        // A drawer that could not read the feeds says why, with a retry.
        emptyState = drawerError?.let { failure ->
            { InlineErrorState(error = failure, onRetry = feedListViewModel::loadFeeds) }
        },
        selectedId = currentDrawerId,
        onItemClick = { item ->
            drawerScope.launch { drawerState.close() }
            // Picking a feed in the drawer, the one on screen too, makes it
            // the one Feeds opens on.
            pickFeed(context, item.id)
            if (item.id != currentDrawerId) onSelectFeed(item.id)
        },
        actions = {
            DrawerActionRow(
                title = stringResource(R.string.feeds_saved_menu),
                icon = Icons.Outlined.BookmarkBorder,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onNavigateToSaved()
                },
            )
            DrawerActionRow(
                title = stringResource(R.string.feeds_find_feeds),
                icon = Icons.Outlined.Search,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onNavigateToFindFeeds()
                },
            )
            DrawerActionRow(
                title = stringResource(R.string.feeds_create_feed),
                icon = Icons.Outlined.Add,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onNavigateToCreateFeed()
                },
            )
        },
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = feedInfo?.name?.takeIf { it.isNotBlank() }
                                ?: if (viewModel.isAllFeeds) {
                                    stringResource(R.string.feeds_all_feeds)
                                } else {
                                    stringResource(R.string.feeds_feed_title_default)
                                },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    // Slightly shorter than the 64dp default to reclaim vertical space.
                    expandedHeight = 52.dp,
                    navigationIcon = {
                        MochiIconButton(onClick = { drawerScope.launch { drawerState.open() } }) {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = stringResource(R.string.feeds_title)
                            )
                        }
                    },
                    actions = {
                        RefreshButton(
                            count = newPostsCount,
                            label = pluralStringResource(
                                R.plurals.feeds_new_posts,
                                newPostsCount,
                                LocalFormat.current.formatNumber(newPostsCount)
                            ),
                            onClick = {
                                // A manual refresh intentionally returns to the top,
                                // rather than to the post the reader was on when the
                                // new list lands.
                                refreshToTop.value = true
                                viewModel.refresh()
                                // Start back for the first post at once, so the
                                // reader is not left waiting on the reload.
                                drawerScope.launch { pagerState.animateScrollToPage(0) }
                            },
                        )
                        NotificationBell(onClick = onOpenNotifications)
                        if (permissions.manage) {
                            MochiIconButton(onClick = { onNavigateToCreatePost(viewModel.feedId) }) {
                                Icon(
                                    Icons.Default.Add,
                                    contentDescription = stringResource(R.string.feeds_new_post)
                                )
                            }
                        }
                        Box {
                            MochiIconButton(onClick = { showOverflowMenu = true }) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = stringResource(MochiR.string.common_more_options)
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
                                // Sort options — listed inline (no nested menu)
                                // with a check next to the active one. Each tap
                                // picks the sort and dismisses the menu.
                                Text(
                                    text = stringResource(R.string.feeds_sort_label),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
                                )
                                val shown = shownSort(currentSort, hasAi)
                                sortOptions(hasAi).forEach { value ->
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(sortLabel(value))) },
                                        onClick = {
                                            viewModel.setSort(value)
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = {
                                            if (shown == value) {
                                                Icon(Icons.Outlined.Check, contentDescription = null)
                                            } else {
                                                Spacer(Modifier.size(24.dp))
                                            }
                                        },
                                    )
                                }

                                MochiDropdownMenuDivider()

                                // Unread-only toggle. Tapping flips state; the
                                // leading checkmark indicates the current value.
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.feeds_unread_only)) },
                                    onClick = {
                                        viewModel.setUnreadOnly(!unreadOnly)
                                        showOverflowMenu = false
                                    },
                                    leadingIcon = {
                                        if (unreadOnly) {
                                            Icon(Icons.Outlined.Check, contentDescription = null)
                                        } else {
                                            Spacer(Modifier.size(24.dp))
                                        }
                                    },
                                )

                                MochiDropdownMenuDivider()

                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.feeds_mark_all_read)) },
                                    onClick = {
                                        viewModel.markAllRead {
                                            feedListViewModel.clearUnread(if (viewModel.isAllFeeds) null else viewModel.feedId)
                                        }
                                        showOverflowMenu = false
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.DoneAll, contentDescription = null) },
                                )
                                // Sources is manager-only. In the "All
                                // feeds" aggregate route through the feed
                                // of the post in view, shown when the user
                                // owns that feed.
                                val sourcesPost = posts.getOrNull(pagerState.currentPage)
                                val sourcesFeedId = if (viewModel.isAllFeeds) {
                                    sourcesPost?.let { it.feedFingerprint.ifEmpty { it.feed } } ?: ""
                                } else {
                                    viewModel.feedId
                                }
                                val sourcesAllowed = if (viewModel.isAllFeeds) {
                                    drawerFeeds.any { f ->
                                        f.owner == 1 && (f.id == sourcesPost?.feed ||
                                            (f.fingerprint.isNotEmpty() && f.fingerprint == sourcesPost?.feedFingerprint))
                                    }
                                } else {
                                    permissions.manage
                                }
                                if (sourcesAllowed && sourcesFeedId.isNotEmpty()) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.feeds_tab_sources)) },
                                        onClick = {
                                            // Open the Sources list scrolled to the
                                            // source of the post currently in view.
                                            onNavigateToSources(
                                                sourcesFeedId,
                                                sourcesPost?.source?.url,
                                            )
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
                                    )
                                }
                                // Per-feed settings stay hidden on the
                                // aggregate, which has no feed to configure.
                                // Subscribers get in too: their view is the
                                // read-only identity card plus unsubscribe.
                                if (!viewModel.isAllFeeds) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.feeds_settings)) },
                                        onClick = {
                                            onNavigateToSettings(viewModel.feedId)
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                                    )
                                }
                                // A tap stays open, so the change shows. Absent
                                // until the switches load, and for a feed the
                                // user does not hold.
                                notifications?.let { settings ->
                                    MochiDropdownSubmenu(
                                        text = { Text(stringResource(MochiR.string.common_notifications)) },
                                        expanded = showNotificationsSubmenu,
                                        onExpandedChange = { showNotificationsSubmenu = it },
                                        leadingIcon = {
                                            Icon(Icons.Outlined.Notifications, contentDescription = null)
                                        },
                                    ) {
                                        MochiDropdownMenuItem(
                                            text = { Text(stringResource(R.string.feeds_notifications_post)) },
                                            onClick = { viewModel.setPostNotifications(!settings.post) },
                                            selected = settings.post,
                                        )
                                    }
                                }
                                MochiDropdownSubmenu(
                                    text = { Text(stringResource(R.string.feeds_rss_feed)) },
                                    expanded = showRssSubmenu,
                                    onExpandedChange = { showRssSubmenu = it },
                                    leadingIcon = { Icon(Icons.Outlined.RssFeed, contentDescription = null) },
                                ) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.feeds_rss_mode_posts)) },
                                        onClick = {
                                            viewModel.copyRssUrl("posts")
                                            showRssSubmenu = false
                                            showOverflowMenu = false
                                        },
                                    )
                                    MochiDropdownMenuItem(
                                        text = {
                                            Text(stringResource(R.string.feeds_rss_mode_posts_comments))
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
                                // Sharing a feed is an owner's call, so this
                                // sits behind the same gate as Settings. The
                                // aggregate has no single feed to share.
                                if (!viewModel.isAllFeeds && permissions.manage) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(MochiR.string.share_title)) },
                                        onClick = {
                                            viewModel.share()
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                                    )
                                }
                                // The aggregate is the app's own icon.
                                val held = heldFeed(drawerFeeds, viewModel.feedId)
                                if (!viewModel.isAllFeeds && held != null) {
                                    AddToHomeItem("feeds", viewModel.feedId, held.name) {
                                        showOverflowMenu = false
                                    }
                                }
                                // Unsubscribe only for member feeds — owners/admins
                                // manage (and delete) the feed instead.
                                if (!viewModel.isAllFeeds && !permissions.manage) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.feeds_unsubscribe)) },
                                        onClick = {
                                            pendingUnsubscribe = true
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null) },
                                    )
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
            },
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                feedInfo?.banner?.takeIf { banner -> banner.isNotBlank() }?.let { banner ->
                    FeedBanner(banner = banner, feedId = viewModel.feedId)
                }
                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = {
                        // Pull-to-refresh settles at the top rather than
                        // anchor-restoring to the current post.
                        refreshToTop.value = true
                        viewModel.refresh()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when {
                        isLoading && posts.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        }

                        gone != null -> {
                            NotFoundState(
                                title = stringResource(gone!!),
                                onBack = { drawerScope.launch { drawerState.open() } },
                            )
                        }

                        isNotFound && posts.isEmpty() -> {
                            NotFoundState(
                                title = stringResource(R.string.feeds_feed_not_found),
                                onBack = { drawerScope.launch { drawerState.open() } },
                            )
                        }

                        error != null && posts.isEmpty() -> {
                            ErrorState(
                                error = error!!,
                                onRetry = { viewModel.loadFeed() },
                            )
                        }

                        else -> {
                            Column(modifier = Modifier.fillMaxSize()) {
                                currentTag?.let { tag ->
                                    TagFilter(tag = tag, onClear = { viewModel.setTag(null) })
                                }
                                if (posts.isEmpty() && !isLoading) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(48.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(
                                            16.dp,
                                            Alignment.CenterVertically
                                        )
                                    ) {
                                        Icon(
                                            imageVector = if (unreadOnly) Icons.Default.DoneAll else Icons.Default.RssFeed,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(40.dp)
                                        )
                                        Text(
                                            text = stringResource(
                                                if (unreadOnly) R.string.feeds_all_caught_up
                                                else R.string.feeds_no_posts_yet
                                            ),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (unreadOnly) {
                                            // Mirror the web's "All caught up" state: when the
                                            // unread filter has emptied the list, offer a way
                                            // back to every post instead of dead-ending.
                                            MochiOutlinedButton(onClick = { viewModel.setUnreadOnly(false) }) {
                                                Icon(
                                                    Icons.AutoMirrored.Filled.ArrowForward,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(ButtonDefaults.IconSize)
                                                )
                                                Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                                                Text(stringResource(R.string.feeds_view_all_posts))
                                            }
                                        } else if (permissions.manage) {
                                            // An owner of a genuinely empty feed can create
                                            // the first post straight from here.
                                            MochiButton(
                                                onClick = {
                                                    onNavigateToCreatePost(viewModel.feedId)
                                                }
                                            ) {
                                                Icon(
                                                    Icons.Default.Add,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(stringResource(R.string.feeds_create_first_post))
                                            }
                                        }
                                    }
                                } else {
                                    // Vertical pager, one post per page.
                                    // FlipBook overlays the book-fold only
                                    // during a transition and draws nothing at
                                    // rest, so the live page shows through.
                                    // One avatar address per commenter across the
                                    // loaded posts, so the image cache holds each
                                    // commenter's picture once.
                                    val avatars = remember(posts) {
                                        timelineAvatars(posts, viewModel.feedId)
                                    }
                                    val renderCard: @Composable (Int) -> Unit = { index ->
                                        val post = posts[index]
                                        // Prefer the fingerprint, but fall back to the feed's
                                        // entity id (always present on a post) before the
                                        // "__all__" aggregate sentinel — so react / interest /
                                        // open-post all reach a real entity in the aggregate view.
                                        val routeFeedId = post.feedFingerprint.ifEmpty { post.feed }
                                            .ifEmpty { viewModel.feedId }
                                        // post.source.url is the RSS feed URL,
                                        // not the article; the article is
                                        // rss.link and opens in-app
                                        // (PostSourceScreen).
                                        val sourceUrl =
                                            post.data?.rss?.link?.takeIf { it.isNotEmpty() }
                                        // Upgrade the RSS thumbnail to the article's
                                        // og:image for pages the pager composes
                                        // (current + neighbours); resolves once per
                                        // post, server-cached after the first fetch.
                                        LaunchedEffect(post.id) {
                                            viewModel.resolvePostImage(post)
                                        }
                                        PostCard(
                                            post = post,
                                            fallbackFeedId = viewModel.feedId,
                                            avatars = avatars,
                                            upgradedRssImage = postImages[post.id],
                                            isSaved = savedKeys.contains(SavedKey(post.feed, post.id)),
                                            onClick = {
                                                onNavigateToPost(
                                                    routeFeedId,
                                                    post.id,
                                                    sourceUrl,
                                                    false
                                                )
                                            },
                                            // The comment icon opens the post at its
                                            // comments, where the comment box is.
                                            onComments = {
                                                onNavigateToPost(
                                                    routeFeedId,
                                                    post.id,
                                                    sourceUrl,
                                                    true
                                                )
                                            },
                                            // "N more comments" opens the post with
                                            // its comments (expandComments = true).
                                            onViewComments = {
                                                onNavigateToPost(
                                                    routeFeedId,
                                                    post.id,
                                                    sourceUrl,
                                                    true
                                                )
                                            },
                                            onReact = { reaction ->
                                                viewModel.reactToPost(
                                                    routeFeedId,
                                                    post.id,
                                                    reaction
                                                )
                                            },
                                            onToggleSave = { viewModel.toggleSave(post) },
                                            onAddTag = { label ->
                                                viewModel.addTag(routeFeedId, post.id, label, null)
                                            },
                                            onAdjustInterest = { tag, direction ->
                                                viewModel.adjustInterest(
                                                    routeFeedId,
                                                    tag,
                                                    direction
                                                )
                                            },
                                            canManage = permissions.manage,
                                            onEdit = {
                                                onNavigateToEditPost(routeFeedId, post.id)
                                            },
                                            onDelete = { pendingDelete = post },
                                            onFilterTag = { label -> viewModel.setTag(label) },
                                            // The aggregate carries no permissions of its
                                            // own; the server refuses a vote it may not take.
                                            canVote = viewModel.isAllFeeds || permissions.react ||
                                                permissions.comment || permissions.manage,
                                            voting = voting == post.id,
                                            onVote = { options -> viewModel.vote(routeFeedId, post.id, options) },
                                            booster = boostAccount(post, hosted)?.takeIf { post.elsewhere },
                                            onPin = { viewModel.togglePin(routeFeedId, post.id) },
                                            onBoost = { viewModel.toggleBoost(routeFeedId, post.id) },
                                            onShare = viewModel.postLink(post)?.let { link ->
                                                { shareLink(context, link, post.feedName.ifEmpty { shareTitle }) }
                                            },
                                        )
                                    }
                                    val renderPost: @Composable (Int) -> Unit = { index ->
                                        PostPage(
                                            failure = loadMoreError.takeIf { index == posts.lastIndex },
                                            onRetry = viewModel::loadMore,
                                        ) {
                                            renderCard(index)
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .nestedScroll(endOverscrollConnection)
                                    ) {
                                        VerticalPager(
                                            state = pagerState,
                                            modifier = Modifier.fillMaxSize(),
                                            key = { page -> posts[page].id },
                                            // 5% snap threshold: the 50%
                                            // default felt like work on tall
                                            // phones, where even a tenth of the
                                            // screen is a long way for a thumb
                                            // to travel. A short tween, not the
                                            // default spring, which overshoots
                                            // and reads as a bounce.
                                            flingBehavior = androidx.compose.foundation.pager.PagerDefaults.flingBehavior(
                                                state = pagerState,
                                                snapPositionalThreshold = 0.05f,
                                                snapAnimationSpec = androidx.compose.animation.core.tween(
                                                    durationMillis = 220,
                                                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                                                ),
                                            ),
                                        ) { page ->
                                            renderPost(page)
                                        }
                                        // Drawn after the pager → on top; no pointer
                                        // input of its own, so drags pass through.
                                        FlipBook(
                                            pagerState = pagerState,
                                            pageCount = posts.size,
                                            page = renderPost,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        pendingDelete?.let { target ->
            MochiAlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = stringResource(R.string.feeds_delete_post),
                text = stringResource(R.string.feeds_delete_post_confirm),
                confirmText = stringResource(MochiR.string.common_delete),
                onConfirm = {
                    viewModel.deletePost(target.id)
                    pendingDelete = null
                },
                destructive = true,
                dismissText = stringResource(MochiR.string.common_cancel),
            )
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

        if (pendingUnsubscribe) {
            MochiAlertDialog(
                onDismissRequest = { if (!isUnsubscribing) pendingUnsubscribe = false },
                title = stringResource(R.string.feeds_unsubscribe_confirm),
                text = stringResource(R.string.feeds_unsubscribe_confirm_message),
                confirmText = stringResource(R.string.feeds_unsubscribe),
                onConfirm = { viewModel.unsubscribe() },
                confirmLoading = isUnsubscribing,
                destructive = true,
                dismissText = stringResource(MochiR.string.common_cancel),
                dismissEnabled = !isUnsubscribing,
            )
        }
    }
}

/**
 * Lands the pager on its first post once a refresh the reader asked for ends,
 * [top] having been set as it started. The keyed pager otherwise holds on to
 * the post it was showing - which is what keeps the reader's place when the
 * list changes under them - and leaves the new ones above it out of sight.
 * [refreshing] is a key so that a refresh which changes nothing still spends
 * the request, rather than leaving it for a later change the reader did not
 * ask for.
 */
@Composable
internal fun TopEffect(
    pagerState: PagerState,
    posts: List<Post>,
    refreshing: Boolean,
    top: MutableState<Boolean>,
) {
    LaunchedEffect(posts, refreshing) {
        if (top.value && !refreshing) {
            top.value = false
            pagerState.requestScrollToPage(0)
        }
    }
}

/**
 * Asks for the next page once the reader is within three posts of the end:
 * when they move to another post, or the list grows or reloads. A page that
 * failed is not asked for again on its own, since the failure changes none of
 * these: the reader moves on or taps the retry the last post shows. One page
 * at a time, so a move while [loadingMore] asks nothing.
 */
@Composable
internal fun LoadMoreEffect(
    pagerState: PagerState,
    size: Int,
    hasMore: Boolean,
    loading: Boolean,
    loadingMore: Boolean,
    loadMore: () -> Unit,
) {
    val count by rememberUpdatedState(size)
    val busy by rememberUpdatedState(loadingMore)
    LaunchedEffect(pagerState, hasMore, loading) {
        snapshotFlow { pagerState.currentPage to count }
            .collect { (page, total) ->
                if (hasMore && !loading && !busy && page >= total - 3) loadMore()
            }
    }
}

/** A post's page: the last carries why the next page failed, with a retry. */
@Composable
internal fun PostPage(failure: MochiError?, onRetry: () -> Unit, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Box(modifier = Modifier.weight(1f)) { content() }
        if (failure != null) InlineErrorState(error = failure, onRetry = onRetry)
    }
}

/** The sorts the feed's menu offers: AI only where the server has an AI
 *  account to run it, as on the web. */
internal fun sortOptions(ai: Boolean): List<String> =
    listOfNotNull("ai".takeIf { ai }, "interests", "new", "hot", "top")

/** The sort shown ticked: one saved as AI, with no AI account to run it,
 *  lists in interest order on the server, and shows so. */
internal fun shownSort(sort: String, ai: Boolean): String = if (sort == "ai" && !ai) "interests" else sort

private fun sortLabel(sort: String): Int = when (sort) {
    "ai" -> R.string.feeds_sort_ai
    "interests" -> R.string.feeds_sort_interests
    "new" -> R.string.feeds_sort_new
    "hot" -> R.string.feeds_sort_hot
    else -> R.string.feeds_sort_top
}

// A click with no ripple / press indication. The post card's title and body
// open detail (or the source article) on tap, but shouldn't flash a highlight
// background while doing so — the page is full-bleed content, not a list row.
@Composable
private fun Modifier.noRippleClickable(onClick: () -> Unit): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return clickable(
        interactionSource = interactionSource,
        indication = null,
        onClick = onClick
    )
}

// A post is a "gallery" when its media is the content: no RSS article behind
// it, and at most a caption of text alongside the images/videos.
private const val GALLERY_CAPTION_LIMIT = 200

// What an image tap asks the lightbox to show: the image set, the per-image
// captions aligned with it, and where to start. null = closed.
private data class LightboxRequest(
    val urls: List<Any>,
    val captions: List<String>,
    val index: Int,
    // The post attachment behind each image, aligned with `urls`; empty for
    // an article's hero or an RSS image, which carry no comments slot.
    val attachmentIds: List<String> = emptyList(),
)

// Mosaic tiles shown before the last one collapses into a "+N" overlay.
private const val GALLERY_TILE_LIMIT = 6

// Byline (source/feed name + timestamp) and the compact metadata lines
// (memory, check-in, travelling), shared by the article and gallery layouts.
@Composable
internal fun PostByline(post: Post) {
    // formatTimestamp obeys every timestamp preference (relative / absolute /
    // auto, and the date+time+timezone format).
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val defaultAuthor = stringResource(R.string.feeds_post_default_author)
        val authorName = post.source?.name?.takeIf { it.isNotEmpty() }
            ?: post.feedName.takeIf { it.isNotEmpty() }
            ?: defaultAuthor
        Text(
            text = authorName,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = LocalFormat.current.formatTimestamp(post.created),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    // Memory badge
    post.data?.memory?.let { memory ->
        if (memory.yearsAgo > 0) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = pluralStringResource(
                    R.plurals.feeds_memory_years_ago_today,
                    memory.yearsAgo,
                    LocalFormat.current.formatNumber(memory.yearsAgo)
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium
            )
        }
    }

    // Location info
    post.data?.checkin?.let { checkin ->
        if (checkin.name.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.feeds_location_at, checkin.name),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    post.data?.travelling?.let { travelling ->
        val origin = travelling.origin?.name ?: ""
        val destination = travelling.destination?.name ?: ""
        if (origin.isNotEmpty() || destination.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            val text = when {
                origin.isNotEmpty() && destination.isNotEmpty() ->
                    stringResource(
                        R.string.feeds_travel_arrow,
                        origin,
                        destination
                    )

                origin.isNotEmpty() ->
                    stringResource(R.string.feeds_travel_from, origin)

                else ->
                    stringResource(R.string.feeds_travel_to, destination)
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// Full-page gallery layout: byline on top, a media mosaic filling the space
// down to the action bar, then the caption. Replaces the hero + article
// column when the post's media is its content.
@Composable
private fun GalleryContent(
    post: Post,
    media: List<Attachment>,
    caption: String,
    fallbackFeedId: String,
    onOpenImage: (imageIndex: Int) -> Unit,
    onPlayVideo: (url: Any) -> Unit,
    onOpenPost: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val attachmentFeed = post.feed.ifEmpty { fallbackFeedId }
    // Every consumer - Coil, the video frame decoder, ExoPlayer - resolves a
    // server-relative address itself; one of the app's own goes with a
    // credential, and another host's, such as a source's enclosure, without.
    val fullUrl: (Attachment) -> Any = { attachment ->
        attachmentModel(attachment.url, attachmentAddress("feeds", attachmentFeed, attachment.id)) ?: ""
    }

    // Zero-range verticalScroll (inner column pinned to viewport height) exists
    // only for the nested-scroll handoff to the pager; without it gallery pages
    // are harder to flip.
    BoxWithConstraints(modifier = modifier) {
        val viewportHeight = this.maxHeight
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            Column(
                modifier = Modifier
                    .height(viewportHeight)
                    .fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 4.dp, top = 16.dp)
                ) {
                    PostByline(post)
                }
                // Check-in / travelling map, as the web card shows for located
                // posts. Guards match the detail screen: zero coordinates mean
                // the location carries no mappable point.
                val checkinWithCoordinates = post.data?.checkin?.takeIf { place ->
                    place.lat != 0.0 || place.lon != 0.0
                }
                val travellingWithCoordinates = post.data?.travelling?.takeIf { travelling ->
                    (travelling.origin?.lat != 0.0 || travelling.origin?.lon != 0.0) &&
                        (travelling.destination?.lat != 0.0 || travelling.destination?.lon != 0.0)
                }
                if (checkinWithCoordinates != null || travellingWithCoordinates != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        LocationMapView(
                            checkin = checkinWithCoordinates,
                            origin = travellingWithCoordinates?.origin,
                            destination = travellingWithCoordinates?.destination
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                GalleryMosaic(
                    media = media,
                    tileModel = { attachment ->
                        if (attachment.isVideo) {
                            // No server video-thumbnail route: decode the opening
                            // frame from the video itself (VideoFrameFetcher).
                            videoFrame(fullUrl(attachment))
                        } else {
                            // Mosaic tiles render at up to full screen width, so
                            // prefer the preview variant; previewUrl is absent on
                            // servers that predate it, where the thumbnail chain
                            // keeps working.
                            attachmentModel(attachment.previewUrl ?: attachment.thumbnailUrl, attachmentAddress("feeds", attachmentFeed, attachment.id, "thumbnail")) ?: ""
                        }
                    },
                    // A tile drawn small enough takes the 640px medium.
                    mediumModel = { attachment -> mediumAddress(OwnedAddress.of(attachment.previewUrl)) },
                    onTap = { index ->
                        val attachment = media[index]
                        if (attachment.isVideo) {
                            onPlayVideo(fullUrl(attachment))
                        } else {
                            // The lightbox spans images only, so map the mosaic
                            // index to the attachment's position among the images.
                            onOpenImage(media.take(index + 1).count { it.isImage } - 1)
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                if (caption.isNotEmpty()) {
                    Text(
                        text = caption,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 4.dp, top = 8.dp)
                            .noRippleClickable(onOpenPost),
                    )
                }
                val files = post.attachments.filter { attachment ->
                    !attachment.isImage && !attachment.isVideo
                }
                if (files.isNotEmpty()) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.feeds_attachment_count,
                            files.size,
                            LocalFormat.current.formatNumber(files.size)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 4.dp),
                    )
                }
            }
        }
    }
}

// Count-adaptive fixed templates rather than a measured justified grid: the
// geometry is final on the first frame (no reflow as bitmaps arrive), the
// same layout-stability rule the hero image follows. Full-bleed, 2dp gaps.
@Composable
internal fun GalleryMosaic(
    media: List<Attachment>,
    tileModel: (Attachment) -> Any,
    onTap: (index: Int) -> Unit,
    mediumModel: ((Attachment) -> Any?)? = null,
    modifier: Modifier = Modifier,
) {
    val shown = media.take(GALLERY_TILE_LIMIT)
    val overflow = media.size - shown.size

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val tile: @Composable (Int, Modifier, ContentScale) -> Unit = { index, tileModifier, scale ->
            GalleryTile(
                attachment = shown[index],
                model = tileModel(shown[index]),
                medium = mediumModel?.invoke(shown[index]),
                contentScale = scale,
                more = if (index == shown.lastIndex && overflow > 0) overflow else 0,
                onClick = { onTap(index) },
                modifier = tileModifier,
            )
        }
        when (shown.size) {
            // A lone photo keeps its natural framing; grids crop to fill.
            1 -> tile(0, Modifier.weight(1f).fillMaxWidth(), ContentScale.Fit)
            2 -> {
                tile(0, Modifier.weight(1f).fillMaxWidth(), ContentScale.Crop)
                tile(1, Modifier.weight(1f).fillMaxWidth(), ContentScale.Crop)
            }
            3 -> {
                tile(0, Modifier.weight(3f).fillMaxWidth(), ContentScale.Crop)
                Row(
                    modifier = Modifier.weight(2f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    tile(1, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                    tile(2, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                }
            }
            4 -> {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    tile(0, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                    tile(1, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                }
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    tile(2, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                    tile(3, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                }
            }
            5 -> {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    tile(0, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                    tile(1, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                }
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    tile(2, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                    tile(3, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                }
                tile(4, Modifier.weight(1f).fillMaxWidth(), ContentScale.Crop)
            }
            else -> {
                for (row in 0 until 3) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        tile(row * 2, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                        tile(row * 2 + 1, Modifier.weight(1f).fillMaxHeight(), ContentScale.Crop)
                    }
                }
            }
        }
    }
}

// One mosaic cell: an image thumbnail (layout-stable PostImage) or a decoded
// video frame with a play glyph, with a "+N" overlay on the last tile when
// the post has more media than the mosaic shows.
@Composable
internal fun GalleryTile(
    attachment: Attachment,
    model: Any,
    contentScale: ContentScale,
    more: Int,
    // The image's 640px medium, taken when the tile is drawn small enough.
    medium: Any? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (attachment.isVideo) {
            Box(modifier = Modifier.matchParentSize().background(Color.Black))
            AsyncImage(
                model = model,
                contentDescription = attachment.caption.ifEmpty { attachment.name },
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (more == 0) {
                Icon(
                    imageVector = Icons.Default.PlayCircle,
                    contentDescription = stringResource(MochiR.string.common_play_video),
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(48.dp),
                )
            }
        } else {
            TileVariant(medium = medium, preview = model, modifier = Modifier.fillMaxSize()) { source, fallback ->
                MochiImage(
                    model = source,
                    fallback = fallback,
                    contentDescription = attachment.caption.ifEmpty { attachment.name },
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        // The "+N" overlay owns the last tile's face; the caption is still in
        // the lightbox, the count is nowhere else.
        if (more == 0 && attachment.caption.isNotEmpty()) {
            AttachmentCaptionScrim(
                caption = attachment.caption,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        if (more > 0) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(MochiR.string.media_grid_more_count, LocalFormat.current.formatNumber(more)),
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                )
            }
        }
    }
}

@Composable
internal fun PostCard(
    post: Post,
    fallbackFeedId: String,
    // One avatar address per commenter across the timeline (timelineAvatars).
    avatars: Map<String, OwnedAddress> = emptyMap(),
    // Article og:image resolved by the ViewModel, upgrading the RSS item's
    // (often tiny) thumbnail. Null = not resolved yet, "" = nothing better.
    upgradedRssImage: String?,
    isSaved: Boolean,
    onClick: () -> Unit,
    onComments: () -> Unit,
    onViewComments: () -> Unit,
    onReact: (String) -> Unit,
    onToggleSave: () -> Unit,
    onAddTag: (String) -> Unit,
    onAdjustInterest: (Tag, String) -> Unit,
    canManage: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onFilterTag: ((String) -> Unit)? = null,
    canVote: Boolean = false,
    voting: Boolean = false,
    onVote: (List<Int>) -> Unit = {},
    // The hosted account a post from another network may be boosted from.
    booster: PublishAccount? = null,
    onPin: () -> Unit = {},
    onBoost: () -> Unit = {},
    // Hand the post's address to the share sheet; null where it has none.
    onShare: (() -> Unit)? = null,
) {
    // A post behind a content warning shows its warning until the reader asks
    // for the rest.
    var revealed by rememberSaveable(post.id) { mutableStateOf(false) }
    val hidden = post.warning.isNotEmpty() && !revealed
    // Lightbox open-state. Tapping an image populates this; the lightbox
    // dialog renders above the page. Matches web's per-card image-tap
    // behaviour (open lightbox, not navigate to post detail).
    var lightboxState by remember { mutableStateOf<LightboxRequest?>(null) }
    // Full-screen page, no card chrome; the action row is hoisted below the
    // scrollable area so it stays pinned at the bottom. Hero image: first
    // attachment image, else the RSS preview, shown full-bleed across the top
    // half with the text below.
    val attachmentFeed = post.feed.ifEmpty { fallbackFeedId }
    val attachments = remember(post.attachments, attachmentFeed) {
        addressed(post.attachments, "feeds", attachmentFeed)
    }
    val attachmentImages = remember(attachments) {
        attachments.filter { attachment -> attachment.isImage }
    }
    val otherAttachments = remember(attachments) {
        attachments.filter { attachment -> !attachment.isImage }
    }
    val attachmentImageUrls = remember(attachmentImages, attachmentFeed) {
        attachmentImages.map { att ->
            attachmentModel(att.url, attachmentAddress("feeds", attachmentFeed, att.id)) ?: ""
        }
    }
    val attachmentImageCaptions = remember(attachmentImages) {
        attachmentImages.map { attachment -> attachment.caption }
    }
    val attachmentImageIds = remember(attachmentImages) {
        attachmentImages.map { attachment -> attachment.id }
    }
    val rssImageUrl = articleImage(upgradedRssImage) ?: articleImage(post.data?.rss?.image)
    val heroFromAttachment = attachmentImageUrls.isNotEmpty()
    // Attachment heroes load the preview variant — the half-screen hero doesn't
    // need multi-megabyte originals (the lightbox still gets them). previewUrl
    // is absent on servers that predate it, where the original keeps working.
    val heroUrl = if (heroFromAttachment) {
        attachmentModel(attachmentImages.first().previewUrl, null) ?: attachmentImageUrls.first()
    } else {
        rssImageUrl
    }
    // Gallery posts — the media is the content (no RSS article, at most a
    // caption of text) — take the full-page mosaic layout instead of the
    // hero + article column below.
    val mediaAttachments = remember(attachments) {
        attachments.filter { attachment -> attachment.isImage || attachment.isVideo }
    }
    val captionText = remember(post.body) { stripHtml(post.body).trim() }
    val isGallery = post.data?.rss == null && mediaAttachments.isNotEmpty() &&
        captionText.length <= GALLERY_CAPTION_LIMIT && post.warning.isEmpty()
    // Full-screen playback for a tapped gallery video tile. null = closed.
    var playingVideoUrl by remember { mutableStateOf<Any?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        if (isGallery) {
            GalleryContent(
                post = post,
                media = mediaAttachments,
                caption = captionText,
                fallbackFeedId = fallbackFeedId,
                onOpenImage = { imageIndex ->
                    lightboxState = LightboxRequest(
                        attachmentImageUrls, attachmentImageCaptions, imageIndex, attachmentImageIds
                    )
                },
                onPlayVideo = { url -> playingVideoUrl = url },
                onOpenPost = onClick,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
        if (!isGallery && heroUrl != null && !hidden) {
            // The hero's height is fixed from the first frame (posts carry no
            // image dimensions): half-screen for attachments, often portrait;
            // 16:9 for RSS. Use aspectRatio, not a computed dp height - integer
            // dp arithmetic came out short and Fit letterboxed a pixel line
            // down each side.
            val configuration = LocalConfiguration.current
            val heroModifier = if (heroFromAttachment) {
                Modifier
                    .fillMaxWidth()
                    .height((configuration.screenHeightDp / 2).dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = (configuration.screenHeightDp / 2).dp)
                    .aspectRatio(16f / 9f)
            }
            MochiImage(
                contentScale = ContentScale.Fit,
                model = heroUrl,
                contentDescription = stringResource(R.string.feeds_image_preview),
                alignment = Alignment.TopCenter,
                modifier = heroModifier,
                onClick = {
                    lightboxState = if (heroFromAttachment) {
                        LightboxRequest(attachmentImageUrls, attachmentImageCaptions, 0, attachmentImageIds)
                    } else {
                        LightboxRequest(listOf(heroUrl), emptyList(), 0)
                    }
                },
            )
        }
        // One post = one screen: the inner column is pinned to the viewport
        // height and overflow is ellipsised. The verticalScroll is zero-range,
        // kept only for the nested-scroll handoff to the pager.
        if (!isGallery) BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val viewportHeight = this.maxHeight
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Column(
                    modifier = Modifier
                        .height(viewportHeight)
                        .fillMaxWidth()
                        .padding(
                            start = 16.dp,
                            end = 4.dp,
                            top = if (heroUrl != null) 12.dp else 16.dp,
                        )
                ) {
                    // Title first (RSS posts only), so the byline sits beneath it.
                    // Hoisted out of PostBody — which renders the same line via
                    // PostTitle — so the source/time row can slot in between.
                    val displayTitle = rssDisplayTitle(post)
                    if (displayTitle != null) {
                        PostTitle(
                            title = displayTitle,
                            fontSize = 20.sp,
                            truncated = true,
                            // No internal ripple; the no-indication modifier below
                            // carries the tap-to-open without a highlight background.
                            modifier = Modifier.noRippleClickable(onClick),
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                    }

                    // Byline: source/feed name + timestamp, below the title,
                    // then the compact metadata lines.
                    PostByline(post)

                    // Who wrote a post from another network, who boosted it,
                    // its marks, its warning and what it quotes.
                    PostHeadline(post, modifier = Modifier.padding(top = 8.dp, end = 12.dp))
                    if (post.warning.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        PostWarning(
                            warning = post.warning,
                            revealed = revealed,
                            onToggle = { revealed = !revealed },
                            modifier = Modifier.padding(end = 12.dp),
                        )
                    }
                    if (!hidden) {
                        post.data?.quote?.let { quote ->
                            Spacer(modifier = Modifier.height(8.dp))
                            QuoteCard(quote, modifier = Modifier.padding(end = 12.dp))
                        }
                    }

                    // fillHeight takes the weighted remainder and ellipsises
                    // overflow. passThroughTouches must stay on: the body's
                    // TextView forwards vertical drags to the zero-range
                    // scroll, which hands them to the pager.
                    if (post.body.isNotEmpty() && !hidden) {
                        Spacer(modifier = Modifier.height(8.dp))
                        PostBody(
                            post = post,
                            fillHeight = true,
                            passThroughTouches = true,
                            // Title is rendered above the byline, not inside the body.
                            includeTitle = false,
                            // Drop the trailing RSS link from the card preview.
                            stripTrailingLink = true,
                            // The TextView passes touches through, so a tap
                            // never reaches onClick on its own; the no-ripple
                            // clickable carries it while drags still flow to
                            // the pager.
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .noRippleClickable(onClick),
                            onClick = onClick
                        )
                    }

                    if (!hidden) {
                        post.data?.media?.takeIf { it.isNotEmpty() }?.let { media ->
                            Spacer(modifier = Modifier.height(8.dp))
                            PostMediaGrid(media = media, sensitive = post.sensitive != 0, modifier = Modifier.padding(end = 12.dp))
                        }
                        post.data?.poll?.let { poll ->
                            Spacer(modifier = Modifier.height(8.dp))
                            PostPollView(
                                poll = poll,
                                voted = post.voted,
                                canVote = canVote,
                                busy = voting,
                                onVote = onVote,
                                modifier = Modifier.padding(end = 12.dp),
                            )
                        }
                    }

                    // Remaining attachment images (the first is the hero on top).
                    // Indices are kept aligned to the full list so the lightbox still
                    // spans every image.
                    val gridStartIndex = if (heroFromAttachment) 1 else 0
                    val gridImages = attachmentImages.drop(gridStartIndex).takeIf { !hidden }.orEmpty()
                    if (gridImages.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        MediaGrid(
                            urls = attachmentImageUrls.drop(gridStartIndex),
                            thumbnailUrls = gridImages.map { att ->
                                attachmentModel(att.previewUrl ?: att.thumbnailUrl, attachmentAddress("feeds", attachmentFeed, att.id, "thumbnail")) ?: ""
                            },
                            mediumUrls = gridImages.map { att -> mediumAddress(OwnedAddress.of(att.previewUrl)) },
                            contentDescriptions = gridImages.map { it.caption.ifEmpty { it.name } },
                            captions = gridImages.map { it.caption },
                            onClick = { index ->
                                lightboxState = LightboxRequest(
                                    attachmentImageUrls,
                                    attachmentImageCaptions,
                                    index + gridStartIndex,
                                    attachmentImageIds
                                )
                            }
                        )
                    }
                    if (otherAttachments.isNotEmpty() && !hidden) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = pluralStringResource(
                                R.plurals.feeds_attachment_count,
                                otherAttachments.size,
                                LocalFormat.current.formatNumber(otherAttachments.size)
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    // RSS preview image — only when it isn't already the hero on top.
                    // Fixed 16:9 region for the same no-layout-shift reason as the
                    // hero. Tapping opens the lightbox (web parity).
                    if (rssImageUrl != null && rssImageUrl != heroUrl && !hidden) {
                        Spacer(modifier = Modifier.height(8.dp))
                        MochiImage(
                            contentScale = ContentScale.Fit,
                            model = rssImageUrl,
                            contentDescription = stringResource(R.string.feeds_image_preview),
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(8.dp)),
                            shape = RoundedCornerShape(8.dp),
                            onClick = { lightboxState = LightboxRequest(listOf(rssImageUrl), emptyList(), 0) },
                        )
                    }
                }
            }
        }

        // Where the post's copies on other networks stand, for its writer,
        // outside the page content so a gallery post shows it too.
        PostPublishing(post, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))

        // Comments sit outside the page content, above the action bar, so a
        // gallery post shows them too and the viewport-height column cannot
        // clip them.
        PostCommentsPreview(
            post = post,
            fallbackFeedId = fallbackFeedId,
            onViewComments = onViewComments,
            avatars = avatars,
        )

        // Bottom action bar: react, tag, comment, save. Lives outside the
        // flipping page content so it stays pinned at the screen bottom and
        // simply reflects the current post, rather than scrolling with the card.
        PostActionBar(
            post = post,
            isSaved = isSaved,
            canManage = canManage,
            onReact = onReact,
            onComments = onComments,
            onToggleSave = onToggleSave,
            onAddTag = onAddTag,
            onAdjustInterest = onAdjustInterest,
            onEdit = onEdit,
            onDelete = onDelete,
            onFilterTag = onFilterTag,
            pinned = post.pinned > 0,
            boost = booster?.let { account -> if (boostedFrom(post, account)) null else account.identifier },
            boosted = booster != null && boostedFrom(post, booster),
            onPin = onPin,
            onBoost = onBoost,
            onShare = onShare,
        )
    }

    lightboxState?.let { request ->
        // The list card previews comments rather than hosting the thread, so
        // the lightbox panel previews the image's comments the same way and
        // hands off to the post for the rest - reading, replying, writing.
        val slot = request.attachmentIds.isNotEmpty()
        LightboxScreen(
            images = request.urls,
            initialIndex = request.index,
            onDismiss = { lightboxState = null },
            captions = request.captions,
            commentCount = if (slot) { { index ->
                request.attachmentIds.getOrNull(index)?.let { id ->
                    countComments(post.comments.filter { it.anchor == id })
                } ?: 0
            } } else null,
            comments = if (slot) { { index ->
                val id = request.attachmentIds.getOrNull(index)
                if (id != null) {
                    LightboxCommentsPreview(
                        post = post,
                        avatars = avatars,
                        attachmentId = id,
                        commentFeedId = post.feedFingerprint.ifEmpty { post.feed }.ifEmpty { fallbackFeedId },
                        onViewPost = {
                            lightboxState = null
                            onViewComments()
                        },
                    )
                }
            } } else null,
        )
    }

    // Full-screen playback for gallery video tiles, matching the attachment
    // gallery's player dialog.
    playingVideoUrl?.let { url ->
        Dialog(
            onDismissRequest = { playingVideoUrl = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(Color.Black),
            ) {
                if (url is OwnedAddress) {
                    VideoPlayer(address = url, modifier = Modifier.fillMaxSize())
                } else {
                    VideoPlayer(url = url.toString(), modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

/**
 * Inline comments preview for a feed page: up to three top-level comments,
 * newest first, each a single compact line, then a "N more comments" link.
 * Editing, deleting and replies live on the post detail screen.
 *
 * @param post the post whose comments are previewed.
 * @param fallbackFeedId feed to attribute the comments to when the post names
 *   neither a fingerprint nor a feed.
 * @param onViewComments opens the post with its comments expanded.
 */
@Composable
internal fun PostCommentsPreview(
    post: Post,
    fallbackFeedId: String,
    onViewComments: () -> Unit,
    avatars: Map<String, OwnedAddress> = emptyMap(),
) {
    if (post.comments.isEmpty()) return

    val previewLimit = 3
    val previewed = post.comments.take(previewLimit)
    val remaining = post.comments.size - previewed.size
    val commentFeedId = post.feedFingerprint
        .ifEmpty { post.feed }
        .ifEmpty { fallbackFeedId }

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 8.dp)
    ) {
        for (comment in previewed) {
            // Tapping a comment opens the post (detail or the source article)
            // with its comments expanded — no ripple, matching the title and body.
            CommentPreviewRow(
                comment = comment,
                commentFeedId = commentFeedId,
                postId = post.id,
                avatars = avatars,
                modifier = Modifier
                    .fillMaxWidth()
                    .noRippleClickable(onViewComments),
            )
        }
        if (remaining > 0) {
            Text(
                text = pluralStringResource(
                    R.plurals.feeds_view_more_comments,
                    remaining,
                    LocalFormat.current.formatNumber(remaining)
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
                // "N more comments" opens the post with its comments to read the
                // whole thread (the comment icon is for composing, not viewing).
                modifier = Modifier.clickable(onClick = onViewComments)
            )
        }
    }
}

// The tag the posts are filtered by, and the way back to every post: the web's
// "Filtered by tag:" pill.
@Composable
internal fun TagFilter(tag: String, onClear: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.feeds_filtered_by_tag),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(8.dp))
        InputChip(
            selected = true,
            onClick = onClear,
            label = { Text(tag) },
            trailingIcon = {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.feeds_clear),
                    modifier = Modifier.size(InputChipDefaults.IconSize)
                )
            }
        )
    }
}

// Bottom action bar: reaction bar, then tag / comment / save buttons. Lives
// outside the flipping page content so it stays pinned at the screen bottom and
// simply reflects whichever post is current (updating on swipe-commit), rather
// than flipping or scrolling along with the card.
@Composable
internal fun PostActionBar(
    post: Post,
    isSaved: Boolean,
    canManage: Boolean,
    onReact: (String) -> Unit,
    onComments: () -> Unit,
    onToggleSave: () -> Unit,
    onAddTag: (String) -> Unit,
    onAdjustInterest: (Tag, String) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onFilterTag: ((String) -> Unit)? = null,
    pinned: Boolean = false,
    // The hosted account a boost would be made from, while the post is not
    // boosted; [boosted] once it is. Neither for a post of this feed's own.
    boost: String? = null,
    boosted: Boolean = false,
    onPin: () -> Unit = {},
    onBoost: () -> Unit = {},
    onShare: (() -> Unit)? = null,
) {
    var more by remember { mutableStateOf(false) }
    val copies = openable(post.copies)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ReactionBar(
            reactions = toReactionCounts(post.reactions, post.myReaction),
            onReact = onReact,
            onRemoveReaction = { onReact("none") },
            currentReaction = currentReactionType(post.myReaction),
        )
        // The reaction add button is a filled circle, so its padding sits inside
        // the background; this spacer makes the gap to the tag match the gaps
        // between the borderless icons (≈16dp everywhere).
        Spacer(modifier = Modifier.width(8.dp))
        PostBoosts(post.boosts, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        PostTagsButton(
            tags = post.tags,
            onAddTag = onAddTag,
            onAdjustInterest = onAdjustInterest,
            horizontalPadding = 8.dp,
            iconSize = 24.dp,
            onFilter = onFilterTag,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onComments)
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            val hasComments = post.comments.isNotEmpty()
            val commentColor = MaterialTheme.colorScheme.onSurfaceVariant
            Icon(
                if (hasComments) Icons.Filled.ChatBubble else Icons.Default.ChatBubbleOutline,
                contentDescription = stringResource(R.string.feeds_comments),
                modifier = Modifier.size(24.dp),
                tint = commentColor
            )
            if (hasComments) {
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = LocalFormat.current.formatNumber(countComments(post.comments)),
                    style = MaterialTheme.typography.labelMedium,
                    color = commentColor
                )
            }
        }
        // After Comment, as on the web, where each comment has its own Share.
        if (onShare != null) {
            Icon(
                Icons.Outlined.Share,
                contentDescription = stringResource(MochiR.string.share_title),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onShare)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            if (isSaved) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
            contentDescription = stringResource(
                if (isSaved) R.string.feeds_saved_remove else R.string.feeds_saved_save
            ),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggleSave)
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // Flexible space pushes the manager actions to the right edge, keeping
        // the react / tag / comment / save group left-aligned and adjacent.
        Spacer(modifier = Modifier.weight(1f))
        // Edit / delete — managers only — styled like the comment and save
        // icons above, sitting at the right end of the bar.
        if (canManage) {
            Icon(
                Icons.Default.Edit,
                contentDescription = stringResource(MochiR.string.common_edit),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onEdit)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Icon(
                Icons.Default.Delete,
                contentDescription = stringResource(MochiR.string.common_delete),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // Pinning and a boost of a post from another network for managers, and
        // the post's copies on other networks for every reader.
        if (canManage || copies.isNotEmpty()) {
            Box {
                Icon(
                    Icons.Default.MoreHoriz,
                    contentDescription = stringResource(MochiR.string.common_more_options),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { more = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                MochiDropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    if (canManage) {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(if (pinned) R.string.feeds_unpin_post else R.string.feeds_pin_post)) },
                            leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                            onClick = {
                                more = false
                                onPin()
                            },
                        )
                        if (boost != null || boosted) {
                            MochiDropdownMenuItem(
                                text = {
                                    Text(
                                        if (boosted) stringResource(R.string.feeds_take_boost_back)
                                        else stringResource(R.string.feeds_boost_from, boost.orEmpty())
                                    )
                                },
                                leadingIcon = { Icon(Icons.Outlined.Repeat, contentDescription = null) },
                                onClick = {
                                    more = false
                                    onBoost()
                                },
                            )
                        }
                    }
                    CopyItems(copies, onDismiss = { more = false })
                }
            }
        }
    }
}

private fun bannerContentHash(content: String): String {
    var hash = 5381
    for (c in content) hash += (hash shl 5) + c.code
    return Integer.toHexString(hash)
}

/**
 * The feed [feed] names among [feeds], those the user holds, owned or
 * subscribed, as the drawer lists them; null for a feed only browsed. Only a
 * held feed goes on the home screen, as only those are kept in step with the
 * list.
 */
internal fun heldFeed(feeds: List<Feed>, feed: String): Feed? =
    feeds.firstOrNull { held -> held.id == feed || (held.fingerprint.isNotEmpty() && held.fingerprint == feed) }

/**
 * Dismissible feed banner; dismissal is stored per feed keyed by a content
 * hash, so changed text reappears.
 */
@Composable
private fun FeedBanner(banner: String, feedId: String) {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("feeds_banner_dismissed", Context.MODE_PRIVATE)
    }
    val prefKey = remember(feedId) { "feed_$feedId" }
    val contentHash = remember(banner) { bannerContentHash(banner) }
    var dismissed by remember(prefKey, contentHash) {
        mutableStateOf(prefs.getString(prefKey, null) == contentHash)
    }
    if (dismissed) return

    MochiCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HtmlContent(html = banner, modifier = Modifier.weight(1f))
            MochiIconButton(
                onClick = {
                    prefs.edit { putString(prefKey, contentHash) }
                    dismissed = true
                },
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.feeds_banner_dismiss),
                )
            }
        }
    }
}

@Composable
private fun CommentPreviewRow(
    comment: Comment,
    commentFeedId: String,
    postId: String,
    avatars: Map<String, OwnedAddress>,
    modifier: Modifier = Modifier,
) {
    val anonymous = stringResource(R.string.feeds_anonymous)
    val displayName = comment.name.ifEmpty { anonymous }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        EntityAvatar(
            name = displayName,
            src = avatars[comment.authorId] ?: commentAvatar(commentFeedId, postId, comment.id),
            seed = comment.authorId.ifEmpty { displayName },
            size = 20.dp,
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = displayName,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        // An anchor no segment can carry has no thumbnail.
        val anchor = if (comment.anchor.isNotEmpty()) attachmentAddress("feeds", commentFeedId, comment.anchor, "thumbnail") else null
        if (anchor != null) {
            // The image this comment is about, small, so the preview says so.
            Spacer(modifier = Modifier.width(6.dp))
            MochiImage(
                model = anchor,
                contentDescription = stringResource(MochiR.string.comment_anchor_default),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(16.dp)
                    .clip(RoundedCornerShape(3.dp)),
                shape = RoundedCornerShape(3.dp),
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = stripHtml(comment.text),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.width(6.dp))
        // The reader's comment the feed's owner never answered says so in
        // place of its time; the post's page sends it again.
        if (comment.pending) {
            Text(
                text = stringResource(R.string.feeds_comment_not_sent),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            Text(
                text = LocalFormat.current.formatRelativeTime(comment.created),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LightboxCommentsPreview(
    post: Post,
    avatars: Map<String, OwnedAddress>,
    attachmentId: String,
    commentFeedId: String,
    onViewPost: () -> Unit,
) {
    val anchored = post.comments.filter { it.anchor == attachmentId }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (anchored.isEmpty()) {
            Text(
                text = stringResource(MochiR.string.lightbox_comments_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (comment in anchored.take(3)) {
            CommentPreviewRow(
                comment = comment,
                commentFeedId = commentFeedId,
                postId = post.id,
                avatars = avatars,
                modifier = Modifier.fillMaxWidth().noRippleClickable(onViewPost),
            )
        }
        MochiTextButton(onClick = onViewPost) {
            Text(stringResource(R.string.feeds_view_post))
        }
    }
}
