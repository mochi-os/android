// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.post

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.LocalOffer
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.PersonOff
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.util.attachmentModel
import org.mochios.android.api.OwnedAddress
import org.mochios.android.R as MochiR
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.files.Upload
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatRelativeTime
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.model.Attachment
import org.mochios.android.ui.components.AttachmentGallery
import org.mochios.android.ui.components.AttachmentLightbox
import org.mochios.android.ui.components.CollapsedComments
import org.mochios.android.ui.components.CommentAction
import org.mochios.android.ui.components.CommentItem
import org.mochios.android.ui.components.CommentRow
import org.mochios.android.ui.components.CommentThreadBack
import org.mochios.android.ui.components.ComposeBar
import org.mochios.android.ui.components.ComposeBarAttachments
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.EntityAvatar
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.HtmlContent
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuDivider
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.NotFoundState
import org.mochios.android.ui.components.PostTagsButton
import org.mochios.android.ui.components.Reading
import org.mochios.android.ui.components.ReplyComposerBanner
import org.mochios.android.ui.components.SelectionAction
import org.mochios.android.ui.components.StatusBadgeSize
import org.mochios.android.ui.components.TagItem
import org.mochios.android.ui.components.commentRows
import org.mochios.android.ui.components.findInThread
import org.mochios.android.ui.components.mediumAddress
import org.mochios.android.ui.components.quote
import org.mochios.android.ui.components.quoteInto
import org.mochios.android.ui.components.rememberCollapsedComments
import org.mochios.android.ui.components.rememberReplyFocus
import org.mochios.android.ui.components.windowSelection
import org.mochios.android.util.addressed
import org.mochios.android.util.attachmentAddress
import org.mochios.android.util.shareLink
import org.mochios.forums.R
import org.mochios.forums.model.Destination
import org.mochios.forums.model.ForumComment
import org.mochios.forums.model.Post
import org.mochios.forums.model.Tag
import org.mochios.forums.model.countComments
import org.mochios.forums.ui.components.PostBadges
import org.mochios.forums.ui.components.destinationBanner
import org.mochios.forums.ui.components.authorAvatars
import org.mochios.forums.ui.components.commentAvatar
import org.mochios.forums.ui.components.postAvatar
import org.mochios.forums.ui.components.Crossposts
import org.mochios.forums.ui.components.PostLinkCard
import org.mochios.forums.ui.components.SensitiveBadge
import org.mochios.forums.ui.components.SensitiveCover
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PostScreen(
    onBack: () -> Unit,
    onEditPost: (forumId: String, postId: String) -> Unit,
    onOpenPost: (forumId: String, postId: String) -> Unit = { _, _ -> },
    viewModel: PostViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val commentAttachments by viewModel.commentAttachments.collectAsState()
    val commentUpload by viewModel.commentUpload.collectAsState()
    // A TextFieldValue rather than a String: quoting has to place the caret, and
    // only the value carries a selection.
    val draftState = remember { mutableStateOf(TextFieldValue("")) }
    var draft by draftState
    // The quote the last Reply put at the head of the draft, which the next one replaces.
    var replyQuote by remember { mutableStateOf("") }
    var showDeletePostConfirm by remember { mutableStateOf(false) }
    var commentToDelete by remember { mutableStateOf<ForumComment?>(null) }
    var showRemovePostConfirm by remember { mutableStateOf(false) }
    var commentToRemove by remember { mutableStateOf<ForumComment?>(null) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var editText by rememberSaveable { mutableStateOf("") }
    var showReportPost by remember { mutableStateOf(false) }
    var reportingComment by remember { mutableStateOf<ForumComment?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val resources = LocalResources.current

    // The forum owner refused this author's submission and the local copy has
    // gone with it; name the reason rather than letting it vanish.
    LaunchedEffect(uiState.rejected) {
        val rejected = uiState.rejected ?: return@LaunchedEffect
        snackbar.showSnackbar(resources.getString(rejected))
        viewModel.clearRejected()
    }
    LaunchedEffect(uiState.done) {
        val done = uiState.done ?: return@LaunchedEffect
        snackbar.showSnackbar(resources.getString(done))
        viewModel.clearDone()
    }
    // An action the server refused, said over the post, which stays as it is.
    LaunchedEffect(viewModel) {
        viewModel.errors.collect { error -> snackbar.showSnackbar(error.userMessage()) }
    }
    var showPostMenu by remember { mutableStateOf(false) }
    val isPostAuthor = uiState.post.member == uiState.identity && uiState.identity.isNotBlank()

    val composerFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    // Quote and Reply both hand the conversation to the composer, so put the
    // cursor in it and raise the keyboard. Guarded on canComment: without it the
    // composer is not in the tree and the requester has nothing to focus.
    val focusComposer = {
        if (uiState.canComment && !uiState.post.locked) {
            composerFocus.requestFocus()
            keyboard?.show()
        }
    }

    // Quote the given body into the draft and park the caret at the end — past the
    // quote block, on the blank line the user is meant to type on.
    val quoteIntoDraft = { body: String ->
        val text = quoteText(body, draft.text)
        draft = TextFieldValue(text = text, selection = TextRange(text.length))
        focusComposer()
    }

    LaunchedEffect(uiState.deleted) {
        if (uiState.deleted) onBack()
    }

    // A comment's chip opens the lightbox on the image it is about, comments
    // showing. Hosted at screen level rather than in the gallery, whose lazy
    // item may have scrolled out of composition by the time a chip is tapped.
    var openAttachment by remember { mutableStateOf<String?>(null) }
    val focusedId by viewModel.focusedComment.collectAsState()
    val collapsed = rememberCollapsedComments()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val shareTitle = stringResource(MochiR.string.comment_share)

    // The per-comment actions, shared by the thread below the post and by the
    // lightbox panel, so a comment behaves the same wherever it is drawn.
    val commentActions = CommentActions(
        onVote = viewModel::voteComment,
        onReply = { comment, selected ->
            viewModel.setReplyTo(comment)
            // The selection quoted as the web's Reply quotes it, in place of
            // the last Reply's quote and ahead of anything typed, the caret at
            // the end as Quote leaves it.
            val text = quoteInto(draft.text, selected, replyQuote)
            replyQuote = quote(selected)
            if (text != draft.text) draft = TextFieldValue(text = text, selection = TextRange(text.length))
            focusComposer()
        },
        onEdit = { comment ->
            editingId = comment.id
            editText = comment.body
        },
        onDelete = { commentToDelete = it },
        onApprove = { viewModel.approveComment(it.id) },
        onRemove = { commentToRemove = it },
        onRestore = { viewModel.restoreComment(it.id) },
        onReport = { reportingComment = it },
        // Quoting cites a comment; it does not thread under it. Only Reply sets
        // the parent, so the viewer can reply to one comment while quoting
        // another. Cite the author's own words, not the quote they were
        // themselves replying to.
        onQuote = { comment -> quoteIntoDraft(withoutQuote(comment.body)) },
        onOpenAttachment = { openAttachment = it },
        onBlock = { target -> viewModel.block(target) },
        onShare = { comment ->
            shareLink(context, viewModel.commentLink(comment.id), uiState.post.title.ifBlank { shareTitle })
        },
        editing = editingId,
        editText = editText,
        onEditTextChange = { text -> editText = text },
        // The edit box closes once the server has the edit; refused, it stays
        // open with what was typed.
        onSaveEdit = {
            val id = editingId
            if (id != null && editText.isNotBlank()) {
                viewModel.editComment(id, editText.trim()) {
                    if (editingId == id) editingId = null
                }
            }
        },
        onCancelEdit = { editingId = null },
    )
    // One avatar address per author across the post and its whole thread,
    // shared by the thread and the lightbox's comments panel.
    val avatars = remember(uiState.post, uiState.comments) {
        authorAvatars(listOf(uiState.post), { viewModel.forumId }, uiState.comments, viewModel.forumId)
    }
    val attachmentPanel: @Composable (Attachment) -> Unit = { att ->
        AttachmentComments(
            attachmentId = att.id,
            comments = uiState.comments,
            avatars = avatars,
            postAuthor = uiState.post.member,
            forumId = viewModel.forumId,
            currentIdentity = uiState.identity,
            canManage = uiState.canManage,
            canModerate = uiState.canModerate,
            actions = commentActions,
            canComment = uiState.canComment && !uiState.post.locked,
            replyTo = uiState.replyTo,
            onReplyTo = viewModel::setReplyTo,
            destination = uiState.forum.destination,
            isSending = uiState.isSending,
            upload = commentUpload,
            attachments = commentAttachments,
            onAddAttachments = { uris -> viewModel.addCommentAttachments(uris) },
            onRemoveAttachment = { uri -> viewModel.removeCommentAttachment(uri) },
            resolveFileName = viewModel::fileName,
            onSend = { text, sent -> viewModel.submitComment(text, anchor = att.id, onSent = sent) },
            onDraftCleared = viewModel::draftCleared,
        )
    }
    val anchorCounts = remember(uiState.comments) {
        uiState.comments
            .groupBy { comment -> comment.anchor }
            .mapValues { (_, anchored) -> countComments(anchored) }
    }
    val attachmentCommentCount: (Attachment) -> Int = { att -> anchorCounts[att.id] ?: 0 }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    // The post's own title — the forum name is already implied by
                    // where the user came from. Pinned and locked lead it, the
                    // same pairing the list card uses; locked is also why the
                    // composer below is disabled.
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (uiState.post.pinned) {
                            Icon(
                                Icons.Default.PushPin,
                                contentDescription = stringResource(
                                    R.string.forums_post_pinned
                                ),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        if (uiState.post.locked) {
                            Icon(
                                Icons.Default.Lock,
                                contentDescription = stringResource(
                                    R.string.forums_post_locked
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            text = uiState.post.title.ifBlank {
                                stringResource(R.string.forums_loading)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back)
                        )
                    }
                },
                actions = {
                    // Every reply in a followed thread notifies; a post in a
                    // forum the user does not hold cannot be followed.
                    uiState.following?.let { following ->
                        MochiIconButton(onClick = { viewModel.setFollowing(!following) }) {
                            Icon(
                                if (following) Icons.Outlined.NotificationsActive else Icons.Outlined.NotificationsNone,
                                contentDescription = stringResource(
                                    if (following) R.string.forums_unfollow_thread else R.string.forums_follow_thread
                                ),
                            )
                        }
                    }
                    // The post's own actions live in the bar rather than beside
                    // the title, leaving the card as pure content.
                    if (uiState.post.id.isNotEmpty()) {
                        Box {
                            MochiIconButton(onClick = { showPostMenu = true }) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = stringResource(
                                        MochiR.string.common_more_options
                                    )
                                )
                            }
                            PostActionsMenu(
                                expanded = showPostMenu,
                                onDismiss = { showPostMenu = false },
                                post = uiState.post,
                                canEdit = isPostAuthor || uiState.canManage,
                                canModerate = uiState.canModerate,
                                isAuthor = isPostAuthor,
                                onEdit = { onEditPost(viewModel.forumId, viewModel.postId) },
                                onDelete = { showDeletePostConfirm = true },
                                onPin = viewModel::pinPost,
                                onUnpin = viewModel::unpinPost,
                                onLock = viewModel::lockPost,
                                onUnlock = viewModel::unlockPost,
                                onApprove = viewModel::approvePost,
                                onRemove = { showRemovePostConfirm = true },
                                onRestore = viewModel::restorePost,
                                onReport = { showReportPost = true },
                                onQuote = {
                                    quoteIntoDraft(
                                        uiState.post.bodyMarkdown.ifBlank { uiState.post.body }
                                    )
                                },
                                onBlock = { target -> viewModel.block(target) },
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        // Consume as well as pad: the composer at the foot of this Column
        // consumes the navigation-bar inset itself, and would double it if
        // this padding did not mark it spent.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(padding)
                .padding(padding)
                .imePadding(),
        ) {
            when {
                uiState.isLoading && uiState.post.id.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                uiState.gone != null -> {
                    NotFoundState(
                        title = stringResource(uiState.gone!!),
                        onBack = onBack,
                    )
                }
                uiState.error is MochiError.NotFoundError && uiState.post.id.isEmpty() -> {
                    NotFoundState(
                        title = stringResource(R.string.forums_post_not_found),
                        onBack = onBack,
                    )
                }
                uiState.error != null && uiState.post.id.isEmpty() -> {
                    ErrorState(
                        error = uiState.error!!,
                        onRetry = viewModel::load,
                    )
                }
                else -> {
                    // A post opened on one comment shows it alone with its
                    // replies, under a way back to them all; one deleted since
                    // shows them all.
                    val focused = remember(focusedId, uiState.comments) {
                        focusedId?.let { id ->
                            findInThread(uiState.comments, id, { it.id }, { it.children })
                        }
                    }
                    val rows = remember(focused, uiState.comments, collapsed.ids) {
                        forumRows(focused?.let { listOf(it) } ?: uiState.comments, collapsed)
                    }
                    // Land on the comment rather than the top of the post: the
                    // post, then the divider, then the way back.
                    LaunchedEffect(focused?.id) {
                        if (focused != null) listState.scrollToItem(2)
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        state = listState,
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item {
                            PostHeader(
                                post = uiState.post,
                                canVote = uiState.canVote,
                                canEdit = isPostAuthor || uiState.canManage,
                                forumId = viewModel.forumId,
                                onVote = { viewModel.votePost(it) },
                                onComment = if (uiState.canComment && !uiState.post.locked) {
                                    focusComposer
                                } else {
                                    null
                                },
                                onAddTag = { label -> viewModel.addPostTag(label) },
                                onRemoveTag = { tagId -> viewModel.removePostTag(tagId) },
                                onTagInterest = { qid, direction -> viewModel.adjustTagInterest(qid, direction) },
                                onShare = viewModel.postLink()?.let { link ->
                                    { shareLink(context, link, uiState.post.title.ifBlank { shareTitle }) }
                                },
                                commentCount = attachmentCommentCount,
                                comments = attachmentPanel,
                                onOpenPost = onOpenPost,
                            )
                        }
                        // Separates the post from the conversation below it.
                        item { HorizontalDivider() }
                        if (uiState.comments.isEmpty()) {
                            item {
                                Box(
                                    Modifier.fillMaxWidth().padding(top = 32.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        stringResource(R.string.forums_no_comments),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            if (focused != null) {
                                item(key = "all_comments") {
                                    CommentThreadBack(onClick = {
                                        viewModel.openComment(null)
                                        scope.launch { listState.scrollToItem(1) }
                                    })
                                }
                            }
                            commentsItems(
                                rows = rows,
                                forumId = viewModel.forumId,
                                avatars = avatars,
                                currentIdentity = uiState.identity,
                                canManage = uiState.canManage,
                                canModerate = uiState.canModerate,
                                actions = commentActions,
                                postAuthor = uiState.post.member,
                                collapsed = collapsed,
                                focused = focused?.id,
                            )
                        }
                    }
                    if (uiState.canComment) {
                        Reading(draftState) { text ->
                            ComposeBar(
                                value = text,
                                onValueChange = { value ->
                                    draft = value
                                    if (value.text.isBlank()) viewModel.draftCleared()
                                },
                                // The words stay until the server has the comment,
                                // and stay when it is refused. Anything typed while
                                // it went is kept too.
                                onSend = {
                                    val sent = draft.text
                                    viewModel.submitComment(sent) {
                                        if (draft.text == sent) draft = TextFieldValue("")
                                    }
                                },
                                placeholder = stringResource(R.string.forums_write_comment),
                                enabled = !uiState.post.locked,
                                isSending = uiState.isSending,
                                upload = commentUpload,
                                sendLabel = stringResource(R.string.forums_comment_send),
                                windowInsets = ComposeBarDefaults.WindowInsets,
                                banner = destinationBanner(uiState.forum.destination, uiState.replyTo?.let { replied ->
                                    {
                                        ReplyComposerBanner(
                                            label = stringResource(
                                                R.string.forums_comment_replying_to,
                                                replied.name,
                                            ),
                                            preview = replied.body,
                                            cancelLabel = stringResource(
                                                R.string.forums_comment_clear_reply,
                                            ),
                                            onCancel = { viewModel.setReplyTo(null) },
                                        )
                                    }
                                }),
                                attachments = ComposeBarAttachments(
                                    pending = commentAttachments,
                                    onAdd = { uris -> viewModel.addCommentAttachments(uris) },
                                    onRemove = { uri -> viewModel.removeCommentAttachment(uri) },
                                    resolveFileName = viewModel::fileName,
                                    addLabel = stringResource(R.string.forums_post_attach),
                                    fallbackLabel = stringResource(R.string.forums_attachment_file),
                                    removeLabel = stringResource(R.string.forums_attachment_remove),
                                ),
                                requireText = true,
                                focusRequester = composerFocus,
                            )
                        }
                    }
                }
            }
        }
    }

    val images = addressed(uiState.post.attachments, "forums", viewModel.forumId).filter { it.isImage }
    val openIndex = images.indexOfFirst { it.id == openAttachment }
    if (openIndex >= 0) {
        AttachmentLightbox(
            images = images,
            urlBuilder = { att -> attachmentModel(att.url, attachmentAddress("forums", viewModel.forumId, att.id)) },
            initialIndex = openIndex,
            onDismiss = { openAttachment = null },
            commentCount = attachmentCommentCount,
            comments = attachmentPanel,
            commentsInitiallyOpen = true,
        )
    }

    if (showDeletePostConfirm) {
        MochiAlertDialog(
            onDismissRequest = { showDeletePostConfirm = false },
            title = stringResource(R.string.forums_post_delete_title),
            text = stringResource(R.string.forums_post_delete_message),
            confirmText = stringResource(R.string.forums_post_delete),
            onConfirm = {
                showDeletePostConfirm = false
                viewModel.deletePost()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    if (showRemovePostConfirm) {
        MochiAlertDialog(
            onDismissRequest = { showRemovePostConfirm = false },
            title = stringResource(R.string.forums_post_remove_title),
            text = stringResource(R.string.forums_post_remove_message),
            confirmText = stringResource(R.string.forums_post_remove),
            onConfirm = {
                showRemovePostConfirm = false
                viewModel.removePost()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    commentToRemove?.let { c ->
        MochiAlertDialog(
            onDismissRequest = { commentToRemove = null },
            title = stringResource(R.string.forums_comment_remove_title),
            text = stringResource(R.string.forums_comment_remove_message),
            confirmText = stringResource(R.string.forums_comment_remove),
            onConfirm = {
                commentToRemove = null
                viewModel.removeComment(c.id)
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    commentToDelete?.let { c ->
        MochiAlertDialog(
            onDismissRequest = { commentToDelete = null },
            title = stringResource(R.string.forums_comment_delete_title),
            text = stringResource(R.string.forums_comment_delete_message),
            confirmText = stringResource(R.string.forums_comment_delete),
            onConfirm = {
                viewModel.deleteComment(c.id)
                commentToDelete = null
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }

    if (showReportPost) {
        ReportDialog(
            title = stringResource(R.string.forums_post_report),
            onConfirm = { reason, details ->
                viewModel.reportPost(reason, details)
                showReportPost = false
            },
            onDismiss = { showReportPost = false }
        )
    }

    reportingComment?.let { c ->
        ReportDialog(
            title = stringResource(R.string.forums_comment_report),
            onConfirm = { reason, details ->
                viewModel.reportComment(c.id, reason, details)
                reportingComment = null
            },
            onDismiss = { reportingComment = null }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReportDialog(
    title: String,
    onConfirm: (reason: String, details: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val reasons = listOf(
        "spam" to stringResource(R.string.forums_report_reason_spam),
        "harassment" to stringResource(R.string.forums_report_reason_harassment),
        "hate" to stringResource(R.string.forums_report_reason_hate),
        "violence" to stringResource(R.string.forums_report_reason_violence),
        "misinformation" to stringResource(R.string.forums_report_reason_misinformation),
        "offtopic" to stringResource(R.string.forums_report_reason_offtopic),
        "other" to stringResource(R.string.forums_report_reason_other),
    )
    var selectedReason by remember { mutableStateOf("spam") }
    var details by remember { mutableStateOf("") }
    var reasonExpanded by remember { mutableStateOf(false) }
    val selectedLabel = reasons.firstOrNull { it.first == selectedReason }?.second ?: ""

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        content = {
            Column {
                ExposedDropdownMenuBox(
                    expanded = reasonExpanded,
                    onExpandedChange = { reasonExpanded = it }
                ) {
                    MochiTextField(
                        value = selectedLabel,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.forums_report_reason)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = reasonExpanded)
                        },
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                    )
                    ExposedDropdownMenu(
                        expanded = reasonExpanded,
                        onDismissRequest = { reasonExpanded = false }
                    ) {
                        reasons.forEach { (code, label) ->
                            MochiDropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    selectedReason = code
                                    reasonExpanded = false
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                MochiTextField(
                    value = details,
                    onValueChange = { details = it },
                    label = { Text(stringResource(R.string.forums_report_details)) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmText = stringResource(R.string.forums_report_submit),
        onConfirm = { onConfirm(selectedReason, details) },
        confirmEnabled = selectedReason != "other" || details.isNotBlank(),
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

/**
 * One reaction counter on the post detail, shown even at zero; tappable only
 * when [onClick] is given.
 */
@Composable
private fun PostReaction(
    icon: ImageVector,
    contentDescription: String,
    count: Int,
    onClick: (() -> Unit)? = null,
) {
    val clickable = if (onClick != null) {
        Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)
    } else {
        Modifier
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = clickable.padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = LocalFormat.current.formatNumber(count),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The post's moderation and authoring actions, hosted by the screen's top bar.
 */
@Composable
private fun PostActionsMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    post: Post,
    canEdit: Boolean,
    canModerate: Boolean,
    isAuthor: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onPin: () -> Unit,
    onUnpin: () -> Unit,
    onLock: () -> Unit,
    onUnlock: () -> Unit,
    onApprove: () -> Unit,
    onRemove: () -> Unit,
    onRestore: () -> Unit,
    onReport: () -> Unit,
    onQuote: () -> Unit,
    onBlock: (String) -> Unit = {},
) {
    MochiDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (canEdit) {
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.forums_post_edit)) },
                onClick = { onDismiss(); onEdit() },
                leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
            )
        }
        if (canModerate) {
            if (post.pinned) {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_unpin)) },
                    onClick = { onDismiss(); onUnpin() },
                    leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                )
            } else {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_pin)) },
                    onClick = { onDismiss(); onPin() },
                    leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                )
            }
            if (post.locked) {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_unlock)) },
                    onClick = { onDismiss(); onUnlock() },
                    leadingIcon = { Icon(Icons.Outlined.LockOpen, contentDescription = null) },
                )
            } else {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_lock)) },
                    onClick = { onDismiss(); onLock() },
                    leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                )
            }
            if (post.status == "pending") {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_approve)) },
                    onClick = { onDismiss(); onApprove() },
                    leadingIcon = { Icon(Icons.Outlined.Check, contentDescription = null) },
                )
            }
            if (post.status == "removed") {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_restore)) },
                    onClick = { onDismiss(); onRestore() },
                    leadingIcon = { Icon(Icons.Outlined.Restore, contentDescription = null) },
                )
            } else {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_post_remove)) },
                    onClick = { onDismiss(); onRemove() },
                    leadingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                )
            }
        }
        MochiDropdownMenuItem(
            text = { Text(stringResource(R.string.forums_post_quote)) },
            onClick = { onDismiss(); onQuote() },
            leadingIcon = { Icon(Icons.Outlined.FormatQuote, contentDescription = null) },
        )
        if (!isAuthor) {
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.forums_post_report)) },
                onClick = { onDismiss(); onReport() },
                leadingIcon = { Icon(Icons.Outlined.Report, contentDescription = null) },
            )
        }
        if (canEdit) {
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.forums_post_delete)) },
                onClick = { onDismiss(); onDelete() },
                leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
            )
        }
        BlockItems(member = post.member, onDismiss = onDismiss, onBlock = onBlock)
    }
}

