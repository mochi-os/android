// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.account

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.mochios.android.api.userMessage
import org.mochios.android.files.DownloadRequest
import org.mochios.android.files.MIME_ZIP
import org.mochios.android.files.rememberDownloadSaver
import org.mochios.android.ui.components.CopyButton
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButtonTone
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.SecureWindow
import org.mochios.settings.ui.login.StepUpHost
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.R as MochiR
import org.mochios.android.ui.components.CompactTextField
import org.mochios.settings.R
import androidx.compose.material.icons.filled.Refresh

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountScreen(
    onBack: () -> Unit,
    onClosed: () -> Unit = {},
    viewModel: AccountViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()

    // Closing soft-deletes the account and revokes every session; sign out so
    // the app drops to login (the user reactivates from the login flow).
    LaunchedEffect(Unit) {
        viewModel.closed.collect { onClosed() }
    }

    // The export bundle is built server-side; once ready, it goes where the
    // user picks, fetched by the settings client.
    val saveExport = rememberDownloadSaver { request, destination ->
        viewModel.saveExport(request.key, destination)
    }
    val save = { filename: String ->
        saveExport(DownloadRequest(key = filename, name = filename, mimeType = MIME_ZIP))
    }
    LaunchedEffect(Unit) {
        viewModel.exportReady.collect { filename -> save(filename) }
    }
    // While the screen is shown it reads how the export stands, and follows a
    // bundle being built until it is ready; it starts again once a new one is.
    val building = state.export == Export.Building
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(building) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.watchExport() }
    }

    // A failure is said over the screen, wherever the reader is, and cleared
    // once said.
    val snackbar = remember { SnackbarHostState() }
    val resources = LocalResources.current
    LaunchedEffect(state.error) {
        val failure = state.error
        if (failure != null) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.notices.collect { notice -> snackbar.showSnackbar(resources.getString(notice)) }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.account_title)) },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        if (state.isLoading && state.identity.entity.isBlank()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            IdentitySection(
                state = state,
                onNameDraftChange = viewModel::updateName,
                onSaveName = viewModel::saveName,
                onPrivacy = viewModel::setPrivacy,
            )

            DataSection(export = state.export, onExport = viewModel::exportData, onSave = save)

            // Administrators can't close their own account (a self-closed sole
            // admin would strand the server — enforced server-side too).
            if (state.identity.role != "administrator") {
                CloseAccountSection(onClose = viewModel::closeAccount)
            }
        }
    }

    StepUpHost(viewModel.stepUp)
}

