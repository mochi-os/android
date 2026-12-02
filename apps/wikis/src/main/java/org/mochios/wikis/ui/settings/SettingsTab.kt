// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.R as MochiR
import org.mochios.android.ui.components.DataChip
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.IdentityRow
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.Section
import org.mochios.android.ui.components.Truncate
import org.mochios.wikis.R
import org.mochios.wikis.model.WikiInfo

@Composable
fun SettingsTab(
    parentViewModel: WikiSettingsViewModel,
    onWikiDeleted: () -> Unit,
    viewModel: SettingsTabViewModel = hiltViewModel(),
) {
    val parentState by parentViewModel.uiState.collectAsState()
    val state by viewModel.uiState.collectAsState()

    // Relay tab-local snackbars through the parent view model so the host
    // Scaffold's SnackbarHost picks them up.
    LaunchedEffect(Unit) {
        viewModel.snackbar.collect { msg ->
            parentViewModel.emit(msg.messageRes, msg.args, msg.error)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.deleted.collect { onWikiDeleted() }
    }

    // Until the settings arrive there is nothing to show: the defaults the
    // tab starts with read as the wiki's own values.
    if (!state.loaded) {
        val error = state.error
        if (error != null && !state.isLoading) {
            ErrorState(error = error, onRetry = viewModel::load)
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Identity — only rendered when we know the wiki (subscribed wikis
        // viewed before info loads will skip this section briefly).
        val wikiInfo = parentState.wiki
        if (wikiInfo != null) {
            IdentitySection(
                wiki = wikiInfo,
                fingerprint = parentState.fingerprint,
                isRenaming = state.isRenaming,
                nameError = state.nameError,
                onRename = { newName, done ->
                    viewModel.rename(newName, wikiInfo.name) { saved ->
                        parentViewModel.setWikiName(saved)
                        done()
                    }
                },
                onClearNameError = { viewModel.clearNameError() },
            )
        }

        // Subscription — only for replica wikis (those with a source set). The
        // wiki's information says which it is, and the settings screen shows
        // no tab until that has arrived.
        val source = wikiInfo?.source
        if (!source.isNullOrBlank()) {
            SubscriptionSection(
                source = source,
                gone = wikiInfo?.gone == 1,
                isSyncing = state.isSyncing,
                onSync = { viewModel.sync() },
            )
        }

        // Home page
        HomePageSection(
            currentHome = state.settings.home,
            isSaving = state.isSaving,
            onSave = { newHome ->
                viewModel.saveHome(newHome) { saved ->
                    parentViewModel.setHome(saved)
                }
            },
        )

        // Delete — only for owned wikis (not subscribed).
        if (source.isNullOrBlank() && wikiInfo != null) {
            DeleteSection(
                isDeleting = state.isDeleting,
                onDelete = { viewModel.delete() },
            )
        }
    }
}

@Composable
private fun IdentitySection(
    wiki: WikiInfo,
    fingerprint: String?,
    isRenaming: Boolean,
    nameError: NameValidationError?,
    /** Rename, then invoke the callback once the server has accepted it. */
    onRename: (name: String, done: () -> Unit) -> Unit,
    onClearNameError: () -> Unit,
) {
    var isEditing by remember { mutableStateOf(false) }
    var editValue by remember(wiki.name) { mutableStateOf(wiki.name) }

    Section(title = stringResource(R.string.wikis_settings_section_identity)) {
        IdentityRow(label = stringResource(R.string.wikis_settings_field_name)) {
            if (isEditing) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MochiTextField(
                            value = editValue,
                            onValueChange = {
                                editValue = it
                                onClearNameError()
                            },
                            singleLine = true,
                            enabled = !isRenaming,
                            modifier = Modifier.weight(1f),
                        )
                        MochiIconButton(
                            onClick = {
                                // Closed by the callback, which the view model
                                // runs only once the server accepted the rename.
                                // Nothing used to close it on the success path,
                                // so a saved rename left the editor open over
                                // the new name.
                                onRename(editValue) { isEditing = false }
                            },
                            enabled = !isRenaming,
                        ) {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = stringResource(R.string.wikis_settings_name_save_cd),
                            )
                        }
                        MochiIconButton(
                            onClick = {
                                editValue = wiki.name
                                isEditing = false
                                onClearNameError()
                            },
                            enabled = !isRenaming,
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.wikis_settings_name_cancel_cd),
                            )
                        }
                    }
                    val errorRes = when (nameError) {
                        NameValidationError.REQUIRED -> R.string.wikis_settings_name_required
                        NameValidationError.TOO_LONG -> R.string.wikis_settings_name_too_long
                        NameValidationError.INVALID_CHAR -> R.string.wikis_settings_name_invalid_char
                        null -> null
                    }
                    if (errorRes != null) {
                        Text(
                            text = stringResource(errorRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(wiki.name)
                    Spacer(modifier = Modifier.width(4.dp))
                    MochiIconButton(
                        onClick = {
                            editValue = wiki.name
                            isEditing = true
                        },
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = stringResource(R.string.wikis_settings_name_edit_cd),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        IdentityRow(label = stringResource(R.string.wikis_settings_field_entity_id)) {
            DataChip(value = wiki.id, truncate = Truncate.MIDDLE)
        }
        if (!fingerprint.isNullOrBlank()) {
            IdentityRow(label = stringResource(R.string.wikis_settings_field_fingerprint)) {
                DataChip(value = fingerprint, truncate = Truncate.MIDDLE)
            }
        }
    }
}

@Composable
private fun SubscriptionSection(
    source: String,
    gone: Boolean,
    isSyncing: Boolean,
    onSync: () -> Unit,
) {
    // A copy whose source was deleted keeps its pages to read; the source
    // would answer no sync, so none is offered.
    Section(
        title = stringResource(R.string.wikis_settings_section_subscription),
        description = if (gone) stringResource(R.string.wikis_settings_source_deleted) else null,
        action = if (gone) null else {
            {
                MochiOutlinedButton(
                    onClick = onSync,
                    enabled = !isSyncing,
                ) {
                    Text(stringResource(R.string.wikis_settings_action_sync))
                }
            }
        },
    ) {
        // The source wiki's entity id, copied with a tap as the Entity ID row
        // is: the replica here is another entity, so no route here opens it.
        IdentityRow(label = stringResource(R.string.wikis_settings_field_source)) {
            DataChip(value = source, truncate = Truncate.MIDDLE)
        }
    }
}

@Composable
private fun HomePageSection(
    currentHome: String,
    isSaving: Boolean,
    onSave: (String) -> Unit,
) {
    var value by remember(currentHome) { mutableStateOf(currentHome.ifEmpty { "home" }) }
    val hasChanges = value != currentHome.ifEmpty { "home" }

    Section(
        title = stringResource(R.string.wikis_settings_section_home),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(
                text = stringResource(R.string.wikis_settings_field_home_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            MochiTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                enabled = !isSaving,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            MochiButton(
                onClick = { onSave(value) },
                enabled = hasChanges && !isSaving,
            ) {
                Text(stringResource(MochiR.string.common_save))
            }
        }
    }
}

@Composable
private fun DeleteSection(
    isDeleting: Boolean,
    onDelete: () -> Unit,
) {
    var showConfirm by remember { mutableStateOf(false) }

    Section(
        title = stringResource(R.string.wikis_settings_section_delete),
        action = {
            MochiOutlinedButton(
                onClick = { showConfirm = true },
                enabled = !isDeleting,
            ) {
                Text(stringResource(R.string.wikis_settings_delete_action))
            }
        },
        content = {},
    )

    if (showConfirm) {
        MochiAlertDialog(
            onDismissRequest = { showConfirm = false },
            title = stringResource(R.string.wikis_settings_delete_confirm_title),
            text = stringResource(R.string.wikis_settings_delete_confirm_message),
            confirmText = stringResource(R.string.wikis_settings_delete_action),
            onConfirm = {
                showConfirm = false
                onDelete()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}