/**
 * Block the author of a post or comment from another network, whose member id
 * is their page there, or their whole server.
 */
@Composable
private fun BlockItems(member: String, onDismiss: () -> Unit, onBlock: (String) -> Unit) {
    if (!remoteMember(member)) return
    MochiDropdownMenuDivider()
    MochiDropdownMenuItem(
        text = { Text(stringResource(R.string.forums_block_author)) },
        onClick = { onDismiss(); onBlock(member) },
        leadingIcon = { Icon(Icons.Outlined.PersonOff, contentDescription = null) },
    )
    memberServer(member)?.let { server ->
        MochiDropdownMenuItem(
            text = { Text(stringResource(R.string.forums_block_server)) },
            onClick = { onDismiss(); onBlock(server) },
            leadingIcon = { Icon(Icons.Outlined.CloudOff, contentDescription = null) },
        )
    }
}

/** Whether a member is a person on another network: their id is their page there. */
internal fun remoteMember(member: String): Boolean =
    member.startsWith("http://", ignoreCase = true) || member.startsWith("https://", ignoreCase = true)

/** The server a remote member is on, by its domain. */
internal fun memberServer(member: String): String? =
    if (remoteMember(member)) runCatching { android.net.Uri.parse(member).host }.getOrNull()?.takeIf { it.isNotEmpty() } else null

