// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.networks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.ui.components.CopyButton
import org.mochios.android.ui.components.FilterChipRow
import org.mochios.android.ui.components.InlineErrorState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiDropdownField
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.SecureWindow
import org.mochios.android.util.NaturalCompare
import org.mochios.settings.R
import org.mochios.settings.api.Availability
import org.mochios.settings.api.Handle
import org.mochios.settings.api.NetworkAccount
import org.mochios.settings.api.NetworkFeed
import org.mochios.settings.api.NetworkProvider
import org.mochios.android.R as MochiR

/** A progress ring the size of a button's icon, for a button whose action is running. */
@Composable
private fun ButtonProgress() {
    CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
}

/**
 * Linking an existing account: the network, then what its provider's form
 * asks; a server's consent takes the user to the browser and back. [initial]
 * is the provider chosen as it opens, the first offered where it is none.
 * A refusal, handed back to [onLink]'s last argument, is said under the form,
 * since it may be any of the provider's fields that the server would not take.
 */
@Composable
internal fun LinkDialog(
    providers: List<NetworkProvider>,
    busy: Boolean,
    onLink: (type: String, fields: Map<String, String>, oauth: Boolean, onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    initial: String? = null,
) {
    var type by remember {
        mutableStateOf((providers.firstOrNull { it.type == initial } ?: providers.firstOrNull())?.type.orEmpty())
    }
    var picking by remember { mutableStateOf(false) }
    val values = remember(type) { mutableStateMapOf<String, String>() }
    var failure by remember { mutableStateOf<String?>(null) }
    val provider = providers.firstOrNull { it.type == type }
    val fields = provider?.link?.fields.orEmpty()
    val oauth = provider?.link?.flow == "oauth"
    val complete = provider != null && fields.all { !it.required || values[it.name].orEmpty().isNotBlank() }

    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_link),
        error = failure,
        content = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MochiDropdownField(
                    value = networkLabel(type),
                    expanded = picking,
                    onExpandedChange = { picking = it },
                    label = stringResource(R.string.networks_network),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (option in providers) {
                        MochiDropdownMenuItem(
                            text = { Text(networkLabel(option.type)) },
                            onClick = {
                                picking = false
                                type = option.type
                                failure = null
                            },
                            selected = option.type == type,
                        )
                    }
                }
                for (field in fields) {
                    // Credentials are masked and kept off the keyboard's learning.
                    val secret = field.type == "password"
                    MochiTextField(
                        value = values[field.name].orEmpty(),
                        onValueChange = { values[field.name] = it; failure = null },
                        label = { Text(field.label.ifEmpty { field.name }) },
                        placeholder = if (field.placeholder.isNotEmpty()) {
                            { Text(field.placeholder) }
                        } else {
                            null
                        },
                        singleLine = true,
                        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri,
                            autoCorrectEnabled = false,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmText = stringResource(if (oauth) MochiR.string.common_continue else R.string.networks_link_action),
        onConfirm = {
            val filled = fields.mapNotNull { field ->
                values[field.name]?.trim()?.takeIf { it.isNotEmpty() }?.let { field.name to it }
            }.toMap()
            failure = null
            onLink(type, filled, oauth) { failure = it }
        },
        confirmEnabled = complete && !busy,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}

/**
 * A name under a handle, by its suffix: alice_news under alice. A refusal,
 * handed back to [onAdd]'s last argument, is said on the name's field.
 */
@Composable
internal fun AddNameDialog(
    parent: Handle,
    busy: Boolean,
    check: suspend (String, String) -> Result<Availability>,
    onAdd: (String, onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var suffix by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    val name = if (suffix.isNotEmpty()) "${parent.name}_$suffix" else ""
    val (result, checking) = rememberAvailability(name, parent.domain, check)
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_add_name_title, parent.name),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MochiTextField(
                    value = suffix,
                    onValueChange = { typed ->
                        suffix = typed.trim().lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
                        failure = null
                    },
                    label = { Text(stringResource(R.string.networks_name)) },
                    prefix = { Text("${parent.name}_") },
                    isError = failure != null,
                    supportingText = failure?.let { { Text(it) } },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(modifier = Modifier.heightIn(min = 20.dp)) {
                    AvailabilityNote(result = result, checking = checking && suffix.isNotEmpty())
                }
            }
        },
        confirmText = stringResource(MochiR.string.common_add),
        onConfirm = {
            failure = null
            onAdd(name) { failure = it }
        },
        confirmEnabled = result.free() && !checking && !busy,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}

/**
 * Moving a restored Bluesky or fediverse account here, from [initial], the
 * handle it would take, onto one of the user's handles [offered] gives for
 * the domain, at once, or a free one, reserved for it once confirmed. The
 * domain is [fixed] where the server names one, shown and not chosen, else
 * the one of [domains] the user chooses. A refusal, handed back to [onMove]'s
 * last argument, is said under the form: it may be the domain's, not the name's.
 */
@Composable
internal fun HandleDialog(
    initial: String,
    fixed: String,
    domains: List<String>,
    offered: (String) -> List<Handle>,
    busy: Boolean,
    check: suspend (String, String) -> Result<Availability>,
    onMove: (name: String, domain: String, onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    var confirming by remember { mutableStateOf(false) }
    var picked by remember(domains) { mutableStateOf(domains.firstOrNull().orEmpty()) }
    var picking by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    fun move(handle: String, onto: String) {
        failure = null
        onMove(handle, onto) { failure = it }
    }
    // A refused move may name a domain where the dialog opened on none: the
    // one named wins over the one picked.
    val domain = fixed.ifEmpty { if (picked in domains) picked else domains.firstOrNull().orEmpty() }
    val choosing = fixed.isEmpty() && domains.size > 1
    val own = offered(domain)
    val typed = normaliseHandle(name)
    val mine = own.any { it.name == typed }
    // One of their own needs no check: it is taken, by them.
    val (result, checking) = rememberAvailability(if (mine) "" else typed, domain, check)
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_move_here),
        error = failure,
        content = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MochiTextField(
                    value = name,
                    onValueChange = { name = it.trim().lowercase(); failure = null },
                    label = { Text(stringResource(R.string.networks_handle)) },
                    // Where the account moves onto, where there is no choice.
                    suffix = if (domain.isNotEmpty() && !choosing) {
                        { Text("@$domain") }
                    } else {
                        null
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (choosing) {
                    MochiDropdownField(
                        value = domain,
                        expanded = picking,
                        onExpandedChange = { picking = it },
                        label = stringResource(R.string.networks_domain),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        for (option in domains) {
                            MochiDropdownMenuItem(
                                text = { Text(option) },
                                onClick = {
                                    picking = false
                                    picked = option
                                    failure = null
                                },
                                selected = option == domain,
                            )
                        }
                    }
                }
                if (own.isNotEmpty()) {
                    FilterChipRow(
                        options = own.map { it.name to it.name },
                        isSelected = { it == typed },
                        onSelect = { name = it; failure = null },
                    )
                }
                Column(modifier = Modifier.heightIn(min = 20.dp)) {
                    if (mine) {
                        AvailabilityNote(result = Result.success(Availability(available = true)), checking = false)
                    } else {
                        AvailabilityNote(result = result, checking = checking && typed.isNotEmpty())
                    }
                }
            }
        },
        confirmText = stringResource(R.string.networks_move_here),
        onConfirm = { if (mine) move(typed, domain) else confirming = true },
        confirmEnabled = domain.isNotEmpty() && (mine || (result.free() && !checking)),
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )

    if (confirming) {
        ReserveDialog(
            name = typed,
            domain = domain,
            onReserve = {
                confirming = false
                move(typed, domain)
            },
            onDismiss = { confirming = false },
        )
    }
}

