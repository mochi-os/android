// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.login

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatRelativeTime
import org.mochios.android.ui.components.CopyButton
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.codeDigits
import org.mochios.android.ui.components.rememberCopier
import org.mochios.android.util.providerName
import org.mochios.android.util.webUri
import org.mochios.android.api.userMessage
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.SecureWindow
import org.mochios.settings.R
import org.mochios.settings.api.MethodInfo
import org.mochios.settings.api.OAuthIdentity
import org.mochios.settings.api.Passkey

// One row per login method. The primary factors offer disabled/allowed/required;
// recovery is two-state (sufficient-or-off, never an AND-ed requirement).
private data class MethodRow(val method: String, val twoState: Boolean)

private val LOGIN_METHOD_ROWS = listOf(
    MethodRow("email", false),
    MethodRow("passkey", false),
    MethodRow("totp", false),
    MethodRow("oauth", false),
    MethodRow("recovery", true),
)

/** Whether the server administrator has turned the method [info] describes off. */
private fun turnedOff(info: MethodInfo?): Boolean = info?.system == "disabled"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    onBack: () -> Unit,
    viewModel: LoginViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val totpSetup by viewModel.newTotpSetup.collectAsState()
    val totpCheck by viewModel.totpCheck.collectAsState()
    val recoveryCodes by viewModel.newRecoveryCodes.collectAsState()
    val launchUrl by viewModel.oauthLaunchUrl.collectAsState()
    val context = LocalContext.current
    val copier = rememberCopier()
    val snackbar = remember { SnackbarHostState() }
    // The screen is several screens tall, so a failure is said over it,
    // wherever the reader is, and cleared once said. The full-screen arm below
    // is for a first read that failed.
    LaunchedEffect(state.error) {
        val failure = state.error
        if (failure != null && state.methods.isNotEmpty()) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }

    LaunchedEffect(launchUrl) {
        val url = launchUrl ?: return@LaunchedEffect
        // The provider URL is the server's, and ACTION_VIEW dispatches on the
        // scheme, so only a web scheme may leave the app.
        webUri(url)?.let { target ->
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, target).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
        }
        viewModel.consumeOAuthLaunchUrl()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.login_title)) },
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
        if (state.isLoading && state.methods.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        val failure = state.error
        if (failure != null && state.methods.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding)) {
                ErrorState(error = failure, onRetry = viewModel::refresh)
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LoginRequirementsSection(
                methods = state.methods,
                busy = state.methodBusy,
                onChange = viewModel::setMethodState,
            )
            HorizontalDivider()

            val passkeyFallback = stringResource(R.string.login_method_passkey)
            PasskeysSection(
                passkeys = state.passkeys,
                turnedOff = turnedOff(state.methods["passkey"]),
                onRegister = { name -> viewModel.registerPasskey(name, passkeyFallback) },
                onRename = viewModel::renamePasskey,
                onDelete = viewModel::deletePasskey,
            )
            HorizontalDivider()

            TotpSection(
                enabled = state.totpEnabled,
                turnedOff = turnedOff(state.methods["totp"]),
                onSetup = viewModel::beginTotpSetup,
                onDisable = viewModel::disableTotp,
            )
            HorizontalDivider()

            OAuthSection(
                identities = state.oauth,
                providers = state.oauthProviders,
                onUnlink = viewModel::unlinkOAuth,
                onLink = viewModel::linkOAuth,
            )
            HorizontalDivider()

            RecoveryCodesSection(
                count = state.recoveryCount,
                turnedOff = turnedOff(state.methods["recovery"]),
                onGenerate = viewModel::generateRecovery,
            )
        }
    }

    StepUpHost(viewModel.stepUp)

    totpSetup?.let { setup ->
        TotpSetupDialog(
            secret = setup.secret,
            url = setup.url,
            check = totpCheck,
            onCancel = viewModel::cancelTotpSetup,
            onEdit = viewModel::editTotpCode,
            onVerify = { code -> viewModel.verifyTotp(code) },
        )
    }
    recoveryCodes?.let { codes ->
        RecoveryCodesDialog(
            codes = codes,
            onCopyAll = {
                copier.copy(codes.joinToString("\n"), label = "recovery codes", sensitive = true)
            },
            onDone = viewModel::acknowledgeRecoveryCodes,
        )
    }
}

// ---------- Login requirements (tri-state grid) ----------