@Composable
internal fun PostHeader(
    post: Post,
    canVote: Boolean,
    canEdit: Boolean,
    forumId: String,
    onVote: (String) -> Unit,
    onComment: (() -> Unit)?,
    onAddTag: (String) -> Unit,
    onRemoveTag: (String) -> Unit,
    onTagInterest: (qid: String, direction: String) -> Unit,
    // Hand the post's address to the share sheet; null where it has none.
    onShare: (() -> Unit)? = null,
    // The lightbox comments slot, per image attachment.
    commentCount: ((Attachment) -> Int)? = null,
    comments: (@Composable (Attachment) -> Unit)? = null,
    onOpenPost: (forumId: String, postId: String) -> Unit = { _, _ -> },
) {
    val format = LocalFormat.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, bottom = 8.dp)
    ) {
        if (post.sensitive != 0) {
            SensitiveBadge(modifier = Modifier.padding(bottom = 8.dp))
        }
        // A sensitive post's text, link and attachments wait behind a cover.
        SensitiveCover(sensitive = post.sensitive != 0, key = post.id) {
          Column {
            if (post.url.isNotEmpty()) {
                PostLinkCard(post = post, modifier = Modifier.padding(bottom = 8.dp))
            }
        val postMarkdown = post.bodyMarkdown.ifBlank { post.body }
        if (postMarkdown.isNotBlank()) {
            HtmlContent(html = postMarkdown, modifier = Modifier.fillMaxWidth())
        }
        val attachments = addressed(post.attachments, "forums", forumId)
        if (attachments.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            AttachmentGallery(
                attachments = attachments,
                urlBuilder = { att ->
                    attachmentModel(att.url, attachmentAddress("forums", forumId, att.id))
                },
                thumbnailUrlBuilder = { att ->
                    attachmentModel(att.thumbnailUrl, attachmentAddress("forums", forumId, att.id, "thumbnail"))
                },
                // previewUrl is absent on servers that predate the preview
                // variant; falling back to the thumbnail chain keeps working.
                previewUrlBuilder = { att ->
                    attachmentModel(att.previewUrl ?: att.thumbnailUrl, attachmentAddress("forums", forumId, att.id, "thumbnail"))
                },
                mediumUrlBuilder = { att -> mediumAddress(OwnedAddress.of(att.previewUrl)) },
                commentCount = commentCount,
                comments = comments,
            )
            Spacer(Modifier.height(6.dp))
        }
          }
        }
        Crossposts(
            crossposts = post.crossposts,
            onOpen = { cross -> onOpenPost(cross.fingerprint.ifEmpty { cross.forum }, cross.post) },
            modifier = Modifier.padding(vertical = 6.dp),
        )
        // Author on the left, timestamp flush to the trailing edge. The avatar
        // matches the name's line height so the two sit on one baseline.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val authorName = post.name.ifBlank {
                stringResource(R.string.forums_post_default_author)
            }
            EntityAvatar(
                name = authorName,
                src = postAvatar(forumId, post.id),
                seed = post.member.ifEmpty { authorName },
                size = 24.dp,
            )
            Spacer(Modifier.width(8.dp))
            // The name takes the slack so the timestamp lands on the end edge.
            Text(
                text = authorName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            // The fuller timestamp — absolute date/time or "5m ago" per the
            // user's preference — rather than the terse relative form.
            Text(
                text = if (post.edited > 0) {
                    stringResource(R.string.forums_post_edited, format.formatTimestamp(post.created))
                } else {
                    format.formatTimestamp(post.created)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(6.dp))
        // Every counter is shown here, unlike the list card which hides the
        // empty ones: tag · like · dislike · comment. Votes are tappable only
        // when the viewer may vote; the rest are indicators.
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Shared with feeds: tag icon + count opening a popup that adds,
            // deletes and tunes interest. Delete only when the viewer may edit.
            PostTagsButton(
                tags = post.tags.map { tag ->
                    val qid = tag.qid.takeIf { value -> value.isNotBlank() }
                    TagItem(
                        id = tag.id,
                        label = tag.label,
                        qid = qid,
                        // Only entity-backed tags carry an interest weight; the
                        // model's 0f default would otherwise tint every label.
                        interest = tag.interest.takeIf { qid != null },
                    )
                },
                onAddTag = if (canEdit) onAddTag else null,
                onRemoveTag = if (canEdit) onRemoveTag else null,
                onAdjustInterest = onTagInterest,
                horizontalPadding = 4.dp,
                countStyle = MaterialTheme.typography.labelSmall,
            )
            PostReaction(
                icon = if (post.userVote == "up") Icons.Filled.ThumbUp
                       else Icons.Outlined.ThumbUp,
                contentDescription = stringResource(R.string.forums_post_vote_up),
                count = post.up,
                onClick = if (canVote) {
                    { onVote(if (post.userVote == "up") "" else "up") }
                } else {
                    null
                },
            )
            PostReaction(
                icon = if (post.userVote == "down") Icons.Filled.ThumbDown
                       else Icons.Outlined.ThumbDown,
                contentDescription = stringResource(R.string.forums_post_vote_down),
                count = post.down,
                onClick = if (canVote) {
                    { onVote(if (post.userVote == "down") "" else "down") }
                } else {
                    null
                },
            )
            // Unlike the votes, this counter is a way in: tapping it puts the
            // cursor in the composer, the way the comment icon does elsewhere.
            // Tappable only when the viewer may actually comment.
            PostReaction(
                icon = if (post.comments == 0) Icons.Filled.ChatBubbleOutline
                       else Icons.Filled.ChatBubble,
                contentDescription = stringResource(R.string.forums_post_comments),
                count = post.comments,
                onClick = onComment,
            )
            // After the comments, as on the web, where each comment has its
            // own Share. Every reader may share the post.
            if (onShare != null) {
                Icon(
                    Icons.Outlined.Share,
                    contentDescription = stringResource(MochiR.string.share_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onShare)
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .size(20.dp),
                )
            }
            // Status closes the row on the trailing edge, a size up from the
            // list card since this is the post's own screen.
            Spacer(Modifier.weight(1f))
            PostBadges(status = post.status, size = StatusBadgeSize.Regular)
        }
    }
}