/** The name an account's profile shows; a refusal is said on its field. */
@Composable
internal fun ProfileDialog(
    account: NetworkAccount,
    busy: Boolean,
    onSave: (String, onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var label by remember { mutableStateOf(account.label.ifEmpty { account.name }) }
    var failure by remember { mutableStateOf<String?>(null) }
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_profile),
        content = {
            MochiTextField(
                value = label,
                onValueChange = { label = it; failure = null },
                label = { Text(stringResource(R.string.networks_name)) },
                isError = failure != null,
                supportingText = failure?.let { { Text(it) } },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmText = stringResource(MochiR.string.common_save),
        onConfirm = {
            failure = null
            onSave(label) { failure = it }
        },
        confirmEnabled = !busy && label.trim() != account.label,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}

/**
 * A list kept whole on the server, each entry removed or added in place: a
 * hosted fediverse account's aliases, or the labellers a hosted Bluesky
 * account reads. [onSave] hears back null once saved, or why not: an entry
 * refused as it is added is said on the field it was typed in, a refused
 * removal under the list.
 */
@Composable
internal fun ListDialog(
    title: String,
    initial: List<String>,
    field: String,
    placeholder: String,
    busy: Boolean,
    onSave: (List<String>, (String?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val entries = remember { mutableStateListOf<String>().apply { addAll(initial) } }
    var entry by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    var refused by remember { mutableStateOf<String?>(null) }
    fun save(next: List<String>, adding: Boolean) {
        failure = null
        refused = null
        onSave(next) { reason ->
            when {
                reason == null -> {
                    entries.clear()
                    entries.addAll(next)
                    entry = ""
                }
                adding -> refused = reason
                else -> failure = reason
            }
        }
    }
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = title,
        error = failure,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (item in entries) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        MochiIconButton(onClick = { save(entries.filter { it != item }, adding = false) }, enabled = !busy) {
                            Icon(
                                Icons.Outlined.Delete,
                                contentDescription = stringResource(R.string.networks_remove_entry, item),
                            )
                        }
                    }
                }
                MochiTextField(
                    value = entry,
                    onValueChange = { entry = it; refused = null },
                    label = { Text(field) },
                    placeholder = { Text(placeholder) },
                    isError = refused != null,
                    supportingText = refused?.let { { Text(it) } },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = {
                        if (entry.isNotBlank() && !busy) save(entries + entry.trim(), adding = true)
                    }),
                    modifier = Modifier.fillMaxWidth(),
                )
                MochiOutlinedButton(
                    onClick = { save(entries + entry.trim(), adding = true) },
                    enabled = entry.isNotBlank() && !busy,
                ) {
                    if (busy) ButtonProgress() else Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                    Text(stringResource(MochiR.string.common_add))
                }
            }
        },
        dismissText = stringResource(MochiR.string.common_close),
        dismissEnabled = !busy,
    )
}

