// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.newpost

import org.mochios.android.util.attachmentModel
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.R as MochiR
import org.mochios.android.api.userMessage
import org.mochios.android.files.rememberFileLabel
import org.mochios.android.model.Attachment
import org.mochios.android.ui.components.AttachmentCaptionDialog
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.FileKindPreview
import org.mochios.android.ui.components.HtmlContent
import org.mochios.android.ui.components.MarkdownPreviewSheet
import org.mochios.android.ui.components.MarkdownToolbar
import org.mochios.android.ui.components.MarkdownToolbarSeparator
import org.mochios.android.ui.components.MentionTextField
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.UploadProgress
import org.mochios.android.ui.components.rememberFileKind
import org.mochios.android.util.attachmentAddress
import org.mochios.forums.R
import org.mochios.forums.ui.components.CommunityDestination

/**
 * Compose or edit a forum post; edit mode when the back-stack carries a
 * `postId`.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NewPostScreen(
    onBack: () -> Unit,
    onPostCreated: (String, String) -> Unit,
    viewModel: NewPostViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val upload by viewModel.upload.collectAsState()
    val attachments by viewModel.attachments.collectAsState()
    val existingAttachments by viewModel.existingAttachments.collectAsState()
    val removedExistingIds by viewModel.removedExistingIds.collectAsState()
    val newCaptions by viewModel.newCaptions.collectAsState()
    val existingCaptions by viewModel.existingCaptions.collectAsState()
    val title by viewModel.title.collectAsState()
    val body by viewModel.body.collectAsState()
    val link by viewModel.link.collectAsState()
    val canSubmit by viewModel.canSubmit.collectAsState()
    val sensitive by viewModel.sensitive.collectAsState()
    val language by viewModel.language.collectAsState()
    val destination by viewModel.destination.collectAsState()
    var showPreview by remember { mutableStateOf(false) }
    // The toolbar marks up a selection, so the cursor has to live here rather
    // than inside the field.
    var bodyField by remember { mutableStateOf(TextFieldValue(body)) }
    LaunchedEffect(body) {
        if (body != bodyField.text) {
            bodyField = TextFieldValue(body, TextRange(body.length))
        }
    }
    val isEditing = viewModel.isEditing

    // Which attachment's caption is being edited: a saved attachment's id or
    // a staged file's Uri, with the display name for the dialog. null = closed.
    var captioning by remember { mutableStateOf<CaptionTarget?>(null) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris -> viewModel.addAttachments(uris) }

    LaunchedEffect(uiState.postSuccess) {
        if (uiState.postSuccess) {
            onPostCreated(uiState.createdForum.ifBlank { viewModel.forumId }, uiState.createdPost)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (isEditing) R.string.forums_post_edit_title
                            else R.string.forums_new_post
                        )
                    )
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
                    // In the bar rather than the markdown row: the preview shows
                    // the title as well, which is not the toolbar's field.
                    MochiIconButton(
                        onClick = { showPreview = true },
                        enabled = title.isNotBlank() || body.isNotBlank(),
                    ) {
                        Icon(
                            Icons.Filled.Visibility,
                            contentDescription = stringResource(MochiR.string.common_preview),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            // Posting sits under the thumb rather than in the far corner of the
            // bar, the way the wiki editor saves.
            Surface(color = MaterialTheme.colorScheme.surface) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .imePadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    upload?.let { sending ->
                        UploadProgress(sending)
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    MochiButton(
                        onClick = { viewModel.submit() },
                        // The view model's rule, the one submit keeps: a title,
                        // and words, a link or a file under it.
                        enabled = canSubmit,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (uiState.isPosting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text(
                                stringResource(
                                    if (isEditing) MochiR.string.common_save
                                    else R.string.forums_post_create_action
                                )
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        // An edit's form shows once the post has been read: until then it
        // holds none of the post's attachments or marks.
        when (val original = uiState.original) {
            Original.Loading -> {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                return@Scaffold
            }
            is Original.Failed -> {
                Box(Modifier.fillMaxSize().padding(padding)) {
                    ErrorState(error = original.error, onRetry = viewModel::retry)
                }
                return@Scaffold
            }
            else -> Unit
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            destination?.let {
                CommunityDestination(it)
                Spacer(Modifier.height(12.dp))
            }

            MochiTextField(
                value = title,
                onValueChange = { value -> viewModel.setTitle(value) },
                label = { Text(stringResource(R.string.forums_post_title_field)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))

            // A link post: the link, which the server reads a card for.
            PostLinkField(link = link, onLink = { viewModel.setLink(it) })
            Spacer(Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.forums_post_body_field),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(8.dp))
            MentionTextField(
                value = bodyField,
                onValueChange = { updated ->
                    bodyField = updated
                    if (updated.text != body) viewModel.setBody(updated.text)
                },
                onSearch = { query -> viewModel.searchMembers(query) },
                placeholder = { Text(stringResource(R.string.forums_markdown_supported)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(250.dp),
                maxLines = 20,
                fillHeight = true
            )
            MarkdownToolbar(
                body = bodyField,
                onBodyChange = { updated ->
                    bodyField = updated
                    if (updated.text != body) viewModel.setBody(updated.text)
                },
            ) {
                // Reaching for a file belongs with the body it attaches to,
                // not adrift below the form.
                MarkdownToolbarSeparator()
                MochiIconButton(onClick = { filePickerLauncher.launch("*/*") }) {
                    Icon(
                        Icons.Default.AttachFile,
                        contentDescription = stringResource(R.string.forums_post_attach),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))

            PostMarksFields(
                language = language,
                sensitive = sensitive,
                onLanguage = { viewModel.setLanguage(it) },
                onSensitive = { viewModel.setSensitive(it) },
            )
            Spacer(Modifier.height(16.dp))

            if (existingAttachments.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                ExistingAttachmentChips(
                    attachments = existingAttachments,
                    forumId = viewModel.forumId,
                    removedIds = removedExistingIds,
                    captions = existingCaptions,
                    onMove = { id, direction -> viewModel.moveExistingAttachment(id, direction) },
                    onToggleRemove = { id -> viewModel.toggleRemoveExistingAttachment(id) },
                    onCaption = { attachment ->
                        captioning = CaptionTarget(
                            existingId = attachment.id,
                            uri = null,
                            name = attachment.name
                        )
                    },
                )
            }

            if (attachments.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                AttachmentChips(
                    attachments = attachments,
                    captions = newCaptions,
                    onMove = { uri, direction -> viewModel.moveAttachment(uri, direction) },
                    onRemove = { uri -> viewModel.removeAttachment(uri) },
                    onCaption = { uri, name ->
                        captioning = CaptionTarget(existingId = null, uri = uri, name = name)
                    },
                    resolveFileName = viewModel::fileName,
                )
            }

            uiState.error?.let { error ->
                Spacer(Modifier.height(12.dp))
                Text(
                    error.userMessage(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    captioning?.let { target ->
        AttachmentCaptionDialog(
            name = target.name,
            initial = target.existingId?.let { existingCaptions[it] }
                ?: target.uri?.let { newCaptions[it] }
                ?: "",
            onSave = { caption ->
                target.existingId?.let { viewModel.setExistingAttachmentCaption(it, caption) }
                target.uri?.let { viewModel.setAttachmentCaption(it, caption) }
                captioning = null
            },
            onDismiss = { captioning = null }
        )
    }

    if (showPreview) {
        // HtmlContent is Markwon underneath, so the same markdown the server
        // will render can be drawn here without asking it first.
        MarkdownPreviewSheet(onDismiss = { showPreview = false }) {
            if (title.isNotBlank()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(12.dp))
            }
            HtmlContent(html = body)
        }
    }
}

// Which attachment a caption edit addresses: a saved attachment by id, or a
// staged file by Uri, with the display name shown in the dialog.
private data class CaptionTarget(
    val existingId: String?,
    val uri: Uri?,
    val name: String,
)

/**
 * The provider's display name for [uri]. A `content://` path segment is an
 * opaque id, so the picker's chip would otherwise read "1000000042".
 */
@Composable
private fun rememberFileName(
    uri: Uri,
    fallback: String,
    resolve: suspend (Uri) -> String,
): String = rememberFileLabel(uri, resolve, fallback)

/** Picked files as removable chips, each with up/down controls when several. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AttachmentChips(
    attachments: List<Uri>,
    captions: Map<Uri, String>,
    onMove: (Uri, Int) -> Unit,
    onRemove: (Uri) -> Unit,
    onCaption: (Uri, String) -> Unit,
    resolveFileName: suspend (Uri) -> String,
) {
    val fileLabel = stringResource(R.string.forums_attachment_file)
    val context = LocalContext.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        attachments.forEachIndexed { index, uri ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (attachments.size > 1) {
                    Column {
                        if (index > 0) {
                            MochiIconButton(
                                onClick = { onMove(uri, -1) },
                                modifier = Modifier.size(20.dp)
                            ) {
                                Icon(
                                    Icons.Default.ExpandLess,
                                    contentDescription = stringResource(R.string.forums_attachment_move_up),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                        if (index < attachments.lastIndex) {
                            MochiIconButton(
                                onClick = { onMove(uri, 1) },
                                modifier = Modifier.size(20.dp)
                            ) {
                                Icon(
                                    Icons.Default.ExpandMore,
                                    contentDescription = stringResource(R.string.forums_attachment_move_down),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
                val name = rememberFileName(uri, fileLabel, resolveFileName)
                AssistChip(
                    onClick = { onRemove(uri) },
                    label = {
                        Text(
                            name.takeLast(25),
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    leadingIcon = {
                        FileKindPreview(
                            kind = rememberFileKind(uri, name),
                            model = uri,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    trailingIcon = {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.forums_attachment_remove),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                )
                val isMedia = remember(uri) {
                    context.contentResolver.getType(uri)?.let {
                        it.startsWith("image/") || it.startsWith("video/")
                    } == true
                }
                if (isMedia) {
                    MochiIconButton(
                        onClick = { onCaption(uri, name) },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            Icons.Default.ClosedCaption,
                            contentDescription = stringResource(
                                if ((captions[uri] ?: "").isEmpty())
                                    MochiR.string.attachment_caption_add
                                else MochiR.string.attachment_caption_edit
                            ),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Existing attachments as keep/remove chips; order matters, since the server
 * keeps the order the ids arrive in.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExistingAttachmentChips(
    attachments: List<Attachment>,
    forumId: String,
    removedIds: Set<String>,
    captions: Map<String, String>,
    onMove: (String, Int) -> Unit,
    onToggleRemove: (String) -> Unit,
    onCaption: (Attachment) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        attachments.forEachIndexed { index, attachment ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (attachments.size > 1) {
                    Column {
                        if (index > 0) {
                            MochiIconButton(
                                onClick = { onMove(attachment.id, -1) },
                                modifier = Modifier.size(20.dp)
                            ) {
                                Icon(
                                    Icons.Default.ExpandLess,
                                    contentDescription = stringResource(R.string.forums_attachment_move_up),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                        if (index < attachments.lastIndex) {
                            MochiIconButton(
                                onClick = { onMove(attachment.id, 1) },
                                modifier = Modifier.size(20.dp)
                            ) {
                                Icon(
                                    Icons.Default.ExpandMore,
                                    contentDescription = stringResource(R.string.forums_attachment_move_down),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
                FilterChip(
                    selected = attachment.id !in removedIds,
                    onClick = { onToggleRemove(attachment.id) },
                    label = {
                        Text(
                            attachment.name.takeLast(25),
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    leadingIcon = {
                        FileKindPreview(
                            kind = attachment.fileKind,
                            model = attachmentModel(
                                attachment.thumbnailUrl,
                                attachmentAddress("forums", forumId, attachment.id, "thumbnail"),
                            ),
                            // No thumbnail route for a video: the frame is
                            // decoded from the clip itself.
                            videoModel = attachmentModel(
                                attachment.url,
                                attachmentAddress("forums", forumId, attachment.id),
                            ),
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    trailingIcon = {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.forums_attachment_remove),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                )
                if ((attachment.isImage || attachment.isVideo) && attachment.id !in removedIds) {
                    MochiIconButton(
                        onClick = { onCaption(attachment) },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            Icons.Default.ClosedCaption,
                            contentDescription = stringResource(
                                if ((captions[attachment.id] ?: "").isEmpty())
                                    MochiR.string.attachment_caption_add
                                else MochiR.string.attachment_caption_edit
                            ),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}