/** What a comment can do, wherever it is drawn: the thread and the lightbox panel share one set. */
private data class CommentActions(
    val onVote: (String, String) -> Unit,
    /** Replies to the comment, quoting the text selected on the page, if any. */
    val onReply: (ForumComment, String?) -> Unit,
    val onEdit: (ForumComment) -> Unit,
    val onDelete: (ForumComment) -> Unit,
    val onApprove: (ForumComment) -> Unit,
    val onRemove: (ForumComment) -> Unit,
    val onRestore: (ForumComment) -> Unit,
    val onReport: (ForumComment) -> Unit,
    val onQuote: (ForumComment) -> Unit,
    val onOpenAttachment: (String) -> Unit,
    val onBlock: (String) -> Unit = {},
    val onShare: (ForumComment) -> Unit = {},
    /** The comment being edited in place, if any, and the text typed so far. */
    val editing: String? = null,
    val editText: String = "",
    val onEditTextChange: (String) -> Unit = {},
    val onSaveEdit: () -> Unit = {},
    val onCancelEdit: () -> Unit = {},
)

/** A forum thread in reading order, the replies of every folded comment left out. */
private fun forumRows(comments: List<ForumComment>, collapsed: CollapsedComments) =
    commentRows(comments, { it.id }, { it.children }, collapsed.ids)