/**
 * Where posts made from other apps signed in to an account land: one of the
 * user's public feeds, a new one named after the account, or none. A refusal
 * is said under the choice.
 */
@Composable
internal fun HomeDialog(
    account: NetworkAccount,
    feeds: List<NetworkFeed>,
    busy: Boolean,
    onSave: (String, onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val choices = feeds.filter { it.privacy == "public" }.sortedWith(compareBy(NaturalCompare) { it.name })
    var choice by remember { mutableStateOf(if (choices.any { it.id == account.home }) account.home else "") }
    var picking by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val none = stringResource(R.string.networks_home_none)
    val fresh = stringResource(R.string.networks_home_new)
    val shown = when (choice) {
        "" -> none
        NetworksViewModel.HOME_NEW -> fresh
        else -> choices.firstOrNull { it.id == choice }?.name.orEmpty()
    }
    fun choose(next: String) {
        picking = false
        choice = next
        failure = null
    }
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_home),
        error = failure,
        content = {
            MochiDropdownField(
                value = shown,
                expanded = picking,
                onExpandedChange = { picking = it },
                label = stringResource(R.string.networks_home),
                modifier = Modifier.fillMaxWidth(),
            ) {
                MochiDropdownMenuItem(
                    text = { Text(none) },
                    onClick = { choose("") },
                    selected = choice == "",
                )
                for (feed in choices) {
                    MochiDropdownMenuItem(
                        text = { Text(feed.name) },
                        onClick = { choose(feed.id) },
                        selected = choice == feed.id,
                    )
                }
                MochiDropdownMenuItem(
                    text = { Text(fresh) },
                    onClick = { choose(NetworksViewModel.HOME_NEW) },
                    selected = choice == NetworksViewModel.HOME_NEW,
                )
            }
        },
        confirmText = stringResource(MochiR.string.common_save),
        onConfirm = {
            failure = null
            onSave(choice) { failure = it }
        },
        confirmEnabled = !busy,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}