@Composable
private fun methodLabel(method: String): String = when (method) {
    "email" -> stringResource(R.string.login_method_email)
    "passkey" -> stringResource(R.string.login_method_passkey)
    "totp" -> stringResource(R.string.login_method_totp)
    "oauth" -> stringResource(R.string.login_method_oauth)
    "recovery" -> stringResource(R.string.login_method_recovery)
    else -> method
}

private fun methodVisible(method: String, info: MethodInfo): Boolean = when (method) {
    "oauth" -> info.available || info.state == "required"
    "recovery" -> info.system != "disabled"
    else -> true
}

@Composable
private fun LoginRequirementsSection(
    methods: Map<String, MethodInfo>,
    busy: Boolean,
    onChange: (String, String) -> Unit,
) {
    SectionHeader(stringResource(R.string.login_section_methods))
    LOGIN_METHOD_ROWS.forEach { row ->
        val info = methods[row.method] ?: return@forEach
        if (!methodVisible(row.method, info)) return@forEach

        val base = if (row.twoState) listOf("disabled", "allowed")
        else listOf("disabled", "allowed", "required")
        // Always include the current state so an operator-set value stays visible.
        val slots = if (base.contains(info.state)) base else base + info.state

        val unavailable = buildSet {
            if (info.system == "disabled") { add("allowed"); add("required") }
            if (info.system == "required") { add("disabled"); add("allowed") }
            if (!info.available) { add("allowed"); add("required") }
        }

        // Stack the label above the state buttons (matching SystemSettings'
        // SettingRow). Side-by-side, the three state buttons claim the row
        // width and crush the label into a sliver on the left.
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        ) {
            Text(
                text = methodLabel(row.method),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(6.dp))
            MethodStatePicker(
                value = info.state,
                slots = slots,
                busy = busy,
                onPick = { next -> onChange(row.method, next) },
                unavailable = unavailable,
            )
        }
    }
}

// ---------- Passkeys ----------

/** The line under a section whose method the server administrator turned off. */
@Composable
private fun TurnedOffNote(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun PasskeysSection(
    passkeys: List<Passkey>,
    turnedOff: Boolean,
    onRegister: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
) {
    var showRegister by remember { mutableStateOf(false) }
    SectionHeader(stringResource(R.string.account_section_passkeys))
    if (turnedOff) TurnedOffNote(stringResource(R.string.account_passkeys_turned_off))
    if (passkeys.isEmpty()) {
        Text(
            stringResource(R.string.account_passkeys_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        // Keyed by id, so a row's rename and delete state stays with its
        // passkey when the list re-sorts or loses a row above it.
        passkeys.forEach { p ->
            key(p.id) {
                PasskeyRow(p, onRename, onDelete)
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    MochiOutlinedButton(onClick = { showRegister = true }, enabled = !turnedOff) {
        Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.account_passkey_register))
    }

    if (showRegister) {
        var draft by remember { mutableStateOf("") }
        MochiAlertDialog(
            onDismissRequest = { showRegister = false; draft = "" },
            title = stringResource(R.string.account_passkey_register_title),
            content = {
                MochiTextField(
                    value = draft,
                    onValueChange = { draft = passkeyNameLimit(it) },
                    label = { Text(stringResource(R.string.account_passkey_name_label)) },
                    singleLine = true,
                )
            },
            confirmText = stringResource(R.string.account_passkey_register),
            onConfirm = {
                showRegister = false
                onRegister(draft)
                draft = ""
            },
            dismissText = stringResource(R.string.account_cancel),
        )
    }
}

@Composable
private fun PasskeyRow(
    passkey: Passkey,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
) {
    var renaming by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    val rename = passkeyRename(draft, passkey.name)

    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                if (renaming) {
                    MochiTextField(
                        value = draft,
                        onValueChange = { draft = passkeyNameLimit(it) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(text = passkey.name, fontWeight = FontWeight.SemiBold)
                    UsageLines(created = passkey.created, used = passkey.lastUsed, never = true)
                }
            }
            if (renaming) {
                MochiTextButton(
                    onClick = {
                        rename?.let { onRename(passkey.id, it) }
                        renaming = false
                    },
                    enabled = rename != null,
                ) { Text(stringResource(R.string.account_save)) }
                MochiTextButton(onClick = { renaming = false }) {
                    Text(stringResource(R.string.account_cancel))
                }
            } else {
                // Each rename starts from the name the passkey has now, not
                // from text left behind by an abandoned or failed one.
                MochiIconButton(onClick = { draft = passkey.name; renaming = true }) {
                    Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.account_rename))
                }
                MochiIconButton(onClick = { confirmDelete = true }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.account_delete),
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        MochiAlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = stringResource(R.string.account_passkey_delete_title),
            text = stringResource(R.string.account_passkey_delete_message, passkey.name),
            confirmText = stringResource(R.string.account_delete),
            onConfirm = {
                confirmDelete = false
                onDelete(passkey.id)
            },
            destructive = true,
            dismissText = stringResource(R.string.account_cancel),
        )
    }
}

// ---------- Authenticator app ----------

@Composable
internal fun TotpSection(enabled: Boolean, turnedOff: Boolean, onSetup: () -> Unit, onDisable: () -> Unit) {
    var confirmDisable by remember { mutableStateOf(false) }
    SectionHeader(stringResource(R.string.account_section_totp))
    if (turnedOff) TurnedOffNote(stringResource(R.string.account_totp_turned_off))
    if (enabled) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.account_totp_enabled),
                modifier = Modifier.weight(1f),
                fontWeight = FontWeight.SemiBold,
            )
            MochiOutlinedButton(onClick = { confirmDisable = true }) {
                Text(stringResource(R.string.account_disable))
            }
        }
    } else {
        MochiOutlinedButton(onClick = onSetup, enabled = !turnedOff) {
            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.account_totp_setup))
        }
    }

    if (confirmDisable) {
        MochiAlertDialog(
            onDismissRequest = { confirmDisable = false },
            title = stringResource(R.string.account_totp_disable_title),
            text = stringResource(R.string.account_totp_disable_message),
            confirmText = stringResource(R.string.account_disable),
            onConfirm = {
                confirmDisable = false
                onDisable()
            },
            destructive = true,
            dismissText = stringResource(R.string.account_cancel),
        )
    }
}

