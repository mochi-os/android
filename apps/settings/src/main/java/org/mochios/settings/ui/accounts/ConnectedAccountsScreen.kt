// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.accounts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.userMessage
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.util.providerName
import org.mochios.settings.R
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
import org.mochios.settings.api.ConnectedAccount
import org.mochios.settings.api.Device
import org.mochios.settings.api.Provider
import org.mochios.settings.ui.login.StepUpHost
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.text.input.VisualTransformation

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectedAccountsScreen(
    onBack: () -> Unit,
    viewModel: ConnectedAccountsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf<ConnectedAccount?>(null) }
    var settingsOf by remember { mutableStateOf<ConnectedAccount?>(null) }
    var deleting by remember { mutableStateOf<ConnectedAccount?>(null) }
    var forgetting by remember { mutableStateOf<Device?>(null) }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.toasts.collect { snackbar.showSnackbar(it) }
    }
    // An error while content is on screen is shown over it rather than
    // replacing it: the full-screen arm below only fires when there is
    // nothing to show, and nothing on it can reach a refresh to clear it.
    LaunchedEffect(state.error) {
        val failure = state.error
        if (failure != null && (state.accounts.isNotEmpty() || state.providers.isNotEmpty())) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.accounts_title)) },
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
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when {
                state.isLoading && state.accounts.isEmpty() && state.providers.isEmpty() ->
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                state.error != null && state.accounts.isEmpty() && state.providers.isEmpty() -> ErrorState(
                    error = state.error!!,
                    onRetry = { viewModel.refresh() },
                )
                else -> LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item("add") {
                        MochiOutlinedButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Add, contentDescription = null)
                            Spacer(Modifier.size(8.dp))
                            Text(stringResource(R.string.accounts_add))
                        }
                    }
                    // An account bound to a listed device is that device's,
                    // shown in its row; forgetting the device removes it.
                    val deviceIds = state.devices.map { it.id }.toSet()
                    val visible = state.accounts.filter { it.device.isBlank() || it.device !in deviceIds }
                    if (state.devices.isNotEmpty()) {
                        item("devices") {
                            Text(
                                stringResource(R.string.accounts_devices),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        items(
                            state.devices.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label }),
                            key = { "device:" + it.id },
                        ) { device ->
                            DeviceRow(
                                device = device,
                                accounts = state.accounts.filter { it.device == device.id },
                                onForget = { forgetting = device },
                            )
                        }
                    }
                    if (visible.isEmpty()) {
                        item("empty") {
                            Text(
                                stringResource(R.string.accounts_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        items(visible, key = { it.id }) { account ->
                            AccountRow(
                                account = account,
                                providers = state.providers,
                                onVerify = { verifying = account },
                                onSettings = { settingsOf = account },
                                onTest = { viewModel.test(account.id) },
                                onRemove = { deleting = account },
                                onToggleNotify = { viewModel.toggleNotifyDefault(account.id, it) },
                                onSetAiDefault = { viewModel.setAiDefault(account.id) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (adding) {
        AddAccountDialog(
            providers = state.providers,
            onDismiss = { adding = false },
            onSave = { type, fields ->
                viewModel.addAccount(type, fields)
                adding = false
            },
        )
    }
    verifying?.let { acc ->
        VerifyDialog(
            account = acc,
            onDismiss = { verifying = null },
            onVerify = { code ->
                viewModel.verify(acc.id, code)
                verifying = null
            },
            onResend = { viewModel.resend(acc.id) },
        )
    }
    settingsOf?.let { acc ->
        AccountSettingsDialog(
            account = acc,
            onDismiss = { settingsOf = null },
            onSave = { name, model ->
                val fields = HashMap<String, String>()
                fields["label"] = name
                if (acc.type == "openai" || acc.type == "claude") {
                    fields["model"] = model
                }
                viewModel.update(acc.id, fields)
                settingsOf = null
            },
        )
    }
    StepUpHost(viewModel.stepUp)
    deleting?.let { acc ->
        // Removing an account the user signs in with revokes what it was
        // granted; the identity itself stays until it is unlinked on the
        // Login page, and the confirmation says so.
        val provider = state.providers.firstOrNull { it.type == acc.type }
        val removal = removal(acc, revocable(acc, provider))
        MochiAlertDialog(
            onDismissRequest = { deleting = null },
            title = when (removal) {
                Removal.Revoke -> stringResource(R.string.accounts_revoke)
                Removal.Hosted -> stringResource(R.string.networks_remove_title)
                Removal.Linked -> stringResource(R.string.networks_unlink_title)
                Removal.Plain -> stringResource(R.string.accounts_remove_title)
            },
            text = when (removal) {
                Removal.Revoke -> stringResource(
                    R.string.accounts_revoke_confirm,
                    displayName(acc),
                    providerName(acc.type),
                )
                Removal.Hosted -> stringResource(R.string.networks_remove_message, acc.identifier)
                Removal.Linked -> stringResource(R.string.networks_unlink_message, acc.identifier, acc.server)
                Removal.Plain -> stringResource(R.string.accounts_remove_message, displayName(acc))
            },
            confirmText = when (removal) {
                Removal.Revoke -> stringResource(R.string.accounts_revoke)
                Removal.Linked -> stringResource(R.string.networks_unlink)
                else -> stringResource(R.string.accounts_remove)
            },
            onConfirm = {
                viewModel.remove(acc)
                deleting = null
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
    forgetting?.let { device ->
        MochiAlertDialog(
            onDismissRequest = { forgetting = null },
            title = stringResource(R.string.accounts_forget_title),
            text = stringResource(R.string.accounts_forget_message, device.label.ifBlank { stringResource(R.string.notifprefs_dest_device) }),
            confirmText = stringResource(R.string.accounts_forget),
            onConfirm = {
                viewModel.forgetDevice(device.id)
                forgetting = null
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

// A device with the transport of the push account registered from it, and a
// Forget action that takes that account with the device.
@Composable
internal fun DeviceRow(
    device: Device,
    accounts: List<ConnectedAccount>,
    onForget: () -> Unit,
) {
    val format = LocalFormat.current
    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.label.ifBlank { stringResource(R.string.notifprefs_dest_device) },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                val transports = accounts.map { providerName(it.type) }
                if (transports.isNotEmpty()) {
                    Text(
                        format.formatList(transports),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    stringResource(R.string.accounts_device_seen, format.formatTimestamp(device.seen)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            MochiOutlinedButton(onClick = onForget) {
                Text(stringResource(R.string.accounts_forget))
            }
        }
    }
}

@Composable
internal fun AccountRow(
    account: ConnectedAccount,
    providers: List<Provider>,
    onVerify: () -> Unit,
    onSettings: () -> Unit,
    onTest: () -> Unit,
    onRemove: () -> Unit,
    onToggleNotify: (Boolean) -> Unit,
    onSetAiDefault: () -> Unit,
) {
    val provider = providers.firstOrNull { it.type == account.type }
    val needsVerify = provider?.verify == true && account.verified == 0
    val isAi = account.type == "claude" || account.type == "openai"
    // Notify by default: never on a network's account, whose switch turns the
    // account itself on or off.
    val notifyCapable = provider != null && "notify" in provider.capabilities &&
        "network" !in provider.capabilities
    // An account the user signed in through carries what it has been granted
    // so far, which is the useful thing to say about it: "Sign-in" alone, or
    // "Sign-in and Calendar" once a calendar has been linked through it.
    val oauth = isOauth(account, provider)
    val granted = LocalFormat.current.formatList(account.granted.map { capability -> capabilityLabel(capability) })
    val revocable = revocable(account, provider)
    // Only a sign-in provider grants the sign-in, so the grants decide alone:
    // the server leaves a provider out of its list once its sign-in is turned
    // off, while the account it linked still signs the user in.
    val loginOnly = account.granted == listOf(CAPABILITY_LOGIN)
    var menu by remember { mutableStateOf(false) }

    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = displayName(account),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (isAi && account.default == "ai") {
                        Spacer(Modifier.size(8.dp))
                        Text(
                            stringResource(R.string.accounts_default_for_ai),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    text = providerName(account.type),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val statusRes = when {
                    needsVerify -> R.string.accounts_status_pending
                    provider?.verify == true && account.verified > 0 -> R.string.accounts_status_verified
                    else -> R.string.accounts_status_connected
                }
                Text(
                    text = if (oauth && granted.isNotEmpty()) granted else stringResource(statusRes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (notifyCapable) {
                Switch(
                    checked = account.enabled > 0,
                    onCheckedChange = onToggleNotify,
                )
            }
            // An account that only signs the user in has no actions here: it
            // has nothing to test, its address is the provider's, and it is
            // ended on the Login page, by unlinking it there.
            if (!loginOnly) Box {
                MochiIconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreHoriz, contentDescription = stringResource(R.string.networks_account_actions))
                }
                MochiDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (needsVerify) {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.accounts_verify)) },
                            onClick = { menu = false; onVerify() },
                            leadingIcon = { Icon(Icons.Outlined.VerifiedUser, contentDescription = null) },
                        )
                    }
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.accounts_test)) },
                        onClick = { menu = false; onTest() },
                        leadingIcon = { Icon(Icons.Outlined.MonitorHeart, contentDescription = null) },
                    )
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.accounts_settings)) },
                        onClick = { menu = false; onSettings() },
                        leadingIcon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                    )
                    if (isAi && account.default != "ai") {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.accounts_set_default_ai)) },
                            onClick = { menu = false; onSetAiDefault() },
                            leadingIcon = { Icon(Icons.Outlined.AutoAwesome, contentDescription = null) },
                        )
                    }
                    MochiDropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (revocable) R.string.accounts_revoke else R.string.accounts_remove,
                                ),
                            )
                        },
                        onClick = { menu = false; onRemove() },
                        leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun AddAccountDialog(
    providers: List<Provider>,
    onDismiss: () -> Unit,
    onSave: (String, Map<String, String>) -> Unit,
) {
    // Only form providers can be added here; browser-flow ones (push
    // registrations) arrive through the device's own registration.
    val formProviders = providers.filter { it.flow == "form" }
    var selectedType by remember(formProviders) {
        mutableStateOf(formProviders.firstOrNull()?.type ?: "")
    }
    val provider = formProviders.firstOrNull { it.type == selectedType }
    val values = remember(selectedType) {
        mutableStateMapOf<String, String>().apply { putAll(prefilled(provider)) }
    }
    val canSave = provider != null &&
        provider.fields.all { !it.required || values[it.name].orEmpty().isNotBlank() }

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.accounts_add_title),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.accounts_type_label), style = MaterialTheme.typography.labelMedium)
                for (p in formProviders) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = selectedType == p.type, onClick = { selectedType = p.type })
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selectedType == p.type, onClick = { selectedType = p.type })
                        Text(providerName(p.type))
                    }
                }
                Spacer(Modifier.height(8.dp))
                provider?.fields?.forEach { field ->
                    // Credentials are masked and kept off the IME's
                    // personalised-learning path.
                    val secret = field.type == "password"
                    MochiTextField(
                        value = values[field.name].orEmpty(),
                        onValueChange = { values[field.name] = it },
                        // The server sends each field's label in the user's
                        // language, and its example value as the placeholder.
                        label = { Text(field.label.ifEmpty { field.name }) },
                        placeholder = if (field.placeholder.isNotEmpty()) {
                            { Text(field.placeholder) }
                        } else {
                            null
                        },
                        singleLine = true,
                        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = when (field.type) {
                                "password" -> KeyboardType.Password
                                "email" -> KeyboardType.Email
                                "url" -> KeyboardType.Uri
                                else -> KeyboardType.Text
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmText = stringResource(MochiR.string.common_save),
        onConfirm = {
            val fields = HashMap<String, String>()
            provider?.fields?.forEach { field ->
                val value = values[field.name].orEmpty().trim()
                if (value.isNotEmpty()) fields[field.name] = value
            }
            onSave(selectedType, fields)
        },
        confirmEnabled = canSave,
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

/**
 * What a provider's form starts with, as the web's does: each optional text
 * field that has an example value holds it, an AI account's model its default.
 */
internal fun prefilled(provider: Provider?): Map<String, String> =
    provider?.fields.orEmpty()
        .filter { !it.required && it.type == "text" && it.placeholder.isNotEmpty() }
        .associate { it.name to it.placeholder }

@Composable
private fun VerifyDialog(
    account: ConnectedAccount,
    onDismiss: () -> Unit,
    onVerify: (String) -> Unit,
    onResend: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.accounts_verify),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.accounts_verify_hint, account.identifier.ifBlank { account.label }),
                    style = MaterialTheme.typography.bodyMedium,
                )
                MochiTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text(stringResource(R.string.accounts_verify_code)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MochiTextButton(onClick = onResend) {
                    Text(stringResource(R.string.accounts_verify_resend))
                }
            }
        },
        confirmText = stringResource(R.string.accounts_verify),
        onConfirm = { onVerify(code.trim()) },
        confirmEnabled = code.trim().isNotEmpty(),
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

