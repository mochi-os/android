// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.page

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.messageOrFallback
import org.mochios.android.api.toMochiError
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.ui.components.RssRevokeDialog
import org.mochios.android.ui.components.EmptyState
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.ForgetGone
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.rememberCopier
import org.mochios.android.share.ShareSheet
import org.mochios.wikis.R
import org.mochios.wikis.model.WikiInfo
import org.mochios.wikis.model.WikiPage
import org.mochios.wikis.model.WikiPermissions
import org.mochios.wikis.navigation.WikisApp
import org.mochios.wikis.navigation.openWikis
import org.mochios.wikis.ui.components.LocalWikiContext
import org.mochios.wikis.ui.components.MarkdownContent
import org.mochios.wikis.ui.components.TagManager
import org.mochios.wikis.ui.components.TocHeading
import org.mochios.wikis.ui.components.WikiContextValue
import org.mochios.wikis.ui.components.WikiDrawerViewModel
import org.mochios.wikis.ui.components.WikiNavDrawer
import org.mochios.wikis.ui.dialog.RenamePageDialog
import org.mochios.wikis.ui.router.RememberWikiPage
import org.mochios.wikis.ui.router.WIKIS_FEATURE
import org.mochios.wikis.ui.router.forgetWiki
import org.mochios.wikis.ui.router.wikiNames
import org.mochios.android.R as MochiR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageViewScreen(
    navController: NavController,
    viewModel: PageViewModel = hiltViewModel(),
    drawerViewModel: WikiDrawerViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val copier = rememberCopier()
    val clipboardLabelRss = stringResource(R.string.wikis_pageview_clipboard_label_rss)
    val rssCopiedMsg = stringResource(R.string.wikis_pageview_rss_copied)
    val rssCopiedNewMsg = stringResource(R.string.wikis_rss_copied_new)
    val rssExistsMsg = stringResource(R.string.wikis_rss_exists)
    val rssReplaceLabel = stringResource(R.string.wikis_rss_replace)
    val deletedMsg = stringResource(R.string.wikis_delete_page_success)
    val renamedMsg = stringResource(R.string.wikis_rename_page_success)
    val rssRevokedMsg = stringResource(MochiR.string.rss_revoked)

    // Declared ahead of the event collector below, which closes the dialog when
    // the delete it confirmed comes back.
    var showDeleteDialog by remember { mutableStateOf(false) }

    // A page reached through a redirect moves to its own address, so what is
    // done here reaches the page shown rather than its old name.
    LaunchedEffect(state.page?.slug) {
        navController.openCanonical(viewModel.wikiId, viewModel.slug, state.page?.slug)
    }

    // The page WikisRouter opens at the next launch, if this is the wiki
    // picked.
    RememberWikiPage(viewModel.wikiId, viewModel.slug, wikiNames(state.wiki))

    // A wiki that no longer answers is not opened at the next launch, nor is
    // its page; one the router reopened gives way to the wiki list at once,
    // as Feeds and Forums give way to theirs.
    val wikiMissing = state.error is MochiError.NotFoundError && state.wiki == null
    LaunchedEffect(wikiMissing) {
        if (wikiMissing) forgetWiki(context, viewModel.wikiId, null)
    }
    ForgetGone(
        feature = WIKIS_FEATURE,
        id = viewModel.wikiId,
        missing = wikiMissing,
        names = { wikiNames(state.wiki) },
        onAll = { navController.openWikis() },
    )

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                viewModel.onScreenPaused()
            } else if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onScreenResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Side-effect events from the ViewModel (clipboard, error toast). Each
    // snackbar is shown from its own coroutine: showSnackbar waits until the
    // snackbar has gone, and the collector would hold every later event
    // (a delete's, a copied feed address) that long.
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is PageViewEvent.CopyRssUrl -> {
                    copier.copy(
                        event.url,
                        label = clipboardLabelRss,
                        message = if (event.replaced) rssCopiedNewMsg else rssCopiedMsg,
                        always = event.replaced,
                    )
                }
                is PageViewEvent.RssExists -> launch {
                    // Replacing retires the URL already handed out, so it takes
                    // a deliberate tap rather than happening silently.
                    val chose = snackbar.showSnackbar(
                        message = rssExistsMsg,
                        actionLabel = rssReplaceLabel,
                        duration = SnackbarDuration.Long,
                    )
                    if (chose == SnackbarResult.ActionPerformed) {
                        viewModel.copyRssUrl(event.mode, regenerate = true)
                    }
                }
                is PageViewEvent.RssRevoked -> launch { snackbar.showSnackbar(rssRevokedMsg) }
                is PageViewEvent.ShowError -> launch {
                    snackbar.showSnackbar(event.error.userMessage())
                }
                is PageViewEvent.Notice -> {
                    val text = resources.getString(event.messageRes, *event.args.toTypedArray())
                    launch { snackbar.showSnackbar(event.error?.messageOrFallback(text) ?: text) }
                }
                PageViewEvent.Deleted -> {
                    showDeleteDialog = false
                    // A toast, not the snackbar: this screen is on its way out
                    // and would take a snackbar of its own down with it.
                    Toast.makeText(context, deletedMsg, Toast.LENGTH_SHORT).show()
                    // This screen goes with the page it was showing, so Back
                    // cannot return to it. Popping to the wiki-home route would
                    // leave it standing: WikiHomeScreen pops itself as soon as
                    // it has resolved the home page, so it is never on the stack.
                    navController.navigate(WikisApp.wikiHome(viewModel.wikiId)) {
                        popUpTo(WikisApp.PAGE_VIEW) { inclusive = true }
                    }
                }
            }
        }
    }

    val wikiInfo = state.wiki
    val title = state.page?.title?.takeIf { it.isNotBlank() }
        ?: viewModel.slug.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.wikis_pageview_title_fallback)

    var menuExpanded by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var unsubscribeDialogOpen by remember { mutableStateOf(false) }
    var revokeRssOpen by remember { mutableStateOf(false) }
    var isUnsubscribing by remember { mutableStateOf(false) }

    val canUnsubscribe = wikiInfo?.source?.isNotBlank() == true
    val wikis by viewModel.wikis.collectAsState()
    // Only a wiki the user holds goes on the home screen, as only those are
    // kept in step with the list.
    val held = wikis.firstOrNull { wiki -> wiki.id == viewModel.wikiId || wiki.fingerprint == viewModel.wikiId }

    // A placeholder WikiInfo stands in until the real one loads: the markdown
    // attachment-URL helper needs only wikiId + serverUrl.
    val wikiContext = remember(viewModel.wikiId, viewModel.serverUrl, wikiInfo, state.permissions) {
        WikiContextValue(
            wikiId = viewModel.wikiId,
            info = wikiInfo ?: WikiInfo(id = viewModel.wikiId),
            permissions = state.permissions,
            serverUrl = viewModel.serverUrl,
        )
    }

    val drawerState = rememberDrawerState(DrawerValue.Closed)

    // The nav icon is the drawer's only when there is nothing to go back to
    // inside this wiki. Entering a wiki lands on its home page directly on
    // top of the wiki list (WikiHomeScreen pops itself), so a previous entry
    // that is the list — or no previous entry at all, on a deep link — means
    // this page is the wiki's root and the back arrow would only leave it.
    val atWikiRoot = remember(navController.previousBackStackEntry) {
        val previous = navController.previousBackStackEntry?.destination?.route
        previous == null || previous == WikisApp.HOME
    }

    WikiNavDrawer(
        navController = navController,
        wikiId = viewModel.wikiId,
        drawerState = drawerState,
        viewModel = drawerViewModel,
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        if (atWikiRoot) {
                            MochiIconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = stringResource(R.string.wikis_open_sidebar),
                                )
                            }
                        } else {
                            MochiIconButton(onClick = { navController.popBackStack() }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(MochiR.string.common_back),
                                )
                            }
                        }
                    },
                    actions = {
                        MochiIconButton(
                            onClick = {
                                navController.navigate(WikisApp.search(viewModel.wikiId))
                            }
                        ) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = stringResource(R.string.wikis_page_action_search),
                            )
                        }
                        Box {
                            MochiIconButton(onClick = { menuExpanded = true }) {
                                Icon(
                                    Icons.Default.MoreHoriz,
                                    contentDescription = stringResource(R.string.wikis_pageview_page_actions),
                                )
                            }
                            PageOverflowMenu(
                                expanded = menuExpanded,
                                onDismiss = { menuExpanded = false },
                                permissions = state.permissions,
                                commentCount = state.commentCount,
                                canUnsubscribe = canUnsubscribe,
                                shortcut = held?.let { wiki ->
                                    pageShortcut(
                                        wikiId = viewModel.wikiId,
                                        wikiName = wiki.name,
                                        home = state.wiki?.home,
                                        slug = viewModel.slug,
                                        title = state.page?.title.orEmpty(),
                                    )
                                },
                                onEdit = {
                                    menuExpanded = false
                                    navController.navigate(
                                        WikisApp.pageEdit(viewModel.wikiId, viewModel.slug)
                                    )
                                },
                                onRename = {
                                    menuExpanded = false
                                    showRenameDialog = true
                                },
                                onHistory = {
                                    menuExpanded = false
                                    navController.navigate(
                                        WikisApp.pageHistory(viewModel.wikiId, viewModel.slug)
                                    )
                                },
                                onComments = {
                                    menuExpanded = false
                                    navController.navigate(
                                        WikisApp.comments(viewModel.wikiId, viewModel.slug)
                                    )
                                },
                                onDelete = {
                                    menuExpanded = false
                                    showDeleteDialog = true
                                },
                                onTags = {
                                    menuExpanded = false
                                    navController.navigate(WikisApp.tags(viewModel.wikiId))
                                },
                                onChanges = {
                                    menuExpanded = false
                                    navController.navigate(WikisApp.changes(viewModel.wikiId))
                                },
                                onNewPage = {
                                    menuExpanded = false
                                    navController.navigate(WikisApp.newPage(viewModel.wikiId))
                                },
                                onSettings = {
                                    menuExpanded = false
                                    navController.navigate(WikisApp.settings(viewModel.wikiId))
                                },
                                onShare = {
                                    menuExpanded = false
                                    viewModel.shareWiki()
                                },
                                // Anyone reading the page may share it.
                                onSharePage = if (state.page != null) {
                                    {
                                        menuExpanded = false
                                        viewModel.sharePage()
                                    }
                                } else {
                                    null
                                },
                                onUnsubscribe = {
                                    menuExpanded = false
                                    unsubscribeDialogOpen = true
                                },
                                onRssCopy = { mode ->
                                    menuExpanded = false
                                    viewModel.copyRssUrl(mode)
                                },
                                onRssRevoke = {
                                    menuExpanded = false
                                    revokeRssOpen = true
                                },
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            },
        ) { padding ->
            CompositionLocalProvider(LocalWikiContext provides wikiContext) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                ) {
                    when {
                        state.isLoading && state.page == null && !state.notFound -> {
                            PageSkeleton()
                        }
                        state.notFound -> {
                            PageNotFoundBody(
                                slug = viewModel.slug,
                                permissions = state.permissions,
                                onCreate = {
                                    // The page does not exist yet, so this is a
                                    // creation, not an edit - pageEdit would
                                    // try to load it and land on "not found".
                                    // The slug rides along so the editor opens
                                    // ready to write the page the reader asked
                                    // for.
                                    navController.navigate(
                                        WikisApp.newPage(viewModel.wikiId, viewModel.slug)
                                    ) {
                                        // Drop the empty page behind us. It
                                        // cannot be refreshed into the saved one
                                        // - a reused entry replays the state it
                                        // was left in - so leaving it would put
                                        // "page not found" behind a page that
                                        // now exists.
                                        popUpTo(WikisApp.PAGE_VIEW) { inclusive = true }
                                    }
                                },
                            )
                        }
                        state.error != null && state.page == null -> {
                            ErrorState(
                                error = state.error!!,
                                onRetry = { viewModel.loadPage() },
                            )
                        }
                        state.page != null -> {
                            PageBody(
                                page = state.page!!,
                                canEdit = state.permissions.edit,
                                missingLinks = state.missingLinks,
                                onInternalLink = { slug ->
                                    navController.navigate(
                                        WikisApp.pageView(viewModel.wikiId, slug)
                                    )
                                },
                                onTagTap = { tag ->
                                    navController.navigate(
                                        WikisApp.tagPages(viewModel.wikiId, tag)
                                    )
                                },
                                onTagAdd = viewModel::addTag,
                                onTagRemove = viewModel::removeTag,
                            )
                        }
                    }
                }
            }
        }
    }

    if (revokeRssOpen) {
        RssRevokeDialog(
            onConfirm = {
                revokeRssOpen = false
                viewModel.revokeRssToken()
            },
            onDismiss = { revokeRssOpen = false },
        )
    }

    if (unsubscribeDialogOpen) {
        MochiAlertDialog(
            onDismissRequest = { if (!isUnsubscribing) unsubscribeDialogOpen = false },
            title = stringResource(R.string.wikis_unsubscribe_confirm_title),
            text = stringResource(
                R.string.wikis_unsubscribe_confirm_message,
                state.wiki?.name ?: "",
            ),
            confirmText = if (isUnsubscribing) stringResource(R.string.wikis_unsubscribing)
                else stringResource(R.string.wikis_unsubscribe_action),
            onConfirm = {
                isUnsubscribing = true
                scope.launch {
                    try {
                        viewModel.unsubscribe()
                        forgetWiki(context, viewModel.wikiId, state.wiki)
                        snackbar.showSnackbar(
                            resources.getString(R.string.wikis_unsubscribe_success)
                        )
                        unsubscribeDialogOpen = false
                        navController.popBackStack(WikisApp.HOME, inclusive = false)
                    } catch (e: Exception) {
                        // `e.message` is the raw exception text - an HTTP status
                        // line or an OkHttp socket message, in English and often
                        // meaningless. toMochiError().userMessage() is the
                        // localised message the server sent, which every other
                        // failure path in this app already shows.
                        snackbar.showSnackbar(e.toMochiError().userMessage())
                    } finally {
                        isUnsubscribing = false
                    }
                }
            },
            confirmEnabled = !isUnsubscribing,
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
            onDismiss = { unsubscribeDialogOpen = false },
            dismissEnabled = !isUnsubscribing,
        )
    }

    ShareSheet(viewModel.shares)

    if (showDeleteDialog) {
        // A confirmation is a question, not a place: it asks over the page the
        // reader is already on, rather than sending them to a screen of its own.
        MochiAlertDialog(
            onDismissRequest = { if (!state.isDeleting) showDeleteDialog = false },
            title = stringResource(R.string.wikis_delete_page_title),
            text = stringResource(
                R.string.wikis_delete_page_message,
                // The slug names the page too, so a reader with two similarly
                // titled pages can tell which one they are about to lose.
                state.page?.title?.takeIf { it.isNotBlank() } ?: viewModel.slug,
                viewModel.slug,
            ),
            confirmText = stringResource(R.string.wikis_delete_page_confirm),
            onConfirm = { viewModel.delete() },
            confirmLoading = state.isDeleting,
            destructive = true,
            dismissText = stringResource(R.string.wikis_delete_page_cancel),
            dismissEnabled = !state.isDeleting,
        )
    }

    // Rename-page dialog. Self-contained: it runs the rename mutation via the
    // repository and reports back so we can navigate to the new slug and toast
    // how many pages/links were updated (mirrors the web rename-page toast).
    RenamePageDialog(
        open = showRenameDialog,
        wikiId = viewModel.wikiId,
        currentSlug = viewModel.slug,
        onDismiss = { showRenameDialog = false },
        onRenamed = { newSlug, _, _ ->
            showRenameDialog = false
            // A toast, not the snackbar: this screen goes with the old name and
            // would take a snackbar of its own down with it.
            Toast.makeText(context, renamedMsg, Toast.LENGTH_SHORT).show()
            navController.openRenamed(viewModel.wikiId, viewModel.slug, newSlug)
        },
    )
}