@Composable
internal fun TotpSetupDialog(
    secret: String,
    url: String,
    onCancel: () -> Unit,
    onVerify: (String) -> Unit,
    check: TotpCheck = TotpCheck(),
    onEdit: () -> Unit = {},
) {
    var code by remember { mutableStateOf("") }
    // A wrong code is the code field's to say; any other failure goes under the form.
    val wrong = check.failure?.takeIf { check.code }
    MochiAlertDialog(
        onDismissRequest = onCancel,
        title = stringResource(R.string.account_totp_setup_title),
        error = check.failure?.takeIf { !check.code },
        content = {
            SecureWindow()
            Column {
                Text(stringResource(R.string.account_totp_setup_step1))
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = secret,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    CopyButton(
                        value = secret,
                        contentDescription = stringResource(R.string.account_copy),
                        sensitive = true,
                    )
                }
                if (url.startsWith("otpauth:")) {
                    // The otpauth URL enrols the secret in one tap. Nothing
                    // can ask which apps handle the scheme, so a device
                    // without one simply refuses the intent. Only that scheme
                    // is offered, so the server cannot hand the client an
                    // arbitrary intent URI to fire.
                    val context = LocalContext.current
                    MochiTextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                // launch-ok: otpauth:// enrolment URI from the server, not a web URL
                                Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                },
                            )
                        }
                    }) {
                        Text(stringResource(R.string.account_totp_open))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.account_totp_setup_step2))
                Spacer(Modifier.height(8.dp))
                MochiTextField(
                    value = code,
                    onValueChange = {
                        val digits = codeDigits(it, 6)
                        if (digits != code) onEdit()
                        code = digits
                    },
                    label = { Text(stringResource(R.string.account_totp_code)) },
                    isError = wrong != null,
                    supportingText = wrong?.let { { Text(it) } },
                    singleLine = true,
                )
            }
        },
        confirmText = stringResource(R.string.account_totp_verify),
        onConfirm = { onVerify(code) },
        confirmEnabled = code.length == 6,
        confirmLoading = check.verifying,
        dismissText = stringResource(R.string.account_cancel),
    )
}

// ---------- Recovery codes ----------

@Composable
internal fun RecoveryCodesSection(count: Int, turnedOff: Boolean = false, onGenerate: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    SectionHeader(stringResource(R.string.account_section_recovery))
    if (turnedOff) TurnedOffNote(stringResource(R.string.account_recovery_turned_off))
    Text(
        if (count > 0) pluralStringResource(R.plurals.account_recovery_count, count, LocalFormat.current.formatNumber(count))
        else stringResource(R.string.account_recovery_none),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(6.dp))
    MochiOutlinedButton(
        onClick = { if (count > 0) confirm = true else onGenerate() },
        enabled = !turnedOff,
    ) {
        Text(
            if (count > 0) stringResource(R.string.account_recovery_regenerate)
            else stringResource(R.string.account_recovery_generate),
        )
    }
    if (confirm) {
        MochiAlertDialog(
            onDismissRequest = { confirm = false },
            title = stringResource(R.string.account_recovery_regen_title),
            text = stringResource(R.string.account_recovery_regen_message),
            confirmText = stringResource(R.string.account_recovery_regenerate),
            onConfirm = {
                confirm = false
                onGenerate()
            },
            destructive = true,
            dismissText = stringResource(R.string.account_cancel),
        )
    }
}

