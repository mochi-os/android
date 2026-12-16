// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.component

import org.mochios.android.api.OwnedAddress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.mochios.android.util.attachmentModel
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.util.addressed
import org.mochios.android.util.attachmentAddress
import org.mochios.android.util.isWebUrl
import org.mochios.android.util.openWeb
import org.mochios.android.util.segment
import org.mochios.feeds.R
import org.mochios.android.R as MochiR
import org.mochios.android.model.Comment
import org.mochios.android.ui.components.CommentActions
import org.mochios.android.ui.components.CommentItem as SharedCommentItem
import org.mochios.android.ui.components.SelectionAction
import org.mochios.android.ui.components.windowSelection
import org.mochios.android.ui.components.addressByAuthor
import org.mochios.feeds.model.Post
import org.mochios.android.ui.components.ReactionBar

/**
 * One comment row, shared by the post-detail list and the feed card's inline
 * preview. [horizontalPadding] is 0 when the host already insets.
 */
@Composable
internal fun CommentItem(
    comment: Comment,
    depth: Int,
    avatarUrl: OwnedAddress?,
    feedId: String,
    isEditing: Boolean,
    editText: String,
    onEditTextChange: (String) -> Unit,
    onSaveEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    // Handed the text selected on the page, which the reply quotes, or null.
    // Null where the reader may not comment, so there is no composer to reply in.
    onReply: ((String?) -> Unit)?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReact: (String) -> Unit,
    canManage: Boolean,
    isMine: Boolean = false,
    horizontalPadding: Dp = 16.dp,
    // Opens the lightbox on the image an anchored comment is about, comments
    // showing; null hides the chip's tap (the chip itself still shows).
    onOpenAttachment: ((String) -> Unit)? = null,
    // The owner's mute, block or report of the person on another network
    // behind the comment; null where the viewer may not.
    onModerate: ((String) -> Unit)? = null,
    // Hands a link to the comment to the share sheet.
    onShare: (() -> Unit)? = null,
    // Folding, as the shared row describes it: the replies at every depth,
    // whether they are folded, and the taps that fold this comment and the
    // one it replies to.
    replies: Int = 0,
    collapsed: Boolean = false,
    onToggleCollapse: (() -> Unit)? = null,
    onCollapseParent: (() -> Unit)? = null,
    // The comment a shared link opens the post on.
    highlighted: Boolean = false,
    // Sends again the reader's comment the feed's owner never answered, and
    // whether that send is under way; null where it cannot be sent from here.
    onRetry: (() -> Unit)? = null,
    retrying: Boolean = false,
) {
    val anchor = comment.anchor
    val context = LocalContext.current
    val page = comment.page.orEmpty()
    // Reply quotes what is selected on the page, in this body or another, as on the web.
    val view = LocalView.current
    val replyLabel = stringResource(MochiR.string.comment_reply)
    SharedCommentItem(
        name = comment.name,
        body = comment.text,
        created = comment.created,
        edited = comment.edited,
        depth = depth,
        seed = comment.authorId,
        avatarUrl = avatarUrl,
        attachments = addressed(comment.attachments, "feeds", feedId),
        attachmentUrl = { att -> attachmentModel(att.url, attachmentAddress("feeds", feedId, att.id)) },
        attachmentThumbnailUrl = { att ->
            attachmentModel(att.thumbnailUrl, attachmentAddress("feeds", feedId, att.id, "thumbnail"))
        },
        isEditing = isEditing,
        editText = editText,
        onEditTextChange = onEditTextChange,
        onSaveEdit = onSaveEdit,
        onCancelEdit = onCancelEdit,
        horizontalPadding = horizontalPadding,
        anchorThumbnailUrl = anchor.takeIf { it.isNotEmpty() }
            ?.let { attachmentAddress("feeds", feedId, it, "thumbnail") },
        anchorCaption = comment.attachmentCaption.orEmpty(),
        onOpenAnchor = onOpenAttachment?.let { open -> { open(anchor) } },
        onName = if (isWebUrl(page)) ({ openWeb(context, page) }) else null,
        collapsed = collapsed,
        replies = replies,
        onToggleCollapse = onToggleCollapse,
        onCollapseParent = onCollapseParent,
        highlighted = highlighted,
        selectionAction = onReply?.takeIf { !comment.pending }
            ?.let { reply -> SelectionAction(replyLabel) { selected -> reply(selected) } },
    ) {
        // The reader's comment the feed's owner never answered is not on the
        // feed: it says so, with a way to send it again, and nothing more
        // than delete is offered on it.
        if (comment.pending) {
            Text(
                text = stringResource(R.string.feeds_comment_not_sent),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            if (onRetry != null) {
                MochiTextButton(onClick = onRetry, enabled = !retrying) {
                    if (retrying) {
                        CircularProgressIndicator(modifier = Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                    }
                    Text(stringResource(MochiR.string.common_retry))
                }
            }
            CommentActions(onDelete = onDelete.takeIf { canManage || isMine })
        } else {
            // Reactions and the action icons share one row: the ReactionBar
            // (pills + add) followed by reply, edit for the comment's author,
            // and delete for its author or a manager of the feed.
            CommentActions(
                onReply = onReply?.let { reply -> { reply(windowSelection(view)) } },
                onShare = onShare,
                onEdit = onEdit.takeIf { isMine },
                onDelete = onDelete.takeIf { canManage || isMine },
                reactions = {
                    ReactionBar(
                        reactions = toReactionCounts(comment.reactions, comment.myReaction),
                        onReact = onReact,
                        onRemoveReaction = { onReact("none") },
                        currentReaction = currentReactionType(comment.myReaction),
                    )
                },
            )
        }
        if (onModerate != null && outsider(comment)) {
            CommenterMenu(author = comment.name.ifEmpty { comment.authorId }, onModerate = onModerate)
        }
    }
}

/** The owner's ways with the person on another network behind a comment. */
@Composable
private fun CommenterMenu(author: String, onModerate: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        MochiIconButton(onClick = { open = true }, modifier = Modifier.size(32.dp)) {
            Icon(
                Icons.Outlined.MoreHoriz,
                contentDescription = stringResource(MochiR.string.common_more_options),
                modifier = Modifier.size(18.dp),
            )
        }
        MochiDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.feeds_mute_commenter, author)) },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.VolumeOff, contentDescription = null) },
                onClick = {
                    open = false
                    onModerate("mute")
                },
            )
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.feeds_block_commenter, author)) },
                leadingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                onClick = {
                    open = false
                    onModerate("block")
                },
            )
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.feeds_report_commenter, author)) },
                leadingIcon = { Icon(Icons.Outlined.Flag, contentDescription = null) },
                onClick = {
                    open = false
                    onModerate("report")
                },
            )
        }
    }
}

