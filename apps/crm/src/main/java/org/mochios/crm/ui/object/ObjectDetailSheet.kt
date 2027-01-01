// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.`object`

import org.mochios.android.api.OwnedAddress
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.userMessage
import org.mochios.android.model.canComment
import org.mochios.android.model.canCreate
import org.mochios.android.model.canWrite
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.MochiEditorSheet
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiSheetHeader
import org.mochios.android.ui.components.MochiTab
import org.mochios.android.ui.components.MochiTabRow
import org.mochios.android.ui.components.SaveStatusIndicator
import org.mochios.crm.R
import org.mochios.crm.model.CrmDetails
import org.mochios.crm.model.Activity
import org.mochios.android.ui.components.addressByAuthor
import org.mochios.android.model.Comment
import org.mochios.android.util.segment
import org.mochios.android.R as MochiR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ObjectDetailSheet(
    crmId: String,
    objectId: String,
    crmDetails: CrmDetails,
    initialObject: org.mochios.crm.model.CrmObject? = null,
    onDismiss: () -> Unit,
    /**
     * Deletes this object. The sheet never deletes anything itself, so this is
     * a command, not a notification.
     */
    onDeleteObject: () -> Unit,
    onNavigateToObject: (String) -> Unit = {},
    /** Opens a copy of this object in the new-object form, which its Create makes. */
    onCopy: () -> Unit = {},
    viewModel: ObjectDetailViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val identity by viewModel.identity.collectAsState()
    val context = LocalContext.current
    var showOverflow by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    DisposableEffect(viewModel) {
        onDispose {
            viewModel.close()
        }
    }

    LaunchedEffect(crmId, objectId) {
        viewModel.loadWithInitialObject(crmId, objectId, initialObject, crmDetails.crm.access)
    }

    // A failed auto-save is otherwise invisible — the field keeps showing
    // the edited value. Surface it so the user knows to retry.
    LaunchedEffect(Unit) {
        viewModel.saveFailed.collect { error ->
            Toast.makeText(context, error.userMessage(), Toast.LENGTH_LONG).show()
        }
    }

    // Comment/attachment failures are otherwise invisible while the sheet is
    // open (uiState.error only renders when no object is loaded) — the input
    // clears and nothing appears. Surface the actual error.
    LaunchedEffect(Unit) {
        viewModel.actionFailed.collect { error ->
            Toast.makeText(context, error.userMessage(), Toast.LENGTH_LONG).show()
        }
    }

    MochiEditorSheet(onDismissRequest = onDismiss) {
        when {
            uiState.isLoading && uiState.obj == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }

            uiState.error != null && uiState.obj == null -> {
                // Same height as the loading branch above: the error state needs
                // room for its icon and retry button, which 200.dp would clip.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                ) {
                    ErrorState(
                        error = uiState.error!!,
                        onRetry = {
                            viewModel.loadWithInitialObject(
                                crmId,
                                objectId,
                                initialObject,
                                crmDetails.crm.access
                            )
                        }
                    )
                }
            }

            uiState.obj != null -> {
                val obj = uiState.obj!!
                val objClass = crmDetails.classes.find { it.id == obj.objectClass }
                val titleFieldId = objClass?.title?.takeIf { it.isNotBlank() }
                val title = titleFieldId?.let { obj.stringValue(it) }.orEmpty()
                    .ifBlank { stringResource(R.string.crm_untitled) }

                Column(modifier = Modifier.fillMaxSize()) {
                    MochiSheetHeader(
                        title = title,
                        subtitle = objClass?.name,
                        actions = {
                            MochiIconButton(onClick = { viewModel.toggleWatch() }) {
                                Icon(
                                    imageVector = if (uiState.isWatching) {
                                        Icons.Default.Visibility
                                    } else {
                                        Icons.Default.VisibilityOff
                                    },
                                    contentDescription = if (uiState.isWatching) {
                                        stringResource(R.string.crm_object_unwatch)
                                    } else {
                                        stringResource(R.string.crm_object_watch)
                                    }
                                )
                            }

                            // A copy is a new object and a delete changes
                            // one: both are writing, as on the web.
                            if (canWrite(crmDetails.crm.access)) Box {
                                MochiIconButton(onClick = { showOverflow = true }) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = stringResource(
                                            MochiR.string.common_more_options
                                        )
                                    )
                                }
                                MochiDropdownMenu(
                                    expanded = showOverflow,
                                    onDismissRequest = { showOverflow = false }
                                ) {
                                    if (canCreate(crmDetails.crm.access)) {
                                        MochiDropdownMenuItem(
                                            text = { Text(stringResource(MochiR.string.common_copy)) },
                                            onClick = {
                                                showOverflow = false
                                                onCopy()
                                            },
                                            leadingIcon = {
                                                Icon(Icons.Outlined.ContentCopy, contentDescription = null)
                                            },
                                        )
                                    }
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(MochiR.string.common_delete)) },
                                        onClick = {
                                            showOverflow = false
                                            showDeleteConfirm = true
                                        },
                                        leadingIcon = {
                                            Icon(Icons.Outlined.Delete, contentDescription = null)
                                        },
                                    )
                                }
                            }
                        }
                    )

                    SaveStatusIndicator(
                        status = uiState.saveStatus,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                    // Tabs match the web layout: attachments and links are
                    // inline sections of Properties, watch is the header Eye
                    // icon.
                    val tabs = listOf(
                        stringResource(R.string.crm_object_tab_properties),
                        stringResource(R.string.crm_object_tab_comments),
                        stringResource(R.string.crm_object_tab_activity),
                    )
                    MochiTabRow(
                        tabs = tabs.map { title -> MochiTab(title) },
                        selectedIndex = uiState.selectedTab,
                        onSelect = { index -> viewModel.selectTab(index) },
                        containerColor = Color.Transparent,
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // Tab content
                    // One avatar address per person on each tab: the routes name a
                    // comment or activity row, so building each row's own address
                    // fetched and cached the same picture once per row.
                    val commentAvatars = remember(uiState.comments, crmId) {
                        commentAvatars(uiState.comments, crmId)
                    }
                    val activityAvatars = remember(uiState.activity.entries, crmId) {
                        activityAvatars(uiState.activity.entries, crmId)
                    }
                    when (uiState.selectedTab) {
                        0 -> PropertiesTab(
                            obj = obj,
                            crmDetails = crmDetails,
                            viewModel = viewModel,
                            onNavigateToObject = onNavigateToObject,
                            crmId = crmId,
                        )
                        1 -> CommentsTab(
                            comments = uiState.comments,
                            currentUserId = identity,
                            crmId = crmId,
                            drafts = viewModel.drafts,
                            target = obj.id,
                            canComment = canComment(crmDetails.crm.access),
                            upload = remember(obj.id) {
                                viewModel.commentUpload(obj.id)
                            }.collectAsState().value,
                            onCreateComment = { content, parent, uris ->
                                viewModel.createComment(content, parent, uris)
                            },
                            resolveFileName = viewModel::fileName,
                            onUpdateComment = { edit, saved ->
                                viewModel.updateComment(edit, saved)
                            },
                            onDeleteComment = { id ->
                                viewModel.deleteComment(id)
                            },
                            load = uiState.commentsLoad,
                            onRetry = viewModel::loadComments,
                            onSearchUsers = { query -> viewModel.searchUsers(query) },
                            edits = viewModel.edits,
                            editUpload = viewModel::editUpload,
                            saving = viewModel.commentSaves.collectAsState().value,
                            avatarUrlBuilder = { comment ->
                                commentAvatars[comment.authorId] ?: commentAvatar(crmId, comment.id)
                            }
                        )
                        2 -> ActivityTab(
                            activity = uiState.activity,
                            crmDetails = crmDetails,
                            objectClass = obj.objectClass,
                            onLoadMore = { viewModel.loadOlderActivity() },
                            avatarUrlBuilder = { entry ->
                                activityAvatars[entry.user] ?: activityAvatar(crmId, entry.id)
                            }
                        )
                    }
                }
            }
        }
    }

    val deleting = uiState.obj
    if (showDeleteConfirm && deleting != null) {
        val titleField = crmDetails.classes.find { cls -> cls.id == deleting.objectClass }?.title
            ?.takeIf { field -> field.isNotBlank() }
        DeleteObjectDialog(
            title = titleField?.let { field -> deleting.stringValue(field) }.orEmpty()
                .ifBlank { stringResource(R.string.crm_untitled) },
            count = descendantCount(uiState.siblingObjects, deleting.id),
            onConfirm = {
                showDeleteConfirm = false
                onDeleteObject()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

/**
 * Where a commenter's avatar is served: under one of their comments on the
 * item. Null when an id, a peer's, cannot be one segment of the address
 * ([segment]).
 */
internal fun commentAvatar(crmId: String, commentId: String): OwnedAddress? {
    val crm = segment(crmId) ?: return null
    val comment = segment(commentId) ?: return null
    return OwnedAddress.of("/crm/$crm/-/comment/$comment/asset/avatar")
}

/**
 * Where a person's avatar is served from the activity tab: under one of their
 * rows. Null when an id, a peer's, cannot be one segment of the address
 * ([segment]).
 */
internal fun activityAvatar(crmId: String, activityId: String): OwnedAddress? {
    val crm = segment(crmId) ?: return null
    val activity = segment(activityId) ?: return null
    return OwnedAddress.of("/crm/$crm/-/activity/$activity/asset/avatar")
}

/**
 * One avatar address per commenter, from each one's first comment in reading
 * order, replies included. Any comment on the item answers with its author's
 * picture, so every listed comment may stand in.
 */
internal fun commentAvatars(comments: List<Comment>, crmId: String): Map<String, OwnedAddress> =
    addressByAuthor(comments, { it.authorId }, { commentAvatar(crmId, it.id) }, { it.children })

/** One avatar address per person across the activity tab, from their first row. */
internal fun activityAvatars(activity: List<Activity>, crmId: String): Map<String, OwnedAddress> =
    addressByAuthor(activity, { it.user }, { activityAvatar(crmId, it.id) })