/** The codes are shown once, so only Done closes the dialog: a tap beside it
 *  or Back would lose them. */
@Composable
internal fun RecoveryCodesDialog(codes: List<String>, onCopyAll: () -> Unit, onDone: () -> Unit) {
    MochiAlertDialog(
        onDismissRequest = {},
        onDismiss = onDone,
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = stringResource(R.string.account_recovery_codes_title),
        content = {
            SecureWindow()
            Column {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(10.dp),
                ) {
                    Text(
                        stringResource(R.string.account_recovery_codes_warning),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(12.dp))
                codes.forEach { code ->
                    Text(
                        text = code,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmText = stringResource(R.string.account_copy_all),
        onConfirm = onCopyAll,
        dismissText = stringResource(R.string.account_done),
    )
}

// ---------- Third-party login (OAuth) ----------

@Composable
internal fun OAuthSection(
    identities: List<OAuthIdentity>,
    providers: List<String>,
    onUnlink: (String) -> Unit,
    onLink: (String) -> Unit,
) {
    SectionHeader(stringResource(R.string.account_section_oauth))
    if (identities.isEmpty()) {
        Text(
            stringResource(R.string.account_oauth_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        identities.forEach { id ->
            var confirm by remember(id.provider) { mutableStateOf(false) }
            MochiCard(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(providerName(id.provider), fontWeight = FontWeight.SemiBold)
                        val address = id.account.ifBlank { id.email }
                        if (address.isNotBlank()) {
                            Text(
                                address,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        UsageLines(used = id.used)
                    }
                    MochiOutlinedButton(onClick = { confirm = true }) {
                        Text(stringResource(R.string.account_unlink))
                    }
                }
            }
            if (confirm) {
                MochiAlertDialog(
                    onDismissRequest = { confirm = false },
                    title = stringResource(R.string.account_oauth_unlink_title),
                    text = unlinkMessage(id),
                    confirmText = stringResource(R.string.account_unlink),
                    onConfirm = {
                        confirm = false
                        onUnlink(id.provider)
                    },
                    destructive = true,
                    dismissText = stringResource(R.string.account_cancel),
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    val linkedProviders = identities.map { it.provider.lowercase() }.toSet()
    val available = providers.filter { it !in linkedProviders }
    if (available.isNotEmpty()) {
        var showLink by remember { mutableStateOf(false) }
        MochiOutlinedButton(onClick = { showLink = true }) {
            Icon(Icons.Default.Add, contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.account_oauth_link))
        }
        if (showLink) {
            MochiAlertDialog(
                onDismissRequest = { showLink = false },
                title = stringResource(R.string.account_oauth_link_title),
                content = {
                    Column {
                        available.forEach { provider ->
                            MochiTextButton(
                                onClick = {
                                    showLink = false
                                    onLink(provider)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(providerName(provider))
                            }
                        }
                    }
                },
                confirmText = stringResource(R.string.account_cancel),
                onConfirm = { showLink = false },
            )
        }
    }
}

/**
 * When a sign-in method was added and last used, in small muted lines under
 * its name: the date it was [created], and how long ago it was [used]. A
 * time the server leaves at 0 has no line, except a last use with [never],
 * as a passkey has, which says it was never used.
 */
@Composable
internal fun UsageLines(created: Long = 0, used: Long = 0, never: Boolean = false) {
    val format = LocalFormat.current
    if (created > 0) {
        Text(
            stringResource(R.string.account_created, format.formatDate(created)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (used > 0 || never) {
        val ago = if (used > 0) {
            format.formatRelativeTime(used)
        } else {
            stringResource(R.string.system_users_last_never)
        }
        Text(
            stringResource(R.string.account_last_used, ago),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * What unlinking [identity]'s sign-in takes away. A network's sign-in names
 * the linked account it signs in with, which stays linked.
 */
@Composable
internal fun unlinkMessage(identity: OAuthIdentity): String =
    if (identity.account.isNotBlank()) {
        stringResource(R.string.account_oauth_unlink_network, identity.account)
    } else {
        stringResource(R.string.account_oauth_unlink_message, providerName(identity.provider))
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
