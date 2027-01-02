// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

import org.mochios.android.util.attachmentModel
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Poll
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.userMessage
import org.mochios.android.files.rememberFileLabel
import org.mochios.android.model.PlaceData
import org.mochios.android.ui.components.AttachmentCaptionDialog
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.FileKindPreview
import org.mochios.android.ui.components.HtmlContent
import org.mochios.android.ui.components.LocationMapView
import org.mochios.android.ui.components.MarkdownPreviewSheet
import org.mochios.android.ui.components.MarkdownToolbar
import org.mochios.android.ui.components.MarkdownToolbarSeparator
import org.mochios.android.ui.components.MentionTextField
import org.mochios.android.ui.components.MochiBottomSheet
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiButtonTone
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiSheetHeader
import org.mochios.android.ui.components.MochiSheetPadding
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.PlacePicker
import org.mochios.android.ui.components.TravellingPicker
import org.mochios.android.ui.components.UploadProgress
import org.mochios.android.ui.components.rememberFileKind
import org.mochios.android.util.attachmentAddress
import org.mochios.feeds.R
import org.mochios.feeds.model.PostData
import org.mochios.feeds.model.TravellingData
import org.mochios.feeds.ui.component.pollValid
import org.mochios.android.R as MochiR

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CreatePostScreen(
    onNavigateBack: () -> Unit,
    // Where the screen goes once the post is made, to the feed it went to.
    onPosted: (feedId: String) -> Unit = { onNavigateBack() },
    viewModel: CreatePostViewModel = hiltViewModel()
) {
    val availableFeeds by viewModel.availableFeeds.collectAsState()
    val selectedFeed by viewModel.selectedFeed.collectAsState()
    val body by viewModel.body.collectAsState()
    var showPreview by remember { mutableStateOf(false) }
    // The toolbar marks up a selection, so the cursor has to live here rather
    // than inside the field.
    var bodyField by remember { mutableStateOf(TextFieldValue(body)) }
    LaunchedEffect(body) {
        if (body != bodyField.text) {
            bodyField = TextFieldValue(body, TextRange(body.length))
        }
    }
    val attachments by viewModel.attachments.collectAsState()
    val existingAttachments by viewModel.existingAttachments.collectAsState()
    val removedExistingIds by viewModel.removedExistingIds.collectAsState()
    val newCaptions by viewModel.newCaptions.collectAsState()
    val existingCaptions by viewModel.existingCaptions.collectAsState()
    val checkin by viewModel.checkin.collectAsState()
    val travellingOrigin by viewModel.travellingOrigin.collectAsState()
    val travellingDestination by viewModel.travellingDestination.collectAsState()
    val map by viewModel.map.collectAsState()
    val isPosting by viewModel.isPosting.collectAsState()
    val upload by viewModel.upload.collectAsState()
    val isLoadingFeeds by viewModel.isLoadingFeeds.collectAsState()
    val error by viewModel.error.collectAsState()
    val postSuccess by viewModel.postSuccess.collectAsState()
    val publish by viewModel.publish.collectAsState()
    val publishChosen by viewModel.accounts.collectAsState()
    val visibility by viewModel.visibility.collectAsState()
    val warning by viewModel.warning.collectAsState()
    val sensitive by viewModel.sensitive.collectAsState()
    val poll by viewModel.poll.collectAsState()
    val edit by viewModel.edit.collectAsState()
    val isEditing = viewModel.isEditing
    // An edit's form, and its Save, wait for the post it edits.
    val formReady = edit == null || edit is EditState.Loaded

    var showCheckinSheet by remember { mutableStateOf(false) }
    var showTravellingSheet by remember { mutableStateOf(false) }
    var feedDropdownExpanded by remember { mutableStateOf(false) }
    // Which attachment's caption is being edited: a saved attachment's id or
    // a staged file's Uri, with the display name for the dialog. null = closed.
    var captioning by remember { mutableStateOf<CaptionTarget?>(null) }

    val hasTravelling = travellingOrigin != null || travellingDestination != null

    val snackbarHostState = remember { SnackbarHostState() }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        viewModel.addAttachments(uris)
    }

    val context = LocalContext.current
    LaunchedEffect(postSuccess) {
        if (postSuccess) {
            // A toast outlasts the screen, so what a copy went without is
            // still read once the screen has gone.
            viewModel.unsent.value.forEach { line ->
                Toast.makeText(context, line, Toast.LENGTH_LONG).show()
            }
            onPosted(selectedFeed)
        }
    }

    LaunchedEffect(error) {
        error?.let {
            snackbarHostState.showSnackbar(it.userMessage())
            viewModel.clearError()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (isEditing) R.string.feeds_edit_post else R.string.feeds_new_post)) },
                navigationIcon = {
                    MochiIconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back)
                        )
                    }
                },
                actions = {
                    // In the bar, as in forums, so the same verb sits in the
                    // same place across the two post screens.
                    MochiIconButton(
                        onClick = { showPreview = true },
                        enabled = body.isNotBlank(),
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
            if (!formReady) return@Scaffold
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
                        onClick = { viewModel.createPost() },
                        enabled = !isPosting && pollValid(poll),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isPosting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(ButtonDefaults.IconSize),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                if (isEditing) Icons.Default.Check else Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(ButtonDefaults.IconSize),
                            )
                        }
                        Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                        Text(
                            stringResource(
                                if (isEditing) R.string.feeds_save_label
                                else R.string.feeds_post_action
                            )
                        )
                    }
                }
            }
        },
    ) { paddingValues ->
        val pending = edit
        if (!formReady) {
            Box(
                modifier = Modifier.fillMaxSize().padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                if (pending is EditState.Failed) {
                    ErrorState(error = pending.error, onRetry = viewModel::loadExistingPost)
                } else {
                    CircularProgressIndicator()
                }
            }
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // Feed selector — shown only when no feed was preselected (a global
            // "new post" entry). Coming from a feed already fixes the destination.
            if (!isEditing && !viewModel.feedPreselected) {
                ExposedDropdownMenuBox(
                    expanded = feedDropdownExpanded,
                    onExpandedChange = { feedDropdownExpanded = it }
                ) {
                    val selectFeedDefault = stringResource(R.string.feeds_select_feed)
                    val selectedFeedName = availableFeeds
                        .find { it.fingerprint == selectedFeed || it.id == selectedFeed }
                        ?.name ?: selectFeedDefault

                    MochiTextField(
                        value = selectedFeedName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.feeds_feed_label)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = feedDropdownExpanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    )

                    ExposedDropdownMenu(
                        expanded = feedDropdownExpanded,
                        onDismissRequest = { feedDropdownExpanded = false }
                    ) {
                        if (isLoadingFeeds) {
                            MochiDropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(stringResource(R.string.feeds_loading_feeds))
                                    }
                                },
                                onClick = {},
                            )
                        } else {
                            availableFeeds.forEach { feed ->
                                MochiDropdownMenuItem(
                                    text = { Text(feed.name) },
                                    onClick = {
                                        viewModel.setSelectedFeed(feed.fingerprint.ifEmpty { feed.id })
                                        feedDropdownExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Body text area
            Text(
                text = stringResource(R.string.feeds_post_content),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(8.dp))
            MentionTextField(
                value = bodyField,
                onValueChange = { updated ->
                    bodyField = updated
                    if (updated.text != body) viewModel.setBody(updated.text)
                },
                onSearch = { query -> viewModel.searchMembers(query) },
                placeholder = { Text(stringResource(R.string.feeds_markdown_supported)) },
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
                        contentDescription = stringResource(R.string.feeds_add_files),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))

            PostFeaturesFields(
                visibility = visibility,
                warning = warning,
                sensitive = sensitive,
                onVisibility = { viewModel.setVisibility(it) },
                onWarning = { viewModel.setWarning(it) },
                onSensitive = { viewModel.setSensitive(it) },
            )
            Spacer(modifier = Modifier.height(16.dp))

            poll?.let { draft ->
                PollEditor(
                    poll = draft,
                    onOption = { index, text -> viewModel.setPollOption(index, text) },
                    onAdd = { viewModel.addPollOption() },
                    onRemoveOption = { viewModel.removePollOption(it) },
                    onMultiple = { viewModel.setPollMultiple(it) },
                    onDuration = { viewModel.setPollDuration(it) },
                    onRemove = { viewModel.removePoll() },
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Location: each button opens a bottom sheet to search + confirm.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MochiOutlinedButton(onClick = { showCheckinSheet = true }, tone = MochiButtonTone.Neutral) {
                    Icon(
                        Icons.Default.LocationOn,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.feeds_check_in))
                }
                MochiOutlinedButton(
                    onClick = { showTravellingSheet = true },
                    tone = MochiButtonTone.Neutral,
                ) {
                    Icon(
                        Icons.Default.Flight,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.feeds_travelling))
                }
                // A poll is made with the post; an edit keeps the one it has.
                if (poll == null && !isEditing) {
                    MochiOutlinedButton(onClick = { viewModel.startPoll() }, tone = MochiButtonTone.Neutral) {
                        Icon(
                            Icons.Default.Poll,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.feeds_poll))
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // The place, then its map and the attachments, as the post has them.
            if (checkin != null || hasTravelling) {
                PlaceCard(
                    icon = if (checkin != null) Icons.Default.LocationOn else Icons.Default.Flight,
                    text = checkin?.name
                        ?: listOfNotNull(travellingOrigin?.name, travellingDestination?.name).joinToString(" – "),
                    onClear = { viewModel.clearLocation() }
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            val place = PostData(
                checkin = checkin,
                travelling = if (hasTravelling) TravellingData(travellingOrigin, travellingDestination) else null,
            )
            val located = place.checkinOnMap != null || place.travellingOnMap != null
            if (located && map) {
                PostMap(place = place, onRemove = { viewModel.setMap(false) })
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (located && !map || existingAttachments.isNotEmpty() || attachments.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (located && !map) {
                        AssistChip(
                            onClick = { viewModel.setMap(true) },
                            label = {
                                Text(
                                    stringResource(R.string.feeds_map),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        )
                    }
                    existingAttachments.forEachIndexed { index, attachment ->
                        val isRemoved = attachment.id in removedExistingIds
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (existingAttachments.size > 1) {
                                Column {
                                    if (index > 0) {
                                        MochiIconButton(
                                            onClick = {
                                                viewModel.moveExistingAttachment(
                                                    attachment.id,
                                                    -1
                                                )
                                            },
                                            modifier = Modifier.size(20.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.ExpandLess,
                                                contentDescription = stringResource(R.string.feeds_move_up),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                    if (index < existingAttachments.lastIndex) {
                                        MochiIconButton(
                                            onClick = {
                                                viewModel.moveExistingAttachment(
                                                    attachment.id,
                                                    1
                                                )
                                            },
                                            modifier = Modifier.size(20.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.ExpandMore,
                                                contentDescription = stringResource(R.string.feeds_move_down),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            FilterChip(
                                selected = !isRemoved,
                                onClick = { viewModel.toggleRemoveExistingAttachment(attachment.id) },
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
                                            attachmentAddress("feeds", selectedFeed, attachment.id, "thumbnail"),
                                        ),
                                        // No thumbnail route for a video: the
                                        // frame is decoded from the clip.
                                        videoModel = attachmentModel(
                                            attachment.url,
                                            attachmentAddress("feeds", selectedFeed, attachment.id),
                                        ),
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                trailingIcon = {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(if (isRemoved) R.string.feeds_restore else R.string.feeds_remove),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            )
                            if ((attachment.isImage || attachment.isVideo) && !isRemoved) {
                                MochiIconButton(
                                    onClick = {
                                        captioning = CaptionTarget(
                                            existingId = attachment.id,
                                            uri = null,
                                            name = attachment.name
                                        )
                                    },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        Icons.Default.ClosedCaption,
                                        contentDescription = stringResource(
                                            if ((existingCaptions[attachment.id] ?: "").isEmpty())
                                                MochiR.string.attachment_caption_add
                                            else MochiR.string.attachment_caption_edit
                                        ),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    attachments.forEachIndexed { index, uri ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (attachments.size > 1) {
                                Column {
                                    if (index > 0) {
                                        MochiIconButton(
                                            onClick = { viewModel.moveAttachment(uri, -1) },
                                            modifier = Modifier.size(20.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.ExpandLess,
                                                contentDescription = stringResource(R.string.feeds_move_up),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                    if (index < attachments.lastIndex) {
                                        MochiIconButton(
                                            onClick = { viewModel.moveAttachment(uri, 1) },
                                            modifier = Modifier.size(20.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.ExpandMore,
                                                contentDescription = stringResource(R.string.feeds_move_down),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            val fileLabel = stringResource(R.string.feeds_file)
                            val label = rememberFileLabel(uri, viewModel::fileName, fileLabel)
                            AssistChip(
                                onClick = { viewModel.removeAttachment(uri) },
                                label = {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                leadingIcon = {
                                    FileKindPreview(
                                        kind = rememberFileKind(uri, label),
                                        model = uri,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                trailingIcon = {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(R.string.feeds_remove),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            )
                            val context = LocalContext.current
                            val isMedia = remember(uri) {
                                // An image shared to Mochi is a file of its own, named for its type.
                                val type = context.contentResolver.getType(uri)
                                    ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(uri.toString()))
                                type?.let {
                                    it.startsWith("image/") || it.startsWith("video/")
                                } == true
                            }
                            if (isMedia) {
                                MochiIconButton(
                                    onClick = {
                                        captioning = CaptionTarget(
                                            existingId = null,
                                            uri = uri,
                                            name = label
                                        )
                                    },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        Icons.Default.ClosedCaption,
                                        contentDescription = stringResource(
                                            if ((newCaptions[uri] ?: "").isEmpty())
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

            // Where the post goes out, the last choice before posting.
            publish?.let { state ->
                if (state.accounts.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(16.dp))
                    PublishSwitches(
                        accounts = state.accounts,
                        chosen = publishChosen ?: state.publish,
                        onToggle = { account, on -> viewModel.setPublishing(account, on) },
                    )
                }
            }
        }
    }

    if (showCheckinSheet) {
        CheckinBottomSheet(
            initial = checkin,
            onConfirm = { place ->
                viewModel.applyCheckin(place)
                showCheckinSheet = false
            },
            onDismiss = { showCheckinSheet = false }
        )
    }

    if (showTravellingSheet) {
        TravellingBottomSheet(
            initialOrigin = travellingOrigin,
            initialDestination = travellingDestination,
            onConfirm = { origin, destination ->
                viewModel.applyTravelling(origin, destination)
                showTravellingSheet = false
            },
            onDismiss = { showTravellingSheet = false }
        )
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

/** The colour of a place's icon, matching the web's. */
private val PlaceBlue = Color(0xFF2563EB)

/** A post's chosen place: its icon, its name and a button (✕) that takes it away. */
@Composable
private fun PlaceCard(icon: ImageVector, text: String, onClear: () -> Unit) {
    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(12.dp)) {
            Icon(
                icon,
                contentDescription = null,
                tint = PlaceBlue,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            MochiIconButton(onClick = onClear, modifier = Modifier.size(24.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(MochiR.string.common_close),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** The map of a post's [place], above its attachments as the post draws it, and a button (✕) that leaves it out. */
@Composable
private fun PostMap(place: PostData, onRemove: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth().testTag("map")) {
        LocationMapView(
            checkin = place.checkinOnMap,
            origin = place.travellingOnMap?.origin,
            destination = place.travellingOnMap?.destination,
        )
        MochiIconButton(
            onClick = onRemove,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .size(28.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = stringResource(R.string.feeds_remove),
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/**
 * Bottom sheet for choosing a check-in location: a searchable map picker with a
 * Back / Confirm action. The selection is committed only on Confirm.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CheckinBottomSheet(
    initial: PlaceData?,
    onConfirm: (PlaceData?) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember { mutableStateOf(initial) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    MochiBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        MochiSheetHeader(
            title = stringResource(R.string.feeds_check_in),
            leading = { Icon(Icons.Default.LocationOn, contentDescription = null) }
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(MochiSheetPadding)
        ) {
            PlacePicker(
                place = draft,
                onPlaceSelected = { place -> draft = place },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(16.dp))
            SheetActions(
                onCancel = onDismiss,
                cancelLabel = stringResource(MochiR.string.common_back),
                onConfirm = { onConfirm(draft) }
            )
        }
    }
}

/**
 * Bottom sheet for choosing a travelling origin/destination pair with a
 * Cancel / Confirm action. Committed only on Confirm.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TravellingBottomSheet(
    initialOrigin: PlaceData?,
    initialDestination: PlaceData?,
    onConfirm: (PlaceData?, PlaceData?) -> Unit,
    onDismiss: () -> Unit
) {
    var origin by remember { mutableStateOf(initialOrigin) }
    var destination by remember { mutableStateOf(initialDestination) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    MochiBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        MochiSheetHeader(
            title = stringResource(R.string.feeds_travelling),
            leading = { Icon(Icons.Default.Flight, contentDescription = null) }
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(MochiSheetPadding)
        ) {
            TravellingPicker(
                origin = origin,
                destination = destination,
                onOriginSelected = { place -> origin = place },
                onDestinationSelected = { place -> destination = place },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(16.dp))
            SheetActions(
                onCancel = onDismiss,
                cancelLabel = stringResource(MochiR.string.common_cancel),
                onConfirm = { onConfirm(origin, destination) }
            )
        }
    }
}

/** Shared Cancel / Confirm button row for the location bottom sheets. */
@Composable
private fun SheetActions(
    onCancel: () -> Unit,
    cancelLabel: String,
    onConfirm: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MochiOutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
            Text(cancelLabel)
        }
        MochiButton(onClick = onConfirm, modifier = Modifier.weight(1f)) {
            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(MochiR.string.common_confirm))
        }
    }
}