/**
 * A feeds thread in reading order for a LazyColumn, the replies of every
 * comment in [collapsed] left out.
 */
internal fun threadRows(comments: List<Comment>, collapsed: Set<String> = emptySet()) =
    org.mochios.android.ui.components.commentRows(comments, { it.id }, { it.children }, collapsed)

/**
 * Where a commenter's avatar is served: under one of their comments. Null when
 * an id, a peer's, cannot be one segment of the address ([segment]).
 */
internal fun commentAvatar(feedId: String, postId: String, commentId: String): OwnedAddress? {
    val feed = segment(feedId) ?: return null
    val post = segment(postId) ?: return null
    val comment = segment(commentId) ?: return null
    return OwnedAddress.of("/feeds/$feed/-/$post/$comment/asset/avatar")
}

/**
 * One avatar address per commenter, from each one's first comment in
 * [comments] on post [postId] of feed [feedId]. The route names a comment
 * rather than the person, so building each comment's own address had the
 * image cache fetch and store the same picture once per comment. Pass [found]
 * to carry one map across several posts. Every listed comment may stand in:
 * the route answers for any comment in a feed the viewer can see.
 */
internal fun commenterAvatars(
    comments: List<Comment>,
    feedId: String,
    postId: String,
    found: MutableMap<String, OwnedAddress> = mutableMapOf(),
): Map<String, OwnedAddress> = addressByAuthor(
    comments, { it.authorId }, { commentAvatar(feedId, postId, it.id) }, { it.children }, found,
)

/**
 * [commenterAvatars] across a timeline, each post's comments addressed under
 * its own feed, or [fallbackFeedId] where the post names none.
 */
internal fun timelineAvatars(posts: List<Post>, fallbackFeedId: String): Map<String, OwnedAddress> {
    val found = mutableMapOf<String, OwnedAddress>()
    for (post in posts) {
        val feedId = post.feedFingerprint.ifEmpty { post.feed }.ifEmpty { fallbackFeedId }
        commenterAvatars(post.comments, feedId, post.id, found)
    }
    return found
}

/**
 * Plain text from a comment body's limited HTML, to seed the edit field.
 */
internal fun stripHtml(html: String): String {
    return html
        .replace(Regex("<br\\s*/?>"), "\n")
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .trim()
}

/** Every comment in the trees, replies included - what a lightbox comments count shows. */
internal fun countComments(comments: List<Comment>): Int =
    comments.sumOf { 1 + countComments(it.children) }