@Composable
internal fun AccountSettingsDialog(
    account: ConnectedAccount,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    val originalName = account.label.ifBlank { displayName(account) }
    val originalModel = if (account.identifier == "default") "" else account.identifier
    var name by remember { mutableStateOf(originalName) }
    val isAi = account.type == "openai" || account.type == "claude"
    var model by remember { mutableStateOf(originalModel) }
    // Saving what the dialog opened with would write the shown name, an
    // address when the account has no name of its own, over the empty label.
    val changed = name.trim() != originalName.trim() || (isAi && model.trim() != originalModel.trim())
    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.accounts_settings),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MochiTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.accounts_field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isAi) {
                    MochiTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text(stringResource(R.string.accounts_field_model)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmText = stringResource(MochiR.string.common_save),
        onConfirm = { onSave(name.trim(), model.trim()) },
        confirmEnabled = changed,
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

private fun displayName(account: ConnectedAccount): String {
    if (account.label.isNotBlank()) return account.label
    if (account.identifier.isNotBlank() && account.type in IDENTIFIED) return account.identifier
    return providerName(account.type)
}

/**
 * The account types whose identifier is worth showing as a name: the address
 * or handle the user knows the account by.
 */
private val IDENTIFIED = setOf(
    "email", "google", "microsoft", "github", "facebook", "x", "apple", "caldav",
)

/** The capability an account holds only to sign the user in. */
private const val CAPABILITY_LOGIN = "login"

/** One granted capability, in words. */
@Composable
private fun capabilityLabel(capability: String): String = when (capability) {
    CAPABILITY_LOGIN -> stringResource(R.string.accounts_capability_login)
    "calendar" -> stringResource(R.string.accounts_capability_calendar)
    "notify" -> stringResource(R.string.accounts_capability_notify)
    "ai" -> stringResource(R.string.accounts_capability_ai)
    "mcp" -> stringResource(R.string.accounts_capability_mcp)
    else -> capability
}

/**
 * Whether a provider's sign-in owns [account]. Its grants say so as well as
 * its [provider]'s listing, since the server stops listing a provider whose
 * sign-in is turned off and only such a provider grants the sign-in.
 */
internal fun isOauth(account: ConnectedAccount, provider: Provider?): Boolean =
    provider?.flow == "oauth" || CAPABILITY_LOGIN in account.granted

/**
 * Whether removing [account] revokes what a provider's sign-in granted it
 * besides the sign-in, which stays until it is unlinked on the Login page.
 */
internal fun revocable(account: ConnectedAccount, provider: Provider?): Boolean =
    isOauth(account, provider) && account.granted.any { it != CAPABILITY_LOGIN }

/**
 * What removing an account does, for its confirmation to say: revoking a
 * sign-in provider's grants, removing a hosted account on another network
 * with everything it published, unlinking a linked one, or plainly removing
 * any other, as the Networks screen words the two network kinds.
 */
internal enum class Removal { Revoke, Hosted, Linked, Plain }

internal fun removal(acc: ConnectedAccount, revoking: Boolean): Removal = when {
    revoking -> Removal.Revoke
    acc.hosted == true -> Removal.Hosted
    acc.hosted == false -> Removal.Linked
    else -> Removal.Plain
}