/**
 * The data export: Download asks for a passphrase and starts the bundle; while
 * the server builds it the button says so, and a bundle built is saved straight
 * from it, as often as wanted, beside a button that starts a new one.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DataSection(
    export: Export,
    onExport: (passphrase: String) -> Unit,
    onSave: (file: String) -> Unit,
) {
    var showDialog by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeader(stringResource(R.string.account_data_section))
        Text(
            text = stringResource(R.string.account_data_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (export) {
            Export.Building -> MochiOutlinedButton(onClick = {}, enabled = false) {
                CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.account_data_preparing))
            }
            // The bundle stays on the server once saved, until it expires or
            // a new export replaces it: saving it again or starting afresh.
            is Export.Ready -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MochiOutlinedButton(onClick = { onSave(export.file) }) {
                    Text(stringResource(R.string.account_data_download))
                }
                MochiOutlinedButton(onClick = { showDialog = true }) {
                    Text(stringResource(R.string.account_data_new))
                }
            }
            Export.None -> MochiOutlinedButton(onClick = { showDialog = true }) {
                Text(stringResource(R.string.account_data_download))
            }
        }
    }

    if (showDialog) {
        var field by remember { mutableStateOf(TextFieldValue("")) }
        val passphrase = field.text
        MochiAlertDialog(
            onDismissRequest = { showDialog = false },
            title = stringResource(R.string.account_data_dialog_title),
            content = {
                // The dialog's own window: the screen's focus and keyboard
                // are not the ones the field is in.
                val keyboard = LocalSoftwareKeyboardController.current
                val focus = LocalFocusManager.current
                // The phrase is shown in the clear, as the web shows it: it is
                // the one string the user must get right and keep, and a typo
                // they cannot see seals the bundle with a phrase they do not
                // know. So the window stays out of screenshots, recordings and
                // Recents while the dialog is open.
                SecureWindow()
                // Scrolls where a large font or a short window leaves the
                // wrapped phrase no room.
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = stringResource(R.string.account_data_dialog_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.Top) {
                        // A ten-word phrase does not fit one line on a phone,
                        // and it is the one string the user must copy down, so
                        // it wraps rather than scrolling its tail out of view.
                        // Wrapping is all the lines are for: a line break or
                        // tab is a character the restore form cannot take, so
                        // it becomes a space, Enter is Done and Tab moves on,
                        // from a hardware keyboard as from the IME.
                        // Not a password field, which a password manager would
                        // offer to fill with a saved password (sealing the
                        // bundle with it) and to save the phrase from, and whose
                        // keyboard would take Latin letters only; but the
                        // keyboard is asked neither to learn the phrase nor
                        // to suggest it, and the phrase is marked
                        // sensitive, so no autofill request or accessibility
                        // service but a screen reader is given it.
                        InterceptPlatformTextInput(interceptor = { request, next ->
                            next.startInputMethod(Passphrase.unlearned(request))
                        }) {
                            MochiTextField(
                                value = field,
                                onValueChange = { field = Passphrase.spaced(it) },
                                minLines = 2,
                                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                                label = { Text(stringResource(R.string.account_data_passphrase)) },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Text,
                                    imeAction = ImeAction.Done,
                                    autoCorrectEnabled = false,
                                ),
                                // Shift+Tab moves back by itself.
                                modifier = Modifier.weight(1f).semantics { isSensitiveData = true }.onPreviewKeyEvent { event ->
                                    when {
                                        event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                                            if (event.type == KeyEventType.KeyDown) keyboard?.hide()
                                            true
                                        }
                                        event.key == Key.Tab && !event.isShiftPressed -> {
                                            if (event.type == KeyEventType.KeyDown) focus.moveFocus(FocusDirection.Next)
                                            true
                                        }
                                        else -> false
                                    }
                                },
                            )
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            MochiIconButton(onClick = {
                                val generated = Passphrase.generate()
                                field = TextFieldValue(generated, TextRange(generated.length))
                            }) {
                                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.account_data_generate))
                            }
                            // The phrase the bundle is sealed with, trimmed as
                            // the export trims it, copied as a secret kept out
                            // of the clipboard's preview, as recovery codes are.
                            if (passphrase.isNotBlank()) {
                                CopyButton(value = passphrase.trim(), sensitive = true)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.account_data_passphrase_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmText = stringResource(R.string.account_data_download),
            onConfirm = {
                val pass = passphrase.trim()
                showDialog = false
                onExport(pass)
            },
            confirmEnabled = Passphrase.long(passphrase.trim()),
            dismissText = stringResource(R.string.account_cancel),
        )
    }
}

@Composable
private fun CloseAccountSection(onClose: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeader(stringResource(R.string.account_close_section))
        MochiOutlinedButton(
            onClick = { confirming = true },
            tone = MochiButtonTone.Neutral,
        ) {
            Text(stringResource(R.string.account_close_action))
        }
    }

    if (confirming) {
        MochiAlertDialog(
            onDismissRequest = { confirming = false },
            title = stringResource(R.string.account_close_confirm_title),
            text = stringResource(R.string.account_close_confirm_body),
            confirmText = stringResource(R.string.account_close_action),
            onConfirm = {
                confirming = false
                onClose()
            },
            destructive = true,
            dismissText = stringResource(R.string.account_cancel),
        )
    }
}

@Composable
private fun IdentitySection(
    state: AccountUiState,
    onNameDraftChange: (String) -> Unit,
    onSaveName: () -> Unit,
    onPrivacy: (String) -> Unit,
) {
    val id = state.identity
    val context = LocalContext.current
    var editingName by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeader(stringResource(R.string.account_section_identity))

        IdentityFieldRow(label = stringResource(R.string.account_identity_name)) {
            if (editingName) {
                CompactTextField(
                    value = state.nameDraft,
                    onValueChange = onNameDraftChange,
                    modifier = Modifier.weight(1f),
                )
                MochiTextButton(onClick = {
                    onSaveName()
                    editingName = false
                }) { Text(stringResource(R.string.account_save)) }
                MochiTextButton(onClick = {
                    onNameDraftChange(id.name)
                    editingName = false
                }) { Text(stringResource(R.string.account_cancel)) }
            } else {
                Text(
                    text = id.name.ifBlank { id.username },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                MochiIconButton(
                    onClick = { editingName = true },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = stringResource(R.string.account_rename),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        IdentityFieldRow(label = stringResource(R.string.account_identity_username)) {
            Text(
                text = id.username,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
        }
        IdentityFieldRow(label = stringResource(R.string.account_identity_fingerprint)) {
            ValueChip(
                text = chunkedFingerprint(id.fingerprint),
                monospace = true,
                modifier = Modifier.weight(1f),
            )
            if (id.fingerprint.isNotBlank()) {
                CopyButton(
                    value = id.fingerprint,
                    contentDescription = stringResource(R.string.account_copy),
                )
            }
        }
        IdentityFieldRow(label = stringResource(R.string.account_identity_identity)) {
            ValueChip(text = id.entity, monospace = true, modifier = Modifier.weight(1f))
            if (id.entity.isNotBlank()) {
                CopyButton(
                    value = id.entity,
                    contentDescription = stringResource(R.string.account_copy),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.account_identity_directory_toggle),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            // It moves when tapped and keeps its look while the change goes.
            Switch(
                checked = id.privacy == "public",
                onCheckedChange = { on -> onPrivacy(if (on) "public" else "private") },
            )
        }
    }
}

@Composable
private fun IdentityFieldRow(
    label: String,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(120.dp),
        )
        content()
    }
}

@Composable
private fun ValueChip(text: String, monospace: Boolean = false, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        )
    }
}

/** Insert a hyphen every 3 chars — matches the web UI's fingerprint chunking. */
private fun chunkedFingerprint(raw: String): String {
    if (raw.isBlank()) return raw
    return raw.chunked(3).joinToString("-")
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}