private fun LazyListScope.commentsItems(
    rows: List<CommentRow<ForumComment>>,
    forumId: String,
    avatars: Map<String, OwnedAddress>,
    currentIdentity: String,
    canManage: Boolean,
    canModerate: Boolean,
    actions: CommentActions,
    postAuthor: String,
    collapsed: CollapsedComments,
    focused: String? = null,
) {
    rows.forEach { row ->
        val c = row.comment
        // Prefixed, so no comment's id can match a fixed key such as "all_comments".
        item(key = "comment/" + c.id) {
            val isAuthor = c.member == currentIdentity && currentIdentity.isNotBlank()
            val canEditThis = isAuthor || canManage
            CommentCard(
                comment = c,
                depth = row.depth,
                forumId = forumId,
                avatars = avatars,
                canEdit = canEditThis,
                canModerate = canModerate,
                isAuthor = isAuthor,
                onVote = { vote -> actions.onVote(c.id, vote) },
                onReply = { selected -> actions.onReply(c, selected) },
                onEdit = { actions.onEdit(c) },
                onDelete = { actions.onDelete(c) },
                onApprove = { actions.onApprove(c) },
                onRemove = { actions.onRemove(c) },
                onRestore = { actions.onRestore(c) },
                onReport = { actions.onReport(c) },
                onQuote = { actions.onQuote(c) },
                onOpenAttachment = actions.onOpenAttachment,
                onBlock = actions.onBlock,
                onShare = { actions.onShare(c) },
                isEditing = actions.editing == c.id,
                editText = actions.editText,
                onEditTextChange = actions.onEditTextChange,
                onSaveEdit = actions.onSaveEdit,
                onCancelEdit = actions.onCancelEdit,
                op = postAuthor.isNotEmpty() && c.member == postAuthor,
                replies = row.replies,
                collapsed = c.id in collapsed,
                onToggleCollapse = if (row.replies > 0) ({ collapsed.toggle(c.id) }) else null,
                onCollapseParent = row.parent?.let { parent -> { collapsed.collapse(parent) } },
                highlighted = c.id == focused,
            )
        }
    }
}