/**
 * Replaces page [renamed] of wiki [wikiId] with the page under its new name
 * [slug]. The old entry's view model holds the old name and nothing refreshes
 * it, so left on the stack Back would return to a page whose every action
 * answers "not found".
 */
internal fun NavController.openRenamed(wikiId: String, renamed: String, slug: String) {
    navigate(WikisApp.pageView(wikiId, slug)) {
        popUpTo(WikisApp.pageView(wikiId, renamed)) { inclusive = true }
    }
}

@Composable
private fun PageBody(
    page: WikiPage,
    canEdit: Boolean,
    missingLinks: List<String>,
    onInternalLink: (slug: String) -> Unit,
    onTagTap: (tag: String) -> Unit,
    onTagAdd: (tag: String) -> Unit,
    onTagRemove: (tag: String) -> Unit,
) {
    val headings = remember { mutableStateOf(emptyList<TocHeading>()) }
    val scrollState = rememberScrollState()
    val tocScope = rememberCoroutineScope()
    // headingId -> Y as measured inside MarkdownContent, relative to its own
    // top. Add `markdownOffsetY` to get outer-scroll coordinates.
    var headingPositions by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    // Y offset of MarkdownContent inside the outer scrolling Column.
    // Captured via `onGloballyPositioned` on the wrapper so we can shift
    // `headingPositions` into the outer scroll's coordinate system before
    // comparing them against `scrollState.value`.
    var markdownOffsetY by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val activationOffsetPx = with(density) { 120.dp.toPx() }.toInt()

    // Derive the active heading from current scroll position. Matches the
    // web's algorithm: pick the heading whose top is just above
    // (scrollValue + activationOffset); fall back to the first heading
    // when the user is above all of them.
    val activeId by remember(activationOffsetPx) {
        derivedStateOf {
            computeActiveHeading(
                headings = headings.value,
                positions = headingPositions.mapValues { entry -> entry.value + markdownOffsetY },
                scrollY = scrollState.value,
                activationOffsetPx = activationOffsetPx,
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // One heading gives nothing to jump between, so the contents need two.
        if (headings.value.size > 1) {
            TableOfContents(
                headings = headings.value,
                activeId = activeId,
                onHeadingTap = { id ->
                    headingPositions[id]?.let { y ->
                        tocScope.launch {
                            scrollState.animateScrollTo(y + markdownOffsetY)
                        }
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
        }

        // The wrapper captures MarkdownContent's Y inside the outer
        // verticalScroll Column so the per-heading positions reported
        // *within* MarkdownContent can be shifted into outer-scroll
        // coordinates before comparing them against `scrollState.value`.
        Box(
            modifier = Modifier.onGloballyPositioned { coords ->
                val parentY = coords.positionInParent().y.toInt()
                if (parentY != markdownOffsetY) markdownOffsetY = parentY
            }
        ) {
            MarkdownContent(
                content = page.content,
                missingLinks = missingLinks,
                onHeadingsExtracted = { headings.value = it },
                onHeadingPositions = { positions -> headingPositions = positions },
                onInternalLink = onInternalLink,
            )
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(12.dp))

        PageFooter(
            page = page,
            canEdit = canEdit,
            onTagTap = onTagTap,
            onTagAdd = onTagAdd,
            onTagRemove = onTagRemove,
        )
    }
}

/**
 * Active TOC heading: the last one whose top is at or above `scrollY +
 * activation`, falling back to the first.
 */
internal fun computeActiveHeading(
    headings: List<TocHeading>,
    positions: Map<String, Int>,
    scrollY: Int,
    activationOffsetPx: Int,
): String? {
    if (headings.isEmpty()) return null
    val threshold = scrollY + activationOffsetPx
    var current: String? = headings.firstOrNull()?.id
    for (h in headings) {
        val y = positions[h.id] ?: continue
        if (y <= threshold) {
            current = h.id
        } else {
            break
        }
    }
    return current
}

@Composable
private fun PageFooter(
    page: WikiPage,
    canEdit: Boolean,
    onTagTap: (tag: String) -> Unit,
    onTagAdd: (tag: String) -> Unit,
    onTagRemove: (tag: String) -> Unit,
) {
    Surface(
        tonalElevation = 1.dp,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            TagManager(
                tags = page.tags,
                canEdit = canEdit,
                onTagClick = onTagTap,
                onAdd = onTagAdd,
                onRemove = onTagRemove,
            )

            Spacer(Modifier.height(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        text = stringResource(R.string.wikis_pageview_version, page.version.toString()),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                Text(
                    text = stringResource(
                        R.string.wikis_pageview_updated,
                        LocalFormat.current.formatTimestamp(page.updated),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PageNotFoundBody(
    slug: String,
    permissions: WikiPermissions,
    onCreate: () -> Unit,
) {
    EmptyState(
        icon = Icons.Default.SearchOff,
        title = stringResource(R.string.wikis_pageview_not_found_title),
        subtitle = stringResource(R.string.wikis_pageview_not_found_description, slug),
        action = {
            if (permissions.edit) {
                MochiButton(onClick = onCreate) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(text = stringResource(R.string.wikis_pageview_create_this_page))
                }
            }
        },
    )
}

@Composable
private fun PageSkeleton() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        SkeletonBar(widthFraction = 1f)
        Spacer(Modifier.height(8.dp))
        SkeletonBar(widthFraction = 1f)
        Spacer(Modifier.height(8.dp))
        SkeletonBar(widthFraction = 0.75f)
        Spacer(Modifier.height(8.dp))
        SkeletonBar(widthFraction = 1f)
        Spacer(Modifier.height(8.dp))
        SkeletonBar(widthFraction = 0.85f)
    }
}

@Composable
private fun SkeletonBar(widthFraction: Float) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
        modifier = Modifier
            .fillMaxWidth(widthFraction)
            .height(14.dp),
    ) { /* no content — just the tinted surface as a placeholder */ }
}

/**
 * Replaces page [requested] of wiki [wikiId] with page [canonical] when a
 * redirect served one for the other, as the web does. The screen acts on the
 * slug it was opened at, so left there a tag added to the old name answers
 * "not found" and an edit makes a page under it that the redirect hides, while
 * the page shown never changes. Nothing happens when the two agree.
 */
internal fun NavController.openCanonical(wikiId: String, requested: String, canonical: String?) {
    if (canonical.isNullOrBlank() || canonical == requested) return
    // A new entry, not launchSingleTop: that would keep this entry and so its
    // view model, which holds the old slug.
    navigate(WikisApp.pageView(wikiId, canonical)) {
        popUpTo(WikisApp.pageView(wikiId, requested)) { inclusive = true }
    }
}
