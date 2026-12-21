// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import org.mochios.android.api.OwnedAddress
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.mochios.android.R
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatRelativeTime
import org.mochios.android.model.Attachment
import org.mochios.android.ui.theme.LocalSpacing

/**
 * A single comment row: header, body, attachments, and a trailing [actions]
 * slot each feature fills differently. Nested replies ([depth] > 0) indent
 * behind a depth-coloured thread bar; an anchored comment shows its image as a
 * chip.
 *
 * A comment with replies collapses, as on the web: [onToggleCollapse] given, a
 * tap on the avatar or the header line folds its [replies] away, and a tap
 * anywhere on the folded row opens them again. The bar beside a reply sits
 * under its parent's avatar and is that comment's thread line, so a tap on it
 * calls [onCollapseParent]. The host keeps which comments are folded and
 * leaves their replies out of the list.
 */
@Composable
fun CommentItem(
    name: String,
    body: String,
    created: Long,
    depth: Int,
    seed: String,
    attachments: List<Attachment>,
    attachmentUrl: (Attachment) -> Any?,
    attachmentThumbnailUrl: (Attachment) -> Any?,
    modifier: Modifier = Modifier,
    avatarUrl: OwnedAddress? = null,
    edited: Long = 0,
    isEditing: Boolean = false,
    editText: String = "",
    onEditTextChange: (String) -> Unit = {},
    onSaveEdit: () -> Unit = {},
    onCancelEdit: () -> Unit = {},
    // The attachments of the comment being edited, drawn between its text and
    // Save, for an app whose edit can change them; see [CommentEditor].
    editAttachments: (@Composable () -> Unit)? = null,
    // False while the edit is being saved, which holds it as it was sent.
    editEnabled: Boolean = true,
    horizontalPadding: Dp = LocalSpacing.current.gap(16.dp),
    anchorThumbnailUrl: OwnedAddress? = null,
    anchorCaption: String = "",
    onOpenAnchor: (() -> Unit)? = null,
    // Opens the author's page, for a comment by a person on another network.
    onName: (() -> Unit)? = null,
    // Whether the replies are folded away, and how many there are at every
    // depth, for the folded row's summary.
    collapsed: Boolean = false,
    replies: Int = 0,
    // Folds or opens this comment's replies; null for a comment without any.
    onToggleCollapse: (() -> Unit)? = null,
    // Folds the comment this one replies to, from the thread line beside it.
    onCollapseParent: (() -> Unit)? = null,
    // The comment a thread is opened on, as a shared link opens it.
    highlighted: Boolean = false,
    // A short mark after the name, such as the post author's in a forum.
    badge: String? = null,
    // An item for the body's selection menu, such as a Reply that quotes the
    // selection: the selection's handles hang over [actions] and take a tap
    // meant for them.
    selectionAction: SelectionAction? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    // Replies are indented and marked with a coloured vertical bar so nested
    // conversations read as connected threads; the colour cycles by depth.
    val threadPalette = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.secondary,
    )
    val anonymous = stringResource(R.string.comment_anonymous)
    val displayName = name.ifEmpty { anonymous }
    val folded = collapsed && onToggleCollapse != null
    val collapseLabel = stringResource(R.string.common_collapse)
    val expandLabel = stringResource(R.string.common_expand)
    val highlight = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(8.dp)
    val spacing = LocalSpacing.current

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
    ) {
        if (depth > 0) {
            val lead = horizontalPadding + spacing.gap(16.dp) * (depth - 1).coerceAtMost(4)
            // The bar is 2dp; its touch area reaches a little to either side,
            // ending where the comment's own content begins.
            val reach = minOf(lead, 4.dp)
            Spacer(modifier = Modifier.width(lead - reach))
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(reach + spacing.gap(12.dp))
                    .then(
                        if (onCollapseParent != null) {
                            Modifier.clickable(
                                onClickLabel = collapseLabel,
                                role = Role.Button,
                                onClick = onCollapseParent,
                            )
                        } else {
                            Modifier
                        }
                    )
            ) {
                Box(
                    modifier = Modifier
                        .padding(start = reach)
                        .fillMaxHeight()
                        .width(2.dp)
                        .background(threadPalette[(depth - 1) % threadPalette.size])
                )
            }
        } else if (horizontalPadding > 0.dp) {
            Spacer(modifier = Modifier.width(horizontalPadding))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = horizontalPadding, top = spacing.gap(8.dp), bottom = spacing.gap(8.dp))
                .then(
                    if (highlighted) {
                        Modifier
                            .clip(shape)
                            .background(highlight.copy(alpha = 0.1f))
                            .border(1.dp, highlight.copy(alpha = 0.3f), shape)
                            .padding(horizontal = spacing.gap(10.dp), vertical = spacing.gap(6.dp))
                    } else {
                        Modifier
                    }
                )
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                // The avatar and the header line fold the replies away; the
                // name and the image chip keep their own taps. Folded, the
                // row is all there is, and a tap on it opens it again.
                modifier = if (onToggleCollapse != null && !isEditing) {
                    Modifier.then(if (folded) Modifier.fillMaxWidth() else Modifier).clickable(
                        onClickLabel = if (folded) expandLabel else collapseLabel,
                        onClick = onToggleCollapse,
                    )
                } else {
                    Modifier
                },
            ) {
                EntityAvatar(
                    name = displayName,
                    src = avatarUrl,
                    seed = seed,
                    size = 20.dp,
                )
                Spacer(modifier = Modifier.width(spacing.gap(6.dp)))
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (folded) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
                    modifier = if (onName != null) Modifier.clickable(onClick = onName) else Modifier,
                )
                if (badge != null) {
                    Spacer(modifier = Modifier.width(spacing.gap(6.dp)))
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = highlight,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(highlight.copy(alpha = 0.1f))
                            .padding(horizontal = spacing.gap(4.dp), vertical = spacing.gap(1.dp)),
                    )
                }
                Spacer(modifier = Modifier.width(spacing.gap(8.dp)))
                Text(
                    text = LocalFormat.current.formatRelativeTime(created),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (folded) {
                    Spacer(modifier = Modifier.width(spacing.gap(8.dp)))
                    Text(
                        text = pluralStringResource(
                            R.plurals.comment_collapsed_replies,
                            replies,
                            LocalFormat.current.formatNumber(replies),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = highlight,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!folded && edited > 0) {
                    Spacer(modifier = Modifier.width(spacing.gap(4.dp)))
                    Text(
                        text = stringResource(R.string.comment_edited),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!folded && anchorThumbnailUrl != null) {
                    Spacer(modifier = Modifier.width(spacing.gap(8.dp)))
                    AnchorChip(
                        thumbnailUrl = anchorThumbnailUrl,
                        caption = anchorCaption,
                        onClick = onOpenAnchor,
                    )
                }
            }

            if (folded) return@Column

            Spacer(modifier = Modifier.height(spacing.gap(4.dp)))

            if (isEditing) {
                CommentEditor(
                    text = editText,
                    onTextChange = onEditTextChange,
                    onCancel = onCancelEdit,
                    onSave = onSaveEdit,
                    attachments = editAttachments,
                    enabled = editEnabled,
                )
            } else {
                HtmlContent(
                    html = body,
                    modifier = Modifier.fillMaxWidth(),
                    selectionAction = selectionAction,
                )

                if (attachments.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(spacing.gap(4.dp)))
                    AttachmentGallery(
                        attachments = attachments,
                        urlBuilder = attachmentUrl,
                        thumbnailUrlBuilder = attachmentThumbnailUrl,
                        compact = true
                    )
                }

                Spacer(modifier = Modifier.height(spacing.gap(4.dp)))
                Row(verticalAlignment = Alignment.CenterVertically, content = actions)
            }
        }
    }
}

