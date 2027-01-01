// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.mochios.android.util.attachmentModel
import org.mochios.android.api.OwnedAddress
import org.mochios.android.R as MochiR
import org.mochios.android.files.Upload
import org.mochios.android.files.rememberFileLabel
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.ui.components.CommentActions
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.ui.components.CommentItem as SharedCommentItem
import org.mochios.android.ui.components.ComposeBar
import org.mochios.android.ui.components.ComposeBarAttachments
import org.mochios.android.ui.components.ComposeBarDefaults
import org.mochios.android.ui.components.FileKindPreview
import org.mochios.android.ui.components.InlineErrorState
import org.mochios.android.ui.components.LoadState
import org.mochios.android.ui.components.MentionSuggestion
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.Reading
import org.mochios.android.ui.components.ReplyComposerBanner
import org.mochios.android.ui.components.SelectionAction
import org.mochios.android.ui.components.UploadProgress
import org.mochios.android.ui.components.rememberFileKind
import org.mochios.android.ui.components.rememberReplyFocus
import org.mochios.android.ui.components.replyCount
import org.mochios.android.ui.components.windowSelection
import org.mochios.android.ui.theme.LocalSpacing
import org.mochios.android.format.personName
import org.mochios.android.util.fingerprint
import org.mochios.android.util.addressed
import org.mochios.android.util.attachmentAddress
import org.mochios.projects.R

/**
 * A comment edit as Save sends it: the comment, its new [text], the ids of its
 * attachments to delete, and the picked files to add to them.
 */
data class CommentEdit(
    val comment: String,
    val text: String,
    val remove: List<String> = emptyList(),
    val files: List<Uri> = emptyList(),
)

/**
 * The attachment side of the comment edits under way, by comment: the ids of
 * its attachments taken off and the files picked to add. Held beside the
 * [CommentDrafts] that keep each edit's text, by the same holder, so an edit's
 * files outlive the tab as its text does.
 */
class CommentEdits {
    private val removals = mutableStateMapOf<String, Set<String>>()
    private val additions = mutableStateMapOf<String, List<Uri>>()

    /** The ids of [comment]'s attachments its edit takes off. */
    fun removed(comment: String): Set<String> = removals[comment].orEmpty()

    /** The files the edit of [comment] adds. */
    fun added(comment: String): List<Uri> = additions[comment].orEmpty()

    /** Takes [attachment] off [comment] when its edit is saved. */
    fun remove(comment: String, attachment: String) {
        removals[comment] = removed(comment) + attachment
    }

    /** Adds [files] to the edit of [comment]. */
    fun add(comment: String, files: List<Uri>) {
        additions[comment] = added(comment) + files
    }

    /** Drops a picked [file] from the edit of [comment]. */
    fun drop(comment: String, file: Uri) {
        additions[comment] = added(comment) - file
    }

    /** Forgets the edit of [comment], saved or cancelled. */
    fun clear(comment: String) {
        removals.remove(comment)
        additions.remove(comment)
    }
}