/**
 * The comment thread for one image, in the lightbox's comments panel: the
 * post's real thread filtered to comments anchored to this image (the rest
 * behind a toggle), with new comments anchored to it automatically.
 */
@Composable
private fun AttachmentComments(
    attachmentId: String,
    comments: List<ForumComment>,
    avatars: Map<String, OwnedAddress>,
    postAuthor: String,
    forumId: String,
    currentIdentity: String,
    canManage: Boolean,
    canModerate: Boolean,
    actions: CommentActions,
    canComment: Boolean,
    replyTo: ForumComment?,
    // Sets the comment the panel's composer replies to; null clears it.
    onReplyTo: (ForumComment?) -> Unit,
    destination: Destination? = null,
    isSending: Boolean,
    upload: Upload?,
    attachments: List<Uri>,
    onAddAttachments: (List<Uri>) -> Unit,
    onRemoveAttachment: (Uri) -> Unit,
    resolveFileName: suspend (Uri) -> String,
    // The text to send, and what to do once the server has it.
    onSend: (String, () -> Unit) -> Unit,
    // The draft was emptied: a send that failed is let go with it.
    onDraftCleared: () -> Unit = {},
) {
    var showAll by rememberSaveable(attachmentId) { mutableStateOf(false) }
    val collapsed = rememberCollapsedComments()
    // The panel keeps its own draft. It used to share the post screen's, so a
    // half-typed comment below the post reappeared in the lightbox and the two
    // fields fought over one string. Keyed on the attachment: moving to another
    // image starts a new comment, which is what the anchor means.
    val draftState = remember(attachmentId) { mutableStateOf(TextFieldValue("")) }
    var draft by draftState
    // The quote the last Reply put at the head of the draft, which the next one replaces.
    var replyQuote by remember(attachmentId) { mutableStateOf("") }
    // Anchors live on top-level comments; a reply inherits its parent's context.
    val anchored = remember(comments, attachmentId) {
        comments.filter { comment -> comment.anchor == attachmentId }
    }
    val others = comments.size - anchored.size
    val shown = if (showAll) comments else anchored
    val shownRows = remember(shown, collapsed.ids) { forumRows(shown, collapsed) }
    // Reply readies this panel's composer, not the one under the post behind it.
    val composerFocus = rememberReplyFocus(replyTo?.id)
    // Everything else a comment can do is the same here as below the post;
    // only Quote and the quote a Reply carries differ, because they write into
    // a draft and this panel's is no longer the post screen's.
    val panelActions = actions.copy(
        onQuote = { comment ->
            val text = quoteText(withoutQuote(comment.body), draft.text)
            draft = TextFieldValue(text = text, selection = TextRange(text.length))
            composerFocus.requestFocus()
        },
        // The reply is set without the post screen's handler, which would
        // take the quote out of that screen's own draft.
        onReply = { comment, selected ->
            onReplyTo(comment)
            val text = quoteInto(draft.text, selected, replyQuote)
            replyQuote = quote(selected)
            if (text != draft.text) draft = TextFieldValue(text = text, selection = TextRange(text.length))
            composerFocus.requestFocus()
        },
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (shown.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(MochiR.string.lightbox_comments_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            }
            commentsItems(
                rows = shownRows,
                forumId = forumId,
                avatars = avatars,
                currentIdentity = currentIdentity,
                canManage = canManage,
                canModerate = canModerate,
                actions = panelActions,
                postAuthor = postAuthor,
                collapsed = collapsed,
            )
            if (others > 0) {
                item(key = "toggle") {
                    MochiTextButton(onClick = { showAll = !showAll }) {
                        Text(
                            if (showAll) stringResource(MochiR.string.lightbox_comments_only)
                            else pluralStringResource(MochiR.plurals.lightbox_comments_others, others, LocalFormat.current.formatNumber(others))
                        )
                    }
                }
            }
        }
        if (canComment) {
            Reading(draftState) { text ->
                ComposeBar(
                    banner = destinationBanner(destination, replyTo?.let { replied ->
                        {
                            ReplyComposerBanner(
                                label = stringResource(
                                    R.string.forums_comment_replying_to,
                                    replied.name,
                                ),
                                preview = replied.body,
                                cancelLabel = stringResource(R.string.forums_comment_clear_reply),
                                onCancel = { onReplyTo(null) },
                            )
                        }
                    }),
                    value = text,
                    onValueChange = { value ->
                        draft = value
                        if (value.text.isBlank()) onDraftCleared()
                    },
                    onSend = {
                        val sent = draft.text
                        onSend(sent) {
                            if (draft.text == sent) draft = TextFieldValue("")
                        }
                    },
                    placeholder = stringResource(MochiR.string.lightbox_comment_placeholder),
                    isSending = isSending,
                    upload = upload,
                    sendLabel = stringResource(R.string.forums_comment_send),
                    attachments = ComposeBarAttachments(
                        pending = attachments,
                        onAdd = onAddAttachments,
                        onRemove = onRemoveAttachment,
                        resolveFileName = resolveFileName,
                        addLabel = stringResource(R.string.forums_post_attach),
                        fallbackLabel = stringResource(R.string.forums_attachment_file),
                        removeLabel = stringResource(R.string.forums_attachment_remove),
                    ),
                    requireText = true,
                    focusRequester = composerFocus,
                    windowInsets = ComposeBarDefaults.NoWindowInsets,
                )
            }
        }
    }
}

