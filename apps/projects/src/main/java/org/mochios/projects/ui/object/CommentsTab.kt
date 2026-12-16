// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.mochios.android.util.attachmentModel
import org.mochios.android.api.OwnedAddress
import org.mochios.android.R as MochiR
import org.mochios.android.files.Upload
import org.mochios.android.model.Comment
import org.mochios.android.ui.components.CommentActions
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.ui.components.CommentItem as SharedCommentItem
import org.mochios.android.ui.components.ComposeBar
import org.mochios.android.ui.components.ComposeBarAttachments
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.MentionSuggestion
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.Reading
import org.mochios.android.ui.components.ReplyComposerBanner
import org.mochios.android.ui.components.SelectionAction
import org.mochios.android.ui.components.rememberReplyFocus
import org.mochios.android.ui.components.replyCount
import org.mochios.android.ui.components.windowSelection
import org.mochios.android.format.personName
import org.mochios.android.util.fingerprint
import org.mochios.android.util.addressed
import org.mochios.android.util.attachmentAddress
import org.mochios.projects.R

@Composable
fun CommentsTab(
    comments: List<Comment>,
    /** The signed-in person, who may edit and delete their own comments. */
    currentUserId: String?,
    projectId: String,
    /** Holds the unsent comment and any edit under way, past this tab's own life. */
    drafts: CommentDrafts,
    /** The object commented on, which the unsent comment is kept under. */
    target: String,
    onCreateComment: (String, String?, List<Uri>) -> Unit,
    /** Whether the reader may comment; without it the composer is not shown. */
    canComment: Boolean = true,
    resolveFileName: suspend (Uri) -> String,
    onUpdateComment: (String, String) -> Unit,
    onDeleteComment: (String) -> Unit,
    onSearchUsers: (suspend (String) -> List<MentionSuggestion>)? = null,
    /** The files of a comment being sent, shown in the composer until it is in. */
    upload: Upload? = null,
    // Builds the avatar proxy path for a commenter. Should return a
    // server-relative path to the projects app's proxy action, e.g.
    // "/projects/<project>/-/comment/<comment.id>/asset/avatar".
    avatarUrlBuilder: ((Comment) -> OwnedAddress?)? = null
) {
    val context = LocalContext.current
    val draftState = remember(drafts, target) { derivedStateOf { drafts.draft(target) } }
    val defaultName = stringResource(R.string.projects_attachment_default_name)

    Column(modifier = Modifier.fillMaxSize()) {
        // Comment list — takes the remaining height so the composer stays pinned
        // to the bottom, matching the feeds comment composer.
        if (comments.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.projects_comment_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                items(comments, key = { comment -> comment.id }) { comment ->
                    CommentItem(
                        comment = comment,
                        depth = 0,
                        projectId = projectId,
                        avatarUrlBuilder = avatarUrlBuilder,
                        drafts = drafts,
                        currentUserId = currentUserId,
                        canComment = canComment,
                        onReply = if (canComment) {
                            { id, selected -> drafts.reply(target, id, selected) }
                        } else {
                            null
                        },
                        onEdit = onUpdateComment,
                        onDelete = onDeleteComment
                    )
                }
            }
        }

        if (canComment) Reading(draftState) { draft ->
            val replyTarget = draft.reply?.let { id -> findComment(comments, id) }
            ComposeBar(
                value = draft.text,
                onValueChange = { value -> drafts.update(target) { it.copy(text = value) } },
                onSend = {
                    val sending = drafts.draft(target)
                    onCreateComment(sending.text, sending.reply, sending.files)
                    drafts.clear(target)
                },
                placeholder = stringResource(R.string.projects_comment_placeholder),
                sendLabel = stringResource(R.string.projects_comment_send),
                requireText = true,
                attachments = ComposeBarAttachments(
                    pending = draft.files,
                    onAdd = { uris -> drafts.update(target) { it.copy(files = it.files + uris) } },
                    onRemove = { uri -> drafts.update(target) { it.copy(files = it.files - uri) } },
                    resolveFileName = resolveFileName,
                    addLabel = stringResource(R.string.projects_comment_attach),
                    fallbackLabel = defaultName,
                    removeLabel = stringResource(R.string.projects_comment_remove_attachment),
                ),
                onSearchMentions = onSearchUsers,
                upload = upload,
                banner = replyTarget?.let { comment ->
                    {
                        ReplyComposerBanner(
                            label = stringResource(
                                R.string.projects_comment_replying_to,
                                personName(comment.name, fingerprint(comment.authorId)),
                            ),
                            preview = comment.markdownSource.ifBlank { comment.text },
                            cancelLabel = stringResource(R.string.projects_comment_clear_reply),
                            onCancel = { drafts.update(target) { it.copy(reply = null) } },
                        )
                    }
                },
                focusRequester = rememberReplyFocus(replyTarget?.id),
                windowInsets = ComposeBarDefaults.NoWindowInsets,
            )
        }
    }
}

