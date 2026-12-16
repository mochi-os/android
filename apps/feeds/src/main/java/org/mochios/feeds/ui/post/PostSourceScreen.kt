// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberStandardBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.launch
import org.mochios.android.api.userMessage
import org.mochios.android.files.Upload
import org.mochios.android.push.VisibleEntityEffect
import org.mochios.android.ui.components.ComposeBar
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.Reading
import org.mochios.android.ui.components.rememberCollapsedComments
import org.mochios.android.ui.components.rememberReplyFocus
import org.mochios.android.util.shareLink
import org.mochios.android.util.webUri
import org.mochios.feeds.R
import org.mochios.feeds.ui.component.CommentItem
import org.mochios.feeds.ui.component.threadRows
import org.mochios.feeds.ui.component.commentAvatar
import org.mochios.feeds.ui.component.commenterAvatars
import org.mochios.feeds.ui.component.countComments
import org.mochios.feeds.ui.component.stripHtml
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat

// Chrome-on-Android UA. Some publishers' bot/embed detection 403s the default
// "wv" WebView user agent; impersonating regular Chrome makes most articles load.
private const val CHROME_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/127.0.0.0 Mobile Safari/537.36"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PostSourceScreen(
    sourceUrl: String,
    onNavigateBack: () -> Unit,
    onEditPost: (feedId: String, postId: String) -> Unit,
    onNavigateToSources: (feedId: String, sourceUrl: String) -> Unit,
    initiallyExpanded: Boolean = false,
    viewModel: PostDetailViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val post by viewModel.post.collectAsState()
    val permissions by viewModel.permissions.collectAsState()
    val commentText = viewModel.commentText.collectAsState()
    val commentAttachments by viewModel.commentAttachments.collectAsState()
    val isSendingComment by viewModel.isSendingComment.collectAsState()
    val commentUpload by viewModel.commentUpload.collectAsState()
    val replyingTo by viewModel.replyingTo.collectAsState()
    val actionError by viewModel.actionError.collectAsState()

    var showDeleteDialog by remember { mutableStateOf(false) }
    var showDeleteCommentDialog by remember { mutableStateOf<String?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }

    var webView by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    val snackbarHostState = remember { SnackbarHostState() }
    // Open expanded when the user arrived via a comment affordance (comment
    // icon / "view more comments"); collapsed (article-first) when they tapped
    // the card body. Otherwise the comments + tags hide behind a thin peek
    // under the full-screen article WebView and read as unreachable.
    val sheetState = rememberStandardBottomSheetState(
        initialValue = if (initiallyExpanded) SheetValue.Expanded else SheetValue.PartiallyExpanded
    )
    val scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheetState)
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(actionError) {
        actionError?.let {
            snackbarHostState.showSnackbar(it.userMessage())
            viewModel.clearActionError()
        }
    }

    BackHandler(enabled = canGoBack || sheetState.currentValue == SheetValue.Expanded) {
        when {
            sheetState.currentValue == SheetValue.Expanded -> {
                coroutineScope.launch { sheetState.partialExpand() }
            }

            canGoBack -> webView?.goBack()
        }
    }

    val urlHost = remember(sourceUrl) {
        try {
            Uri.parse(sourceUrl).host ?: sourceUrl
        } catch (_: Exception) {
            sourceUrl
        }
    }

    BottomSheetScaffold(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding(),
        scaffoldState = scaffoldState,
        sheetPeekHeight = 72.dp,
        // Custom handle: the default DragHandle pads the pill to 44dp, which
        // eats the 72dp peek and clips the comment-count row.
        sheetDragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 16.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 32.dp, height = 4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = urlHost,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    MochiIconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back)
                        )
                    }
                },
                actions = {
                    Box {
                        MochiIconButton(onClick = { showOverflowMenu = true }) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = stringResource(MochiR.string.common_more_options)
                            )
                        }
                        MochiDropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            MochiDropdownMenuItem(
                                text = { Text(stringResource(R.string.feeds_open_in_browser)) },
                                onClick = {
                                    showOverflowMenu = false
                                    webUri(sourceUrl)?.let { uri ->
                                        try {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                        } catch (_: Exception) {
                                            // no browser
                                        }
                                    }
                                },
                                leadingIcon = { Icon(Icons.Outlined.OpenInBrowser, contentDescription = null) },
                            )
                            if (permissions.manage) {
                                // post.source.url is the ingestion (RSS XML)
                                // URL the Sources list scrolls to, not this
                                // screen's article sourceUrl.
                                post?.source?.url?.takeIf { it.isNotEmpty() }?.let { ingestionUrl ->
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.feeds_tab_sources)) },
                                        onClick = {
                                            showOverflowMenu = false
                                            onNavigateToSources(viewModel.feedId, ingestionUrl)
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
                                    )
                                }
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(MochiR.string.common_edit)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onEditPost(viewModel.feedId, viewModel.postId)
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                                )
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(MochiR.string.common_delete)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showDeleteDialog = true
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                                    destructive = true,
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                windowInsets = WindowInsets(),
            )
        },
        sheetContent = {
            PostSourceSheet(
                viewModel = viewModel,
                permissions = permissions,
                commentText = commentText,
                onCommentTextChange = { viewModel.setCommentText(it) },
                commentAttachments = commentAttachments,
                onAddAttachments = { uris -> uris.forEach { viewModel.addCommentAttachment(it) } },
                onRemoveAttachment = { viewModel.removeCommentAttachment(it) },
                onSendComment = { viewModel.sendComment() },
                isSendingComment = isSendingComment,
                commentUpload = commentUpload,
                replyingTo = replyingTo,
                onCancelReply = { viewModel.setReplyingTo(null) },
                onSearchMembers = { viewModel.searchMembers(it) },
                resolveFileName = viewModel::fileName,
                commentCount = post?.let { countComments(it.comments) } ?: 0,
                showDeleteCommentDialog = { showDeleteCommentDialog = it },
                onExpand = {
                    coroutineScope.launch { sheetState.expand() }
                }
            )
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        // The URL is peer-supplied and JS is on, so the file
                        // and content providers must be out of reach: both
                        // default to allowed on API 26-29, and a page that
                        // reached file: could read app-private storage.
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.loadWithOverviewMode = true
                        settings.useWideViewPort = true
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        settings.userAgentString = CHROME_USER_AGENT
                        // Third-party content on an unrestricted URL: never let
                        // an HTTPS page load subresources over plain HTTP.
                        // Publishers still serving images over HTTP render them
                        // broken.
                        settings.mixedContentMode =
                            android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean = false

                            override fun onPageStarted(
                                view: WebView?,
                                url: String?,
                                favicon: Bitmap?
                            ) {
                                loadError = null
                            }

                            override fun doUpdateVisitedHistory(
                                view: WebView?,
                                url: String?,
                                isReload: Boolean
                            ) {
                                canGoBack = view?.canGoBack() == true
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                // Only report errors for the main frame load —
                                // resource errors (a blocked tracker, missing
                                // image) shouldn't replace the whole page.
                                if (request?.isForMainFrame == true) {
                                    loadError = error?.description?.toString()
                                        ?: ctx.getString(R.string.feeds_unable_to_load)
                                }
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                            }
                        }
                        // The source URL is peer-supplied: only a web page may
                        // load. A javascript: or file: URL here would run in
                        // this JS-enabled WebView as the app.
                        val safe = webUri(sourceUrl)
                        if (safe != null) {
                            loadUrl(safe.toString())
                        } else {
                            loadError = ctx.getString(R.string.feeds_unable_to_load)
                        }
                        webView = this
                    }
                },
                update = { view ->
                    // Reload on retry. Keyed off the nonce so we only reload
                    // when the user explicitly asked for it.
                    if (reloadNonce > 0) {
                        webUri(sourceUrl)?.let { view.loadUrl(it.toString()) }
                    }
                }
            )
            if (loadProgress in 1..99 && loadError == null) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                )
            }
            loadError?.let { message ->
                LoadErrorOverlay(
                    message = message,
                    onRetry = {
                        loadError = null
                        loadProgress = 0
                        reloadNonce += 1
                    },
                    onOpenExternal = {
                        webUri(sourceUrl)?.let { uri ->
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                            } catch (_: Exception) {
                                // no browser
                            }
                        }
                    },
                    onViewPost = {
                        coroutineScope.launch { sheetState.expand() }
                    }
                )
            }
        }
    }

    if (showDeleteDialog) {
        MochiAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = stringResource(R.string.feeds_delete_post),
            text = stringResource(R.string.feeds_delete_post_confirm),
            confirmText = stringResource(MochiR.string.common_delete),
            onConfirm = {
                showDeleteDialog = false
                viewModel.deletePost { onNavigateBack() }
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    showDeleteCommentDialog?.let { commentId ->
        MochiAlertDialog(
            onDismissRequest = { showDeleteCommentDialog = null },
            title = stringResource(R.string.feeds_delete_comment),
            text = stringResource(R.string.feeds_delete_comment_confirm),
            confirmText = stringResource(MochiR.string.common_delete),
            onConfirm = {
                showDeleteCommentDialog = null
                viewModel.deleteComment(commentId)
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

@Composable
private fun LoadErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onOpenExternal: () -> Unit,
    onViewPost: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.feeds_unable_to_load),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row {
                MochiTextButton(onClick = onRetry) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(MochiR.string.common_retry))
                }
                Spacer(modifier = Modifier.width(8.dp))
                MochiTextButton(onClick = onOpenExternal) {
                    Icon(
                        Icons.Default.OpenInBrowser,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.feeds_open_in_browser))
                }
            }
            MochiTextButton(onClick = onViewPost) {
                Text(stringResource(R.string.feeds_view_post))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PostSourceSheet(
    viewModel: PostDetailViewModel,
    permissions: org.mochios.feeds.model.Permissions,
    commentText: State<String>,
    onCommentTextChange: (String) -> Unit,
    commentAttachments: List<android.net.Uri>,
    onAddAttachments: (List<Uri>) -> Unit,
    onRemoveAttachment: (android.net.Uri) -> Unit,
    onSendComment: () -> Unit,
    isSendingComment: Boolean,
    commentUpload: Upload?,
    replyingTo: String?,
    onCancelReply: () -> Unit,
    onSearchMembers: suspend (String) -> List<org.mochios.android.ui.components.MentionSuggestion>,
    resolveFileName: suspend (android.net.Uri) -> String,
    commentCount: Int,
    showDeleteCommentDialog: (String) -> Unit,
    onExpand: () -> Unit
) {
    // A comment on the post being read arrives on the socket; the tray
    // row for it would only repeat what is on screen.
    VisibleEntityEffect("feeds", viewModel.feedId, socketKey = viewModel.feedId)

    val post by viewModel.post.collectAsState()
    val editingCommentId by viewModel.editingCommentId.collectAsState()
    val editCommentText by viewModel.editCommentText.collectAsState()
    val retrying by viewModel.retrying.collectAsState()
    val currentUserId by viewModel.currentUserId.collectAsState()
    val collapsed = rememberCollapsedComments()
    val rows = remember(post?.comments, collapsed.ids) {
        threadRows(post?.comments.orEmpty(), collapsed.ids)
    }
    val avatars = remember(post?.comments) {
        commenterAvatars(post?.comments.orEmpty(), viewModel.feedId, viewModel.postId)
    }
    val context = LocalContext.current
    val shareTitle = stringResource(MochiR.string.comment_share)
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Comment icon + count, right-aligned and styled like the former
            // "View post" action. Tapping it expands the sheet.
            MochiTextButton(onClick = onExpand) {
                Icon(
                    Icons.Default.ChatBubbleOutline,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = pluralStringResource(
                        R.plurals.feeds_comment_count,
                        commentCount,
                        LocalFormat.current.formatNumber(commentCount)
                    ),
                )
            }
        }

        // Comments only — the article is shown in the WebView above, and the
        // post header (author, time) plus reactions are intentionally omitted.
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 8.dp)
        ) {
            items(rows, key = { row -> "comment/" + row.comment.id }) { row ->
                val comment = row.comment
                CommentItem(
                    comment = comment,
                    depth = row.depth,
                    avatarUrl = avatars[comment.authorId]
                        ?: commentAvatar(viewModel.feedId, viewModel.postId, comment.id),
                    feedId = viewModel.feedId,
                    isEditing = editingCommentId == comment.id,
                    editText = if (editingCommentId == comment.id) editCommentText else "",
                    onEditTextChange = { viewModel.setEditCommentText(it) },
                    onSaveEdit = { viewModel.saveEditComment() },
                    onCancelEdit = { viewModel.cancelEditComment() },
                    onReply = if (permissions.comment) {
                        { selected -> viewModel.startReply(comment.id, selected) }
                    } else {
                        null
                    },
                    onEdit = { viewModel.startEditComment(comment.id, stripHtml(comment.text)) },
                    onDelete = { showDeleteCommentDialog(comment.id) },
                    onReact = { reaction -> viewModel.reactToComment(comment.id, reaction) },
                    canManage = permissions.manage,
                    isMine = currentUserId != null && comment.authorId == currentUserId,
                    onShare = {
                        shareLink(
                            context,
                            viewModel.commentLink(comment.id),
                            post?.feedName?.takeIf { it.isNotEmpty() } ?: shareTitle,
                        )
                    },
                    replies = row.replies,
                    collapsed = comment.id in collapsed,
                    onToggleCollapse = if (row.replies > 0) ({ collapsed.toggle(comment.id) }) else null,
                    onCollapseParent = row.parent?.let { parent -> { collapsed.collapse(parent) } },
                    onRetry = { viewModel.retryComment(comment) },
                    retrying = comment.id in retrying,
                )
            }
        }

        if (permissions.comment) {
            val replyTarget = findComment(post?.comments.orEmpty(), replyingTo)
            Reading(commentText) { text ->
                ComposeBar(
                    value = text,
                    onValueChange = onCommentTextChange,
                    onSend = onSendComment,
                    isSending = isSendingComment,
                    upload = commentUpload,
                    sendLabel = stringResource(R.string.feeds_send),
                    attachments = feedsCommentAttachments(
                        attachments = commentAttachments,
                        onAdd = onAddAttachments,
                        onRemove = onRemoveAttachment,
                        resolveFileName = resolveFileName,
                    ),
                    // A comment needs a body; attachments alone will not do.
                    requireText = true,
                    onSearchMentions = onSearchMembers,
                    // BottomSheetScaffold does not lift its sheet content for the
                    // keyboard the way ModalBottomSheet does, so this bar has to
                    // consume the inset itself - without it the keyboard covers
                    // the field completely.
                    windowInsets = ComposeBarDefaults.WindowInsets,
                    banner = feedsReplyBanner(
                        replyTarget,
                        onCancelReply,
                    ),
                    focusRequester = rememberReplyFocus(replyTarget?.id),
                )
            }
        }
    }
}