/**
 * The anchored image, small, beside a comment's time: its thumbnail and, when
 * it has one, its caption. Tappable when the host can open the image.
 */
@Composable
private fun AnchorChip(
    thumbnailUrl: OwnedAddress,
    caption: String,
    onClick: (() -> Unit)?,
) {
    val description = stringResource(R.string.comment_anchor_open)
    val spacing = LocalSpacing.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics { contentDescription = description }
    ) {
        MochiImage(
            model = thumbnailUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(4.dp)),
            shape = RoundedCornerShape(4.dp),
        )
        if (caption.isNotEmpty()) {
            Spacer(modifier = Modifier.width(spacing.gap(4.dp)))
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 128.dp)
            )
        }
    }
}

/**
 * Which comments of a thread are folded away. Saved with the screen, so a
 * rotation keeps them folded.
 */
@Stable
class CollapsedComments(initial: Set<String> = emptySet()) {
    var ids by mutableStateOf(initial)
        private set

    operator fun contains(id: String): Boolean = id in ids

    /** Fold [id]'s replies away, or open them again. */
    fun toggle(id: String) {
        ids = if (id in ids) ids - id else ids + id
    }

    /** Fold [id]'s replies away. */
    fun collapse(id: String) {
        ids = ids + id
    }
}

/** A [CollapsedComments] that lives as long as the screen, rotations included. */
@Composable
fun rememberCollapsedComments(): CollapsedComments = rememberSaveable(
    saver = listSaver(save = { it.ids.toList() }, restore = { CollapsedComments(it.toSet()) }),
) { CollapsedComments() }

/**
 * One row of a thread flattened for a LazyColumn.
 *
 * @property depth How deep the comment sits, 0 for one on the post.
 * @property parent The id of the comment it replies to, null at the top.
 * @property replies Its replies at every depth.
 */
data class CommentRow<T>(val comment: T, val depth: Int, val parent: String?, val replies: Int)

/**
 * A thread in reading order, each comment followed by its replies, leaving out
 * the replies of every comment in [collapsed]. A comment whose id has already
 * been listed is left out with its replies: ids come from peers, and a list
 * keyed by them cannot hold one twice.
 */