/**
 * The comment with this id, wherever it sits in the thread.
 *
 * @param comments The thread roots to search.
 * @param id The comment being looked for.
 * @return The comment, or null when it is no longer in the thread.
 */
private fun findComment(comments: List<Comment>, id: String): Comment? {
    for (comment in comments) {
        if (comment.id == id) return comment
        val found = findComment(comment.children, id)
        if (found != null) return found
    }
    return null
}

@Composable
private fun CommentItem(
    comment: Comment,
    depth: Int,
    projectId: String,
    avatarUrlBuilder: ((Comment) -> OwnedAddress?)?,
    drafts: CommentDrafts,
    currentUserId: String?,
    /** Whether the reader may comment, which editing and deleting their own comments needs too. */
    canComment: Boolean,
    /**
     * Null where the reader may not comment, so there is nothing to reply with.
     * Handed the comment and the text selected on the page, which the reply quotes, or null.
     */
    onReply: ((String, String?) -> Unit)?,
    onEdit: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    // Folds the comment this one replies to, from the thread line beside it.
    onCollapseParent: (() -> Unit)? = null,
) {
    val edit = drafts.edit(comment.id)
    // The server refuses an edit or a delete without comment access.
    val mine = canComment && currentUserId != null && comment.authorId == currentUserId
    var collapsed by rememberSaveable(comment.id) { mutableStateOf(false) }
    val replies = remember(comment) { replyCount(comment) { it.children } }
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
        avatarUrl = avatarUrlBuilder?.invoke(comment),
        attachments = addressed(comment.attachments, "projects", projectId),
        attachmentUrl = { att ->
            attachmentModel(att.url, attachmentAddress("projects", projectId, att.id))
        },
        attachmentThumbnailUrl = { att ->
            attachmentModel(att.thumbnailUrl, attachmentAddress("projects", projectId, att.id, "thumbnail"))
        },
        isEditing = edit != null,
        editText = edit ?: comment.text,
        onEditTextChange = { value -> drafts.edit(comment.id, value) },
        onSaveEdit = {
            drafts.edit(comment.id)?.let { text -> onEdit(comment.id, text) }
            drafts.edit(comment.id, null)
        },
        onCancelEdit = { drafts.edit(comment.id, null) },
        collapsed = collapsed,
        replies = replies,
        onToggleCollapse = if (replies > 0) ({ collapsed = !collapsed }) else null,
        onCollapseParent = onCollapseParent,
        selectionAction = onReply?.let { reply -> SelectionAction(replyLabel) { selected -> reply(comment.id, selected) } },
    ) {
        CommentActions(
            onReply = onReply?.let { reply -> { reply(comment.id, windowSelection(view)) } },
            onEdit = { drafts.edit(comment.id, comment.text) }.takeIf { mine },
            onDelete = { onDelete(comment.id) }.takeIf { mine },
        )
    }

    if (collapsed) return
    comment.children.forEach { child ->
        CommentItem(
            comment = child,
            depth = depth + 1,
            projectId = projectId,
            avatarUrlBuilder = avatarUrlBuilder,
            drafts = drafts,
            currentUserId = currentUserId,
            canComment = canComment,
            onReply = onReply,
            onEdit = onEdit,
            onDelete = onDelete,
            onCollapseParent = { collapsed = true },
        )
    }
}