/** No edit's files are being sent, for a tab given no view model's. */
private val NOTHING_SENT: StateFlow<Upload?> = MutableStateFlow(null)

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
    /** Saves an edit; the second argument ends it once the server has it, so a refused edit stays open. */
    onUpdateComment: (CommentEdit, () -> Unit) -> Unit,
    onDeleteComment: (String) -> Unit,
    /** Where the first reading of [comments] stands; [onRetry] asks for them again after a failed one. */
    load: LoadState = LoadState.Idle,
    onRetry: () -> Unit = {},
    onSearchUsers: (suspend (String) -> List<MentionSuggestion>)? = null,
    /** The files of a comment being sent, shown in the composer until it is in. */
    upload: Upload? = null,
    /** The files of the edits under way, held with [drafts] so they outlive the tab too. */
    edits: CommentEdits = remember { CommentEdits() },
    /** The files an edit of a comment is saving, by comment, shown in its editor until they are in. */
    editUpload: (String) -> StateFlow<Upload?> = { NOTHING_SENT },
    /** Comments whose edit is being saved, whose editor holds still until it is answered. */
    saving: Set<String> = emptySet(),
    // Builds the avatar proxy path for a commenter. Should return a
    // server-relative path to the projects app's proxy action, e.g.
    // "/projects/<project>/-/comment/<comment.id>/asset/avatar".
    avatarUrlBuilder: ((Comment) -> OwnedAddress?)? = null
) {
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
                when (load) {
                    LoadState.Loading -> CircularProgressIndicator()
                    is LoadState.Failed -> InlineErrorState(error = load.error, onRetry = onRetry)
                    LoadState.Idle -> Text(
                        text = stringResource(R.string.projects_comment_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
                        edits = edits,
                        editUpload = editUpload,
                        saving = saving,
                        resolveFileName = resolveFileName,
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
    edits: CommentEdits,
    editUpload: (String) -> StateFlow<Upload?>,
    saving: Set<String>,
    resolveFileName: suspend (Uri) -> String,
    currentUserId: String?,
    /** Whether the reader may comment, which editing and deleting their own comments needs too. */
    canComment: Boolean,
    /**
     * Null where the reader may not comment, so there is nothing to reply with.
     * Handed the comment and the text selected on the page, which the reply quotes, or null.
     */
    onReply: ((String, String?) -> Unit)?,
    onEdit: (CommentEdit, () -> Unit) -> Unit,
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
    val attachments = addressed(comment.attachments, "projects", projectId)
    val attachmentUrl = { att: Attachment ->
        attachmentModel(att.url, attachmentAddress("projects", projectId, att.id))
    }
    val thumbnailUrl = { att: Attachment ->
        attachmentModel(att.thumbnailUrl, attachmentAddress("projects", projectId, att.id, "thumbnail"))
    }
    // The edit's text and files end together, saved or cancelled.
    val close = {
        drafts.edit(comment.id, null)
        edits.clear(comment.id)
    }

    SharedCommentItem(
        name = comment.name,
        body = comment.text,
        created = comment.created,
        edited = comment.edited,
        depth = depth,
        seed = comment.authorId,
        avatarUrl = avatarUrlBuilder?.invoke(comment),
        attachments = attachments,
        attachmentUrl = attachmentUrl,
        attachmentThumbnailUrl = thumbnailUrl,
        isEditing = edit != null,
        editText = edit ?: comment.text,
        onEditTextChange = { value -> drafts.edit(comment.id, value) },
        onSaveEdit = {
            drafts.edit(comment.id)?.let { text ->
                val removed = edits.removed(comment.id)
                onEdit(
                    CommentEdit(
                        comment = comment.id,
                        text = text,
                        // Only ids the comment still has: the server refuses
                        // the whole edit for one it does not.
                        remove = comment.attachments.map { att -> att.id }.filter { id -> id in removed },
                        files = edits.added(comment.id),
                    ),
                    close,
                )
            }
        },
        onCancelEdit = close,
        editEnabled = comment.id !in saving,
        editAttachments = {
            val sending by remember(comment.id) { editUpload(comment.id) }.collectAsState()
            val removed = edits.removed(comment.id)
            EditAttachments(
                attachments = attachments.filter { att -> att.id !in removed },
                attachmentUrl = attachmentUrl,
                thumbnailUrl = thumbnailUrl,
                files = edits.added(comment.id),
                resolveFileName = resolveFileName,
                upload = sending,
                enabled = comment.id !in saving,
                onRemove = { id -> edits.remove(comment.id, id) },
                onAdd = { uris -> edits.add(comment.id, uris) },
                onDrop = { uri -> edits.drop(comment.id, uri) },
            )
        },
        collapsed = collapsed,
        replies = replies,
        onToggleCollapse = if (replies > 0) ({ collapsed = !collapsed }) else null,
        onCollapseParent = onCollapseParent,
        selectionAction = onReply?.let { reply -> SelectionAction(replyLabel) { selected -> reply(comment.id, selected) } },
    ) {
        CommentActions(
            onReply = onReply?.let { reply -> { reply(comment.id, windowSelection(view)) } },
            onEdit = {
                edits.clear(comment.id)
                drafts.edit(comment.id, comment.text)
            }.takeIf { mine },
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
            edits = edits,
            editUpload = editUpload,
            saving = saving,
            resolveFileName = resolveFileName,
            currentUserId = currentUserId,
            canComment = canComment,
            onReply = onReply,
            onEdit = onEdit,
            onDelete = onDelete,
            onCollapseParent = { collapsed = true },
        )
    }
}

/**
 * What a comment being edited carries, between its text and Save: the
 * attachments it keeps, each taken off by a tap, then the files picked to add,
 * after the composer's button for picking them. While the save sends files,
 * the chips hold still over its progress.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditAttachments(
    attachments: List<Attachment>,
    attachmentUrl: (Attachment) -> Any?,
    thumbnailUrl: (Attachment) -> Any?,
    files: List<Uri>,
    resolveFileName: suspend (Uri) -> String,
    upload: Upload?,
    // False while the edit is being saved, with or without files.
    enabled: Boolean,
    onRemove: (String) -> Unit,
    onAdd: (List<Uri>) -> Unit,
    onDrop: (Uri) -> Unit,
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        onAdd(uris)
    }
    val removeLabel = stringResource(R.string.projects_comment_remove_attachment)
    val fallback = stringResource(R.string.projects_attachment_default_name)
    val spacing = LocalSpacing.current
    val open = enabled && upload == null
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MochiIconButton(onClick = { picker.launch("*/*") }, enabled = open) {
                Icon(Icons.Default.AttachFile, contentDescription = stringResource(R.string.projects_comment_attach))
            }
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(spacing.gap(8.dp)),
                verticalArrangement = Arrangement.spacedBy(spacing.gap(4.dp)),
            ) {
                attachments.forEach { attachment ->
                    EditChip(
                        label = attachment.name.ifBlank { fallback },
                        removeLabel = removeLabel,
                        enabled = open,
                        onRemove = { onRemove(attachment.id) },
                    ) {
                        FileKindPreview(
                            kind = attachment.fileKind,
                            model = thumbnailUrl(attachment),
                            videoModel = attachmentUrl(attachment),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                files.forEach { uri ->
                    val label = rememberFileLabel(uri, resolveFileName, fallback)
                    EditChip(
                        label = label,
                        removeLabel = removeLabel,
                        enabled = open,
                        onRemove = { onDrop(uri) },
                    ) {
                        FileKindPreview(kind = rememberFileKind(uri, label), model = uri, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
        if (upload != null) {
            UploadProgress(upload, modifier = Modifier.padding(horizontal = spacing.gap(4.dp)))
        }
    }
}

/** One file of a comment being edited, taken off by a tap, as the composer's are. */
@Composable
private fun EditChip(
    label: String,
    removeLabel: String,
    enabled: Boolean,
    onRemove: () -> Unit,
    preview: @Composable () -> Unit,
) {
    AssistChip(
        onClick = onRemove,
        enabled = enabled,
        label = {
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingIcon = preview,
        trailingIcon = {
            Icon(Icons.Default.Close, contentDescription = removeLabel, modifier = Modifier.size(14.dp))
        },
    )
}
