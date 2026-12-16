// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MergeType
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.mochios.android.format.formatFingerprint
import org.mochios.android.model.canWrite
import org.mochios.android.ui.components.InlineErrorState
import org.mochios.android.util.fingerprint
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiFab
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.StatusBadge
import org.mochios.android.ui.components.StatusTone
import org.mochios.android.ui.components.defaultIcon
import org.mochios.projects.R
import org.mochios.projects.model.Branch
import org.mochios.projects.model.defaultTarget
import org.mochios.projects.model.MergeCheck
import org.mochios.projects.model.MergeRequest
import org.mochios.projects.model.Repository
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RequestsTab(
    requests: List<MergeRequest>,
    projectId: String,
    viewModel: ObjectDetailViewModel,
    onViewDiff: (String, String, String, String) -> Unit
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    // Set while a new request is with the server: its dialog stays up until
    // the answer, so a refusal leaves what was typed in place.
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<MergeRequest?>(null) }
    // Keyed by id, not by the row: the detail view then follows every
    // refetch instead of showing the request as it was when tapped.
    var selectedRequestId by remember { mutableStateOf<String?>(null) }
    val selectedRequest = requests.firstOrNull { request -> request.id == selectedRequestId }
    // Opening, changing, merging and deleting requests are writes.
    val uiState by viewModel.uiState.collectAsState()
    val writable = canWrite(uiState.access)

    Box(modifier = Modifier.fillMaxSize()) {
        if (requests.isEmpty() && selectedRequest == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.projects_request_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else if (selectedRequest != null) {
            RequestDetailView(
                request = selectedRequest,
                projectId = projectId,
                viewModel = viewModel,
                writable = writable,
                onBack = { selectedRequestId = null },
                onViewDiff = onViewDiff
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(requests, key = { it.id }) { request ->
                    RequestItem(
                        request = request,
                        onClick = { selectedRequestId = request.id },
                        onDelete = if (writable) ({ deleting = request }) else null
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }

        if (writable) {
            MochiFab(
                onClick = { showCreateDialog = true },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.projects_request_new))
            }
        }
    }

    if (showCreateDialog) {
        CreateRequestDialog(
            viewModel = viewModel,
            creating = creating,
            onDismiss = { if (!creating) showCreateDialog = false },
            onCreate = { repo, source, target, title, description, draft ->
                creating = true
                viewModel.createRequest(repo, source, target, title, description, draft) { created ->
                    creating = false
                    if (created) showCreateDialog = false
                }
            }
        )
    }

    deleting?.let { request ->
        MochiAlertDialog(
            onDismissRequest = { deleting = null },
            title = stringResource(R.string.projects_request_delete_title),
            text = stringResource(R.string.projects_request_delete_message),
            confirmText = stringResource(MochiR.string.common_delete),
            onConfirm = {
                deleting = null
                viewModel.deleteRequest(request.id)
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RequestItem(
    request: MergeRequest,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?
) {
    var showOverflow by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = request.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusChip(status = request.status, draft = request.draft)
                Text(
                    text = "${request.source} -> ${request.target}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (onDelete != null) Box {
            MochiIconButton(onClick = { showOverflow = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = stringResource(MochiR.string.common_more_options))
            }
            MochiDropdownMenu(
                expanded = showOverflow,
                onDismissRequest = { showOverflow = false }
            ) {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(MochiR.string.common_delete)) },
                    onClick = {
                        showOverflow = false
                        onDelete()
                    },
                    leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                    destructive = true,
                )
            }
        }
    }
}

@Composable
private fun StatusChip(status: String, draft: Boolean) {
    val (label, tone) = when {
        draft -> stringResource(R.string.projects_request_status_draft) to StatusTone.Neutral
        status == "open" ->
            stringResource(R.string.projects_request_status_open) to StatusTone.Waiting
        status == "merged" ->
            stringResource(R.string.projects_request_status_merged) to StatusTone.Accent
        else -> status.replaceFirstChar { char -> char.uppercase() } to StatusTone.Neutral
    }
    val icon = if (!draft && status == "merged") Icons.Outlined.MergeType else tone.defaultIcon
    StatusBadge(label = label, tone = tone, icon = icon)
}

/** "N ahead, M behind": how far a request's branch sits from its target, as the user writes numbers. */
@Composable
internal fun aheadBehind(check: MergeCheck): String {
    val format = LocalFormat.current
    return stringResource(R.string.projects_request_ahead_behind, format.formatNumber(check.ahead), format.formatNumber(check.behind))
}

@Composable
private fun RequestDetailView(
    request: MergeRequest,
    projectId: String,
    viewModel: ObjectDetailViewModel,
    writable: Boolean,
    onBack: () -> Unit,
    onViewDiff: (String, String, String, String) -> Unit
) {
    val mergeCheck by viewModel.mergeCheck.collectAsState()
    val mergeCheckError by viewModel.mergeCheckError.collectAsState()
    val isCheckingMerge by viewModel.isCheckingMerge.collectAsState()
    val mergeSuccess by viewModel.mergeSuccess.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    var showMergeDialog by remember { mutableStateOf(false) }
    // The reader's own repository by its name now, then the name the request
    // carries; the fingerprint, never the id, only where neither has one.
    val repositoryName = uiState.repositories
        .firstOrNull { repo -> repo.id == request.repository }?.name?.takeIf { name -> name.isNotBlank() }
        ?: request.name.takeIf { name -> name.isNotBlank() }
        ?: formatFingerprint(fingerprint(request.repository))
    val check = { viewModel.checkMerge(request.repository, request.source, request.target) }

    // Again when the request changes: a draft marked ready keeps its id.
    LaunchedEffect(request.id, request.status, request.draft) {
        viewModel.clearMergeState()
        if (request.status == "open" && !request.draft) check()
    }

    LaunchedEffect(mergeSuccess) {
        if (mergeSuccess) {
            onBack()
            viewModel.clearMergeState()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        MochiTextButton(onClick = onBack) {
            Text(stringResource(R.string.projects_request_back_to_list))
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = request.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        Spacer(modifier = Modifier.height(8.dp))

        StatusChip(status = request.status, draft = request.draft)

        Spacer(modifier = Modifier.height(12.dp))

        if (request.description.isNotBlank()) {
            Text(
                text = request.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        MochiCard(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(stringResource(R.string.projects_request_repository, repositoryName), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.projects_request_source, request.source), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.projects_request_target, request.target), style = MaterialTheme.typography.bodySmall)
            }
        }

        // Merge check status
        if (request.status == "open" && !request.draft) {
            Spacer(modifier = Modifier.height(12.dp))
            when {
                isCheckingMerge -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.projects_request_checking_merge), style = MaterialTheme.typography.bodySmall)
                    }
                }
                // The check could not compare the branches: why, and a retry,
                // in place of an answer it does not have.
                mergeCheckError != null -> InlineErrorState(error = mergeCheckError!!, onRetry = check)
                mergeCheck != null -> {
                    val check = mergeCheck!!
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (check.canMerge) "\u2705" else "\u274C",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (check.canMerge) stringResource(R.string.projects_request_can_merge) else stringResource(R.string.projects_request_cannot_merge),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = if (check.canMerge) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error
                        )
                    }
                    if (check.ahead > 0 || check.behind > 0) {
                        Text(
                            text = aheadBehind(check),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    // Conflict list
                    if (check.conflicts.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = pluralStringResource(R.plurals.projects_request_conflicts, check.conflicts.size, LocalFormat.current.formatNumber(check.conflicts.size)),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error
                        )
                        check.conflicts.forEach { file ->
                            Text(
                                text = file,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                }
            }
        }

        if (request.draft && request.status == "open") {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.projects_request_draft_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MochiTextButton(onClick = {
                onViewDiff(projectId, request.repository, request.source, request.target)
            }) {
                Text(stringResource(R.string.projects_request_view_diff))
            }

            if (writable && request.status == "open" && !request.draft && mergeCheck?.canMerge == true) {
                MochiTextButton(onClick = { showMergeDialog = true }) {
                    Text(stringResource(R.string.projects_request_merge), color = Color(0xFF4CAF50))
                }
            }

            if (writable && request.status == "open" && request.draft) {
                MochiTextButton(onClick = {
                    viewModel.updateRequest(request.id, null, null, null, false)
                }) {
                    Text(stringResource(R.string.projects_request_mark_ready))
                }
            }
        }
    }

    if (showMergeDialog) {
        MergeDialog(
            request = request,
            onDismiss = { showMergeDialog = false },
            onMerge = { message, method ->
                showMergeDialog = false
                viewModel.performMerge(
                    request.repository, request.source, request.target,
                    message, method, request.id
                )
            }
        )
    }
}

