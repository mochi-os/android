// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.mochios.android.model.Comment
import org.mochios.android.ui.components.ComposeBar
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.Reading
import org.mochios.android.ui.components.rememberCollapsedComments
import org.mochios.android.ui.components.rememberReplyFocus
import org.mochios.android.util.shareLink
import org.mochios.feeds.R
import org.mochios.feeds.model.Post
import org.mochios.feeds.ui.component.CommentItem
import org.mochios.feeds.ui.component.threadRows
import org.mochios.feeds.ui.component.commentAvatar
import org.mochios.feeds.ui.component.commenterAvatars
import org.mochios.feeds.ui.component.stripHtml
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat

/**
 * The comment thread for one image, in the lightbox's comments panel: the
 * post's real thread filtered to comments anchored to this image (the rest
 * behind a toggle), with new comments anchored to it automatically. The draft
 * is the ViewModel's - one draft whether written here or below the post.
 */
@Composable
internal fun AttachmentComments(
    post: Post,
    attachmentId: String,
    viewModel: PostDetailViewModel,
    canComment: Boolean,
    onDeleteComment: (String) -> Unit,
) {
    val editingCommentId by viewModel.editingCommentId.collectAsState()
    val editCommentText by viewModel.editCommentText.collectAsState()
    val retrying by viewModel.retrying.collectAsState()
    val currentUserId by viewModel.currentUserId.collectAsState()
    val permissions by viewModel.permissions.collectAsState()
    val commentText = viewModel.commentText.collectAsState()
    val commentAttachments by viewModel.commentAttachments.collectAsState()
    val isSendingComment by viewModel.isSendingComment.collectAsState()
    val commentUpload by viewModel.commentUpload.collectAsState()
    val replyingTo by viewModel.replyingTo.collectAsState()

    var showAll by rememberSaveable(attachmentId) { mutableStateOf(false) }
    val collapsed = rememberCollapsedComments()
    val context = LocalContext.current
    val shareTitle = stringResource(MochiR.string.comment_share)

    // Anchors live on top-level comments; a reply inherits its parent's context.
    val anchored = remember(post.comments, attachmentId) {
        post.comments.filter { comment -> comment.anchor == attachmentId }
    }
    val others = post.comments.size - anchored.size
    val shown = remember(showAll, post.comments, anchored, collapsed.ids) {
        threadRows(if (showAll) post.comments else anchored, collapsed.ids)
    }
    val avatars = remember(post.comments) {
        commenterAvatars(post.comments, viewModel.feedId, viewModel.postId)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
            if (shown.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(MochiR.string.lightbox_comments_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }
            }
            // A commenter chooses the id; prefixed, it cannot take the key of a fixed row.
            items(shown.size, key = { "comment/" + shown[it].comment.id }) { index ->
                val row = shown[index]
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
                    onReply = if (canComment) {
                        { selected -> viewModel.startReply(comment.id, selected) }
                    } else {
                        null
                    },
                    onEdit = { viewModel.startEditComment(comment.id, stripHtml(comment.text)) },
                    onDelete = { onDeleteComment(comment.id) },
                    onReact = { reaction -> viewModel.reactToComment(comment.id, reaction) },
                    canManage = permissions.manage,
                    isMine = currentUserId != null && comment.authorId == currentUserId,
                    onShare = {
                        shareLink(context, viewModel.commentLink(comment.id), post.feedName.ifEmpty { shareTitle })
                    },
                    replies = row.replies,
                    collapsed = comment.id in collapsed,
                    onToggleCollapse = if (row.replies > 0) ({ collapsed.toggle(comment.id) }) else null,
                    onCollapseParent = row.parent?.let { parent -> { collapsed.collapse(parent) } },
                    onRetry = { viewModel.retryComment(comment) },
                    retrying = comment.id in retrying,
                )
            }
            if (others > 0) {
                item(key = "toggle") {
                    MochiTextButton(
                        onClick = { showAll = !showAll },
                        modifier = Modifier.padding(horizontal = 8.dp)
                    ) {
                        Text(
                            if (showAll) stringResource(MochiR.string.lightbox_comments_only)
                            else pluralStringResource(MochiR.plurals.lightbox_comments_others, others, LocalFormat.current.formatNumber(others))
                        )
                    }
                }
            }
        }
        if (canComment) {
            // Looked for in the whole thread: a reply to a comment that is not
            // about this image still shows its banner.
            val replyTarget = findComment(post.comments, replyingTo)
            Reading(commentText) { text ->
                ComposeBar(
                    value = text,
                    onValueChange = { viewModel.setCommentText(it) },
                    onSend = { viewModel.sendComment(anchor = attachmentId) },
                    placeholder = stringResource(MochiR.string.lightbox_comment_placeholder),
                    isSending = isSendingComment,
                    upload = commentUpload,
                    sendLabel = stringResource(R.string.feeds_send),
                    attachments = feedsCommentAttachments(
                        attachments = commentAttachments,
                        onAdd = { uris -> uris.forEach { viewModel.addCommentAttachment(it) } },
                        onRemove = { viewModel.removeCommentAttachment(it) },
                        resolveFileName = viewModel::fileName,
                    ),
                    // A comment needs a body; attachments alone will not do.
                    requireText = true,
                    onSearchMentions = { viewModel.searchMembers(it) },
                    windowInsets = ComposeBarDefaults.NoWindowInsets,
                    banner = feedsReplyBanner(
                        replyTarget,
                        { viewModel.setReplyingTo(null) },
                    ),
                    focusRequester = rememberReplyFocus(replyTarget?.id),
                )
            }
        }
    }
}

/** Every comment in the trees, replies included - what the lightbox count shows for an image. */
internal fun anchoredCommentCount(comments: List<Comment>, attachmentId: String): Int =
    org.mochios.feeds.ui.component.countComments(comments.filter { it.anchor == attachmentId })