/**
 * A forum comment via the shared [CommentItem]; only the action row (votes,
 * reply, moderation overflow) differs from feeds.
 */
@Composable
internal fun CommentCard(
    comment: ForumComment,
    depth: Int,
    forumId: String,
    // One avatar address per author across the thread (authorAvatars).
    avatars: Map<String, OwnedAddress>,
    canEdit: Boolean,
    canModerate: Boolean,
    isAuthor: Boolean,
    onVote: (String) -> Unit,
    // Handed the text selected in the body, which the reply quotes, or null.
    onReply: (String?) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onApprove: () -> Unit,
    onRemove: () -> Unit,
    onRestore: () -> Unit,
    onReport: () -> Unit,
    onQuote: () -> Unit,
    onOpenAttachment: (String) -> Unit,
    onBlock: (String) -> Unit = {},
    onShare: () -> Unit = {},
    // Written by the post's author, and marked OP as on the web.
    op: Boolean = false,
    replies: Int = 0,
    collapsed: Boolean = false,
    onToggleCollapse: (() -> Unit)? = null,
    onCollapseParent: (() -> Unit)? = null,
    highlighted: Boolean = false,
    isEditing: Boolean = false,
    editText: String = "",
    onEditTextChange: (String) -> Unit = {},
    onSaveEdit: () -> Unit = {},
    onCancelEdit: () -> Unit = {},
) {
    var showMenu by remember { mutableStateOf(false) }
    val anchor = comment.anchor
    // Reply quotes what is selected on the page, the post or any comment, as on the web.
    val view = LocalView.current
    val replyLabel = stringResource(R.string.forums_comment_reply)
    CommentItem(
        name = comment.name,
        body = comment.body,
        created = comment.created,
        edited = comment.edited,
        depth = depth,
        seed = comment.member,
        avatarUrl = avatars[comment.member] ?: commentAvatar(forumId, comment.post, comment.id),
        attachments = addressed(comment.attachments, "forums", forumId),
        attachmentUrl = { att -> attachmentModel(att.url, attachmentAddress("forums", forumId, att.id)) },
        attachmentThumbnailUrl = { att ->
            attachmentModel(att.thumbnailUrl, attachmentAddress("forums", forumId, att.id, "thumbnail"))
        },
        horizontalPadding = 12.dp,
        anchorThumbnailUrl = anchor.takeIf { it.isNotEmpty() }
            ?.let { attachmentAddress("forums", forumId, it, "thumbnail") },
        anchorCaption = comment.attachmentCaption.orEmpty(),
        onOpenAnchor = anchor.takeIf { it.isNotEmpty() }?.let { { onOpenAttachment(it) } },
        collapsed = collapsed,
        replies = replies,
        onToggleCollapse = onToggleCollapse,
        onCollapseParent = onCollapseParent,
        highlighted = highlighted,
        badge = if (op) stringResource(R.string.forums_comment_op) else null,
        isEditing = isEditing,
        editText = editText,
        onEditTextChange = onEditTextChange,
        onSaveEdit = onSaveEdit,
        onCancelEdit = onCancelEdit,
        selectionAction = if (comment.canComment) SelectionAction(replyLabel) { selected -> onReply(selected) } else null,
    ) {
        PostBadges(status = comment.status)
        // Same reaction row as the post: like · dislike, filled for the viewer's
        // own vote, tappable only with vote rights.
        PostReaction(
            icon = if (comment.userVote == "up") Icons.Filled.ThumbUp
                   else Icons.Outlined.ThumbUp,
            contentDescription = stringResource(R.string.forums_post_vote_up),
            count = comment.up,
            onClick = if (comment.canVote) {
                { onVote(if (comment.userVote == "up") "" else "up") }
            } else {
                null
            },
        )
        PostReaction(
            icon = if (comment.userVote == "down") Icons.Filled.ThumbDown
                   else Icons.Outlined.ThumbDown,
            contentDescription = stringResource(R.string.forums_post_vote_down),
            count = comment.down,
            onClick = if (comment.canVote) {
                { onVote(if (comment.userVote == "down") "" else "down") }
            } else {
                null
            },
        )
        if (comment.canComment) {
            MochiIconButton(onClick = { onReply(windowSelection(view)) }, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.AutoMirrored.Outlined.Reply,
                    contentDescription = stringResource(R.string.forums_comment_reply),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        CommentAction(
            icon = Icons.Outlined.Share,
            contentDescription = stringResource(MochiR.string.comment_share),
            onClick = onShare,
        )
        Box {
            MochiIconButton(onClick = { showMenu = true }, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Default.MoreHoriz,
                    contentDescription = stringResource(MochiR.string.common_more_options),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            MochiDropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                if (canEdit) {
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.forums_comment_edit)) },
                        onClick = { showMenu = false; onEdit() },
                        leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                    )
                }
                if (canModerate) {
                    if (comment.status == "pending") {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.forums_comment_approve)) },
                            onClick = { showMenu = false; onApprove() },
                            leadingIcon = { Icon(Icons.Outlined.Check, contentDescription = null) },
                        )
                    }
                    if (comment.status == "removed") {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.forums_comment_restore)) },
                            onClick = { showMenu = false; onRestore() },
                            leadingIcon = { Icon(Icons.Outlined.Restore, contentDescription = null) },
                        )
                    } else {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.forums_comment_remove)) },
                            onClick = { showMenu = false; onRemove() },
                            leadingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                        )
                    }
                }
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.forums_comment_quote)) },
                    onClick = { showMenu = false; onQuote() },
                    leadingIcon = { Icon(Icons.Outlined.FormatQuote, contentDescription = null) },
                )
                if (!isAuthor) {
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.forums_comment_report)) },
                        onClick = { showMenu = false; onReport() },
                        leadingIcon = { Icon(Icons.Outlined.Report, contentDescription = null) },
                    )
                }
                if (canEdit) {
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.forums_comment_delete)) },
                        onClick = { showMenu = false; onDelete() },
                        leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                    )
                }
                BlockItems(member = comment.member, onDismiss = { showMenu = false }, onBlock = onBlock)
            }
        }
    }
}


/**
 * A comment's own words with its leading "> " quote block dropped, so quoting
 * it does not nest the older quote. Only a leading block is dropped - a
 * blockquote further down is the author's own. Falls back to the whole body
 * when the comment is nothing but a quote.
 */
private fun withoutQuote(body: String): String {
    val lines = body.split("\n")
    if (lines.firstOrNull()?.startsWith(">") != true) return body
    val own = lines.dropWhile { line -> line.startsWith(">") }
        .dropWhile { line -> line.isBlank() }
        .joinToString("\n")
    return own.ifBlank { body }
}

private fun quoteText(body: String, currentDraft: String): String {
    val trimmed = body.trim()
    if (trimmed.isEmpty()) return currentDraft
    val quoted = trimmed.split("\n").joinToString("\n") { line ->
        if (line.isBlank()) ">" else "> $line"
    } + "\n\n"
    return if (currentDraft.isBlank()) quoted else "$quoted$currentDraft"
}