/**
 * Moving a hosted fediverse account to an account elsewhere, which must name
 * this one among its aliases first; the followers' servers are told to
 * follow it instead. A refusal is said on the address's field.
 */
@Composable
internal fun MoveDialog(
    account: NetworkAccount,
    busy: Boolean,
    onMove: (String, onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var address by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_move),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MochiTextField(
                    value = address,
                    onValueChange = { address = it; failure = null },
                    label = { Text(stringResource(R.string.networks_move_field)) },
                    placeholder = { Text("@name@server.example") },
                    isError = failure != null,
                    supportingText = failure?.let { { Text(it) } },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.networks_move_hint, account.identifier),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmText = stringResource(R.string.networks_move_action),
        onConfirm = {
            failure = null
            onMove(address) { failure = it }
        },
        confirmEnabled = address.isNotBlank() && !busy,
        confirmLoading = busy,
        destructive = true,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}

/** A value shown to be copied, read-only, with its copy button. */
@Composable
private fun CopyField(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        MochiTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        CopyButton(value = value, contentDescription = stringResource(MochiR.string.common_copy))
    }
}

/**
 * A secret shown once, as plain text rather than a field: it cannot be
 * selected and copied as an ordinary clip, so the copy button, which copies
 * it as a sensitive one, is the only way to take it.
 */
@Composable
private fun SecretField(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                value,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            CopyButton(value = value, contentDescription = stringResource(MochiR.string.common_copy), sensitive = true)
        }
    }
}

/**
 * How a dialog showing a secret closes: while the secret is on screen only
 * by its own button, since a tap beside it or Back would lose it for good.
 */
private fun secretProperties(shown: Boolean) =
    DialogProperties(dismissOnBackPress = !shown, dismissOnClickOutside = !shown)

/** A key's kind in the user's words, never the stored value. */
@Composable
internal fun keyKind(kind: String): String = stringResource(
    when (kind) {
        "signing" -> R.string.networks_key_signing
        "rotation" -> R.string.networks_key_rotation
        "recovery" -> R.string.networks_key_recovery
        // A key the identity directory may have taken, held until a later read
        // shows whether it did.
        "pending" -> R.string.networks_key_pending
        "unconfirmed" -> R.string.networks_key_unconfirmed
        else -> R.string.networks_key_other
    },
)

/**
 * A hosted account's keys: what it signs with, replaced here, and on Bluesky
 * the recovery key the user keeps - offered as soon as the account is made,
 * with the dialog opening on the question. What it shows is [state], held by
 * the view model, so the recovery key survives the screen being recreated.
 */