fun <T> commentRows(
    roots: List<T>,
    id: (T) -> String,
    children: (T) -> List<T>,
    collapsed: Set<String> = emptySet(),
): List<CommentRow<T>> {
    val rows = mutableListOf<CommentRow<T>>()
    val seen = mutableSetOf<String>()
    fun walk(comments: List<T>, depth: Int, parent: String?) {
        for (comment in comments) {
            val key = id(comment)
            if (!seen.add(key)) continue
            rows.add(CommentRow(comment, depth, parent, replyCount(comment, children)))
            if (key !in collapsed) walk(children(comment), depth + 1, key)
        }
    }
    walk(roots, 0, null)
    return rows
}

/** A comment's replies at every depth. */
fun <T> replyCount(comment: T, children: (T) -> List<T>): Int =
    children(comment).sumOf { 1 + replyCount(it, children) }

/**
 * The comment [target] names and its replies, wherever it sits in the thread;
 * null when it is not there.
 */
fun <T> findInThread(roots: List<T>, target: String, id: (T) -> String, children: (T) -> List<T>): T? {
    for (comment in roots) {
        if (id(comment) == target) return comment
        findInThread(children(comment), target, id, children)?.let { return it }
    }
    return null
}

/**
 * One asset address per author: [address] of the first row each author has in
 * [roots], in reading order with every reply. An author's avatar route names a
 * row rather than the person, so a list that built each row's own address had
 * the image cache fetch and store the same picture once per row. [address]
 * answers null for a row that may not stand in for its author, one the server
 * shows to some viewers only; seed [found] to put a row first, as a post goes
 * before its comments.
 */
fun <T, A : Any> addressByAuthor(
    roots: List<T>,
    author: (T) -> String,
    address: (T) -> A?,
    children: (T) -> List<T> = { emptyList() },
    found: MutableMap<String, A> = mutableMapOf(),
): Map<String, A> {
    fun walk(rows: List<T>) {
        for (row in rows) {
            val who = author(row)
            if (who.isNotEmpty() && who !in found) address(row)?.let { found[who] = it }
            walk(children(row))
        }
    }
    walk(roots)
    return found
}

/**
 * Above a thread opened on one comment: back to the whole discussion.
 */
@Composable
fun CommentThreadBack(onClick: () -> Unit, modifier: Modifier = Modifier) {
    MochiTextButton(onClick = onClick, modifier = modifier, tone = MochiButtonTone.Primary) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(LocalSpacing.current.gap(6.dp)))
        Text(stringResource(R.string.comment_all))
    }
}

/**
 * The editor a comment turns into while it is edited in place: the text, then
 * Cancel and Save beneath it on the right. Every app's comments edit through
 * this, so they all look and behave the same. Save is off while [text] is
 * blank. An app whose edit can change the comment's files passes
 * [attachments], drawn under the text, so Save sends both. While [enabled] is
 * false (the edit is being saved) nothing in it takes input, as on the web, so
 * text typed after Save is not lost when the save ends the edit.
 */
@Composable
fun CommentEditor(
    text: String,
    onTextChange: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
    attachments: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) {
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val shown = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
    KeepAboveKeyboard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            MochiTextField(
                value = shown,
                onValueChange = { value ->
                    field = value
                    onTextChange(value.text)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(rememberAutoFocus()),
                enabled = enabled,
                minLines = 2,
                maxLines = 8,
            )
            attachments?.invoke()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                MochiTextButton(onClick = onCancel, enabled = enabled) {
                    Text(stringResource(R.string.common_cancel))
                }
                MochiTextButton(onClick = onSave, enabled = enabled && text.isNotBlank()) {
                    Text(stringResource(R.string.common_save))
                }
            }
        }
    }
}

/**
 * A box that scrolls itself into view above the keyboard while a field in it
 * has focus. An edit box opened low in a comment list would otherwise
 * sit under the keyboard, since the list only scrolls the field and not the
 * buttons beside or below it.
 *
 * @param modifier The box's modifier.
 * @param content The box's content, holding the field.
 */
@Composable
fun KeepAboveKeyboard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val view = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, keyboard) {
        if (focused) {
            view.bringIntoView()
        }
    }
    Box(
        modifier = modifier
            .bringIntoViewRequester(view)
            .onFocusChanged { state -> focused = state.hasFocus },
    ) {
        content()
    }
}

/**
 * A focus requester that asks for focus once its field is on screen, so an
 * edit box opened under a comment is ready to type in.
 */
@Composable
fun rememberAutoFocus(): FocusRequester {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) {
        focus.requestFocus()
    }
    return focus
}

/**
 * A focus requester that puts the cursor in its field and raises the keyboard
 * each time [replyTo] is set, so Reply readies the composer at the bottom as a
 * chat app does.
 *
 * @param replyTo The comment replied to, or null when there is none.
 * @return The requester to give the composer's field.
 */
@Composable
fun rememberReplyFocus(replyTo: String?): FocusRequester {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(replyTo) {
        if (replyTo != null) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    return focus
}