@Composable
private fun MergeDialog(
    request: MergeRequest,
    onDismiss: () -> Unit,
    onMerge: (message: String, method: String) -> Unit
) {
    val defaultMessage = stringResource(R.string.projects_request_merge_default_message, request.source, request.target)
    var message by remember(defaultMessage) { mutableStateOf(defaultMessage) }
    var method by remember { mutableStateOf("merge") }

    val methodLabels = mapOf(
        "merge" to stringResource(R.string.projects_request_method_merge),
        "squash" to stringResource(R.string.projects_request_method_squash),
        "rebase" to stringResource(R.string.projects_request_method_rebase)
    )

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.projects_request_merge_dialog_title),
        content = {
            Column {
                MochiTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text(stringResource(R.string.projects_request_commit_message)) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(stringResource(R.string.projects_request_method), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("merge", "squash", "rebase").forEach { m ->
                        SuggestionChip(
                            onClick = { method = m },
                            label = { Text(methodLabels[m] ?: m) },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = if (method == m) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                        )
                    }
                }
            }
        },
        confirmText = stringResource(R.string.projects_request_merge),
        onConfirm = { onMerge(message, method) },
        confirmEnabled = message.isNotBlank(),
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateRequestDialog(
    viewModel: ObjectDetailViewModel,
    creating: Boolean,
    onDismiss: () -> Unit,
    onCreate: (String, String, String, String, String?, Boolean) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf(false) }
    var selectedRepo by remember { mutableStateOf<Repository?>(null) }
    var selectedSource by remember { mutableStateOf<Branch?>(null) }
    var selectedTarget by remember { mutableStateOf<Branch?>(null) }
    val uiState by viewModel.uiState.collectAsState()
    val repositories = uiState.repositories
    var branches by remember { mutableStateOf<List<Branch>>(emptyList()) }
    var isLoadingBranches by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.ensureRepositories()
    }

    // Load branches when repo changes; reset both branch picks
    LaunchedEffect(selectedRepo?.id) {
        selectedSource = null
        selectedTarget = null
        val repo = selectedRepo
        if (repo == null) {
            branches = emptyList()
            return@LaunchedEffect
        }
        isLoadingBranches = true
        branches = viewModel.loadBranches(repo.id)
        isLoadingBranches = false
        // Seed the target with the repository's likely default; see
        // [defaultTarget].
        selectedTarget = branches.defaultTarget()
    }

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.projects_request_create_title),
        content = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                RepositoryDropdown(
                    repositories = repositories,
                    selected = selectedRepo,
                    onSelect = { selectedRepo = it }
                )
                Spacer(modifier = Modifier.height(8.dp))
                BranchDropdown(
                    label = stringResource(R.string.projects_request_field_source),
                    branches = branches,
                    selected = selectedSource,
                    enabled = selectedRepo != null && !isLoadingBranches,
                    onSelect = { selectedSource = it }
                )
                Spacer(modifier = Modifier.height(8.dp))
                BranchDropdown(
                    label = stringResource(R.string.projects_request_field_target),
                    branches = branches,
                    selected = selectedTarget,
                    enabled = selectedRepo != null && !isLoadingBranches,
                    onSelect = { selectedTarget = it }
                )
                Spacer(modifier = Modifier.height(8.dp))
                MochiTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.projects_request_field_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                MochiTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.projects_request_field_description)) },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = draft,
                        onCheckedChange = { draft = it }
                    )
                    Text(stringResource(R.string.projects_request_field_draft))
                }
            }
        },
        confirmText = stringResource(R.string.projects_request_create_action),
        onConfirm = {
            val repo = selectedRepo ?: return@MochiAlertDialog
            val source = selectedSource ?: return@MochiAlertDialog
            val target = selectedTarget ?: return@MochiAlertDialog
            onCreate(
                repo.id,
                source.name,
                target.name,
                title,
                description.ifBlank { null },
                draft
            )
        },
        confirmEnabled = !creating && title.isNotBlank() && selectedRepo != null &&
            selectedSource != null && selectedTarget != null,
        confirmLoading = creating,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !creating,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RepositoryDropdown(
    repositories: List<Repository>,
    selected: Repository?,
    onSelect: (Repository) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it }
    ) {
        MochiTextField(
            value = selected?.name ?: "",
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(stringResource(R.string.projects_request_field_repository)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
        )
        MochiDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            repositories.forEach { repo ->
                MochiDropdownMenuItem(
                    text = { Text(repo.name) },
                    onClick = {
                        onSelect(repo)
                        expanded = false
                    },
                    selected = selected == repo,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BranchDropdown(
    label: String,
    branches: List<Branch>,
    selected: Branch?,
    enabled: Boolean,
    onSelect: (Branch) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { if (enabled) expanded = it }
    ) {
        MochiTextField(
            value = selected?.name ?: "",
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            enabled = enabled,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
        )
        MochiDropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false }
        ) {
            branches.forEach { branch ->
                MochiDropdownMenuItem(
                    text = { Text(branch.name) },
                    onClick = {
                        onSelect(branch)
                        expanded = false
                    },
                    selected = selected == branch,
                )
            }
        }
    }
}