@Composable
internal fun KeysDialog(
    state: KeysDialogState,
    busy: Set<String>,
    onReplace: () -> Unit,
    onRecovery: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val format = LocalFormat.current
    val account = state.account
    val secret = state.secret
    var replacing by rememberSaveable(account.id) { mutableStateOf(false) }
    var recovering by rememberSaveable(account.id) { mutableStateOf(state.offer && secret.isEmpty()) }
    // The dialog's own changes; another account's leave it usable.
    val working = "keys" in busy || "recovery" in busy
    val shown = secret.isNotEmpty()

    MochiAlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = stringResource(R.string.networks_keys),
        properties = secretProperties(shown),
        // Why the last replacement or recovery key was not made.
        error = state.refusal,
        content = {
            // The recovery key can take the account away: kept out of
            // screenshots, screen recordings and Recents while it shows.
            if (shown) SecureWindow()
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val listed = state.keys
                val failure = state.failure
                when {
                    failure != null -> InlineErrorState(message = failure, onRetry = onRetry)
                    listed == null -> CircularProgressIndicator(Modifier.size(24.dp))
                    else -> for (key in listed) {
                        Column {
                            Text("${keyKind(key.kind)} · ${key.algorithm}", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                stringResource(R.string.account_created, format.formatTimestamp(key.created)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (shown) {
                    SecretField(stringResource(R.string.networks_recovery), secret)
                    Text(
                        stringResource(R.string.networks_recovery_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.unconfirmed) {
                        Text(
                            stringResource(R.string.networks_recovery_unconfirmed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (account.type == "bluesky") {
                    MochiOutlinedButton(onClick = { recovering = true }, enabled = !working) {
                        if ("recovery" in busy) ButtonProgress() else Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.networks_recovery))
                    }
                }
                MochiOutlinedButton(onClick = { replacing = true }, enabled = !working) {
                    if ("keys" in busy) ButtonProgress() else Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.networks_replace_keys))
                }
            }
        },
        dismissText = stringResource(MochiR.string.common_close),
        dismissEnabled = !working,
    )

    if (replacing) {
        MochiAlertDialog(
            onDismissRequest = { replacing = false },
            title = stringResource(R.string.networks_replace_title),
            text = stringResource(R.string.networks_replace_message),
            confirmText = stringResource(R.string.networks_replace),
            onConfirm = {
                replacing = false
                onReplace()
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
    if (recovering) {
        MochiAlertDialog(
            onDismissRequest = { recovering = false },
            title = stringResource(R.string.networks_recovery_title),
            text = stringResource(R.string.networks_recovery_message),
            confirmText = stringResource(R.string.networks_recovery_make),
            onConfirm = {
                recovering = false
                onRecovery()
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

/**
 * Signing in from another app: the server to give it, the account's address,
 * and a password minted for the device, shown once. A Bluesky app posts as
 * the account, and its posts land in the account's home feed, which an app
 * given a password is never asked for: a hosted Bluesky account with none
 * chooses one here, a public feed or a new one, as the consent page has an
 * app signing in there choose. [onMake] is given the device and the home
 * feed chosen (null when none is asked for). What it shows is [state], held
 * by the view model: the password survives the screen being recreated, and
 * the account carries the home feed the server last answered, so one the
 * first attempt saved is not asked for again on a retry.
 */
@Composable
internal fun PasswordDialog(
    state: PasswordDialogState,
    feeds: List<NetworkFeed>,
    busy: Boolean,
    onMake: (String, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val account = state.account
    val password = state.password
    var device by rememberSaveable(account.id) { mutableStateOf("") }
    val homeless = account.type == "bluesky" && account.hosted && account.home.isEmpty()
    val choices = feeds.filter { it.privacy == "public" }.sortedWith(compareBy(NaturalCompare) { it.name })
    var home by rememberSaveable(account.id) { mutableStateOf(choices.firstOrNull()?.id ?: NetworksViewModel.HOME_NEW) }
    var picking by remember { mutableStateOf(false) }
    val fresh = stringResource(R.string.networks_home_new)
    val shown = password.isNotEmpty()
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.networks_password_title),
        properties = secretProperties(shown),
        // Why the last password, or the home feed it first saves, was not made.
        error = state.refusal.takeIf { !shown },
        content = {
            // The password signs in as the account and never expires: kept
            // out of screenshots, screen recordings and Recents while it shows.
            if (shown) SecureWindow()
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CopyField(stringResource(R.string.networks_server), serverAddress(account))
                CopyField(stringResource(R.string.networks_address), account.identifier)
                if (shown) {
                    SecretField(stringResource(R.string.networks_password), password)
                    Text(
                        stringResource(R.string.networks_password_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    MochiTextField(
                        value = device,
                        onValueChange = { device = it },
                        label = { Text(stringResource(R.string.networks_device)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (homeless) {
                        MochiDropdownField(
                            value = if (home == NetworksViewModel.HOME_NEW) fresh else choices.firstOrNull { it.id == home }?.name.orEmpty(),
                            expanded = picking,
                            onExpandedChange = { picking = it },
                            label = stringResource(R.string.networks_home),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            for (feed in choices) {
                                MochiDropdownMenuItem(
                                    text = { Text(feed.name) },
                                    onClick = { picking = false; home = feed.id },
                                    selected = home == feed.id,
                                )
                            }
                            MochiDropdownMenuItem(
                                text = { Text(fresh) },
                                onClick = { picking = false; home = NetworksViewModel.HOME_NEW },
                                selected = home == NetworksViewModel.HOME_NEW,
                            )
                        }
                    }
                }
            }
        },
        confirmText = if (!shown) stringResource(R.string.networks_password_make) else null,
        onConfirm = { onMake(device, if (homeless) home else null) },
        confirmEnabled = device.isNotBlank() && !busy,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_close),
        dismissEnabled = !busy,
    )
}
