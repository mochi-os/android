// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.domains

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Group
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.ui.components.DataChip
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.InlineErrorState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.util.fingerprint
import org.mochios.settings.R
import org.mochios.android.R as MochiR
import org.mochios.settings.api.Delegation
import org.mochios.settings.api.Domain
import org.mochios.settings.api.DomainDetailsData
import org.mochios.settings.api.Route
import org.mochios.settings.ui.login.StepUpHost

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DomainsScreen(
    onBack: () -> Unit,
    viewModel: DomainsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    var showAddDomain by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { snackbar.showSnackbar(it) }
    }
    // A failed read while domains are listed is shown over them rather than
    // replacing them: the full-screen arm below only fires when there is
    // nothing to show.
    LaunchedEffect(state.error) {
        val failure = state.error
        if (failure != null && state.domains.isNotEmpty()) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }

    StepUpHost(viewModel.stepUp)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.domain_title)) },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back),
                        )
                    }
                },
                actions = {
                    if (state.isAdmin) {
                        MochiIconButton(onClick = { showAddDomain = true }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.domain_add))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when {
                state.isLoading && state.domains.isEmpty() -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                state.error != null && state.domains.isEmpty() -> ErrorState(
                    error = state.error!!,
                    onRetry = { viewModel.refresh() },
                )
                state.domains.isEmpty() -> Text(
                    text = stringResource(
                        if (state.isAdmin) R.string.domain_empty_admin else R.string.domain_empty_user,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                )
                else -> LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.domains, key = { it.domain }) { domain ->
                        DomainCard(
                            domain = domain,
                            details = state.details[domain.domain],
                            isLoadingDetails = state.loadingDetails.contains(domain.domain),
                            detailsError = state.detailsErrors[domain.domain],
                            isVerifying = domain.domain in state.verifying,
                            isDelegating = domain.domain in state.delegating,
                            isAdmin = state.isAdmin,
                            apps = state.apps,
                            entities = state.entities,
                            userResults = state.userResults,
                            onExpand = { viewModel.loadDetails(domain.domain) },
                            onLoadRouteTargets = { viewModel.loadRouteTargets() },
                            onUserSearch = { viewModel.searchUsers(it) },
                            onClearUserResults = { viewModel.clearUserResults() },
                            onVerify = { viewModel.verifyDomain(domain.domain) },
                            onTls = { viewModel.setTls(domain.domain, it) },
                            onAutomatic = { viewModel.setAutomatic(domain.domain, it) },
                            onDelete = { viewModel.deleteDomain(domain.domain) },
                            onRouteCreate = { path, method, target, priority ->
                                viewModel.createRoute(domain.domain, path, method, target, priority)
                            },
                            onRouteUpdate = { path, method, target, priority, enabled ->
                                viewModel.updateRoute(domain.domain, path, method, target, priority, enabled)
                            },
                            onRouteDelete = { path -> viewModel.deleteRoute(domain.domain, path) },
                            onDelegationCreate = { path, owner, onDone ->
                                viewModel.createDelegation(domain.domain, path, owner, onDone)
                            },
                            onDelegationDelete = { path, owner ->
                                viewModel.deleteDelegation(domain.domain, path, owner)
                            },
                            routeTargetsError = state.routeTargetsError,
                            userSearchError = state.userSearchError,
                        )
                    }
                }
            }
        }
    }

    if (showAddDomain) {
        AddDomainDialog(
            onDismiss = { showAddDomain = false },
            onConfirm = { name ->
                viewModel.createDomain(name)
                showAddDomain = false
            },
        )
    }
}

@Composable
internal fun DomainCard(
    domain: Domain,
    details: DomainDetailsData?,
    isLoadingDetails: Boolean,
    detailsError: MochiError?,
    isVerifying: Boolean,
    isAdmin: Boolean,
    isDelegating: Boolean,
    apps: List<org.mochios.settings.api.RouteApp>,
    entities: List<org.mochios.settings.api.RouteEntity>,
    userResults: List<org.mochios.settings.api.UserSearchResult>,
    onExpand: () -> Unit,
    onLoadRouteTargets: () -> Unit,
    onUserSearch: (String) -> Unit,
    onClearUserResults: () -> Unit,
    onVerify: () -> Unit,
    onTls: (Boolean) -> Unit,
    onAutomatic: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onRouteCreate: (path: String, method: String, target: String, priority: Int) -> Unit,
    onRouteUpdate: (path: String, method: String, target: String, priority: Int, enabled: Boolean) -> Unit,
    onRouteDelete: (path: String) -> Unit,
    onDelegationCreate: (path: String, owner: String, onDone: (String?) -> Unit) -> Unit,
    onDelegationDelete: (path: String, owner: String) -> Unit,
    routeTargetsError: String? = null,
    userSearchError: String? = null,
) {
    // Saved, so the card stays open while the list is read again after an
    // action, and when it scrolls away and back.
    var expanded by rememberSaveable(domain.domain) { mutableStateOf(false) }
    // A card restored open, with the screen made again, reads what it shows.
    LaunchedEffect(Unit) {
        if (expanded && details == null) onExpand()
    }
    var showDeleteDomain by remember { mutableStateOf(false) }
    var confirmTls by remember { mutableStateOf(false) }
    var showAddRoute by remember { mutableStateOf(false) }
    var editRoute by remember { mutableStateOf<Route?>(null) }
    var showAddDelegation by remember { mutableStateOf(false) }

    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = domain.domain,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val statusRes = if (domain.verified == 1) R.string.domain_status_verified
                    else R.string.domain_status_pending
                    Text(
                        text = stringResource(statusRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (domain.verified == 1) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                MochiIconButton(onClick = {
                    if (!expanded) onExpand()
                    expanded = !expanded
                }) {
                    Icon(
                        if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = stringResource(
                            if (expanded) MochiR.string.common_collapse else MochiR.string.common_expand,
                        ),
                    )
                }
            }

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                if (details == null && detailsError != null && !isLoadingDetails) {
                    InlineErrorState(error = detailsError, onRetry = onExpand)
                } else if (details == null) {
                    Box(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }
                } else {
                    // DNS verification hint
                    if (domain.verified == 0 && domain.token.isNotBlank()) {
                        VerificationBlock(domain = domain, isVerifying = isVerifying, onVerify = onVerify)
                        Spacer(Modifier.height(12.dp))
                    }

                    if (isAdmin) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.domain_https),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            // Turning the automatic certificates off stops the
                            // domain answering over HTTPS unless a certificate
                            // was installed by hand, so only then is it asked.
                            Switch(
                                checked = domain.tls == 1,
                                onCheckedChange = { on -> if (!on && !domain.certificate) confirmTls = true else onTls(on) },
                            )
                        }
                        if (openable(domain, details)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.domain_handles),
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                MochiOutlinedButton(onClick = { onAutomatic(false) }) {
                                    Icon(Icons.Default.Group, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.domain_handles_open))
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))
                    }

                    // Routes section
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.route_section),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        MochiOutlinedButton(onClick = { onLoadRouteTargets(); showAddRoute = true }) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.route_add))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    if (details.routes.isEmpty()) {
                        Text(
                            stringResource(R.string.route_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        details.routes.forEach { route ->
                            RouteRow(
                                route = route,
                                onEdit = { onLoadRouteTargets(); editRoute = route },
                                onDelete = { onRouteDelete(route.path) },
                            )
                        }
                    }

                    // Delegations section (admin only)
                    if (isAdmin) {
                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.domain_delegations),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            MochiOutlinedButton(onClick = { showAddDelegation = true }) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.domain_delegation_add))
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        if (details.delegations.isEmpty()) {
                            Text(
                                stringResource(R.string.domain_delegations_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        } else {
                            details.delegations.forEach { delegation ->
                                DelegationRow(
                                    delegation = delegation,
                                    onDelete = { onDelegationDelete(delegation.path, delegation.owner) },
                                )
                            }
                        }

                        // Delete domain
                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))
                        MochiOutlinedButton(onClick = { showDeleteDomain = true }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.domain_delete))
                        }
                    }
                }
            }
        }
    }

    if (showDeleteDomain) {
        MochiAlertDialog(
            onDismissRequest = { showDeleteDomain = false },
            title = stringResource(R.string.domain_delete_title),
            text = stringResource(R.string.domain_delete_message, domain.domain),
            confirmText = stringResource(R.string.domain_delete),
            destructive = true,
            onConfirm = {
                showDeleteDomain = false
                onDelete()
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
    if (confirmTls) {
        MochiAlertDialog(
            onDismissRequest = { confirmTls = false },
            title = stringResource(R.string.domain_tls_off_title),
            text = stringResource(R.string.domain_tls_off_message, domain.domain),
            confirmText = stringResource(R.string.domain_tls_off),
            destructive = true,
            onConfirm = {
                confirmTls = false
                onTls(false)
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
    if (showAddRoute) {
        RouteDialog(
            initial = null,
            apps = apps,
            entities = entities,
            error = routeTargetsError,
            onDismiss = { showAddRoute = false },
            onConfirm = { path, method, target, priority, _ ->
                showAddRoute = false
                onRouteCreate(path, method, target, priority)
            },
        )
    }
    editRoute?.let { route ->
        RouteDialog(
            initial = route,
            apps = apps,
            entities = entities,
            error = routeTargetsError,
            onDismiss = { editRoute = null },
            onConfirm = { _, method, target, priority, enabled ->
                editRoute = null
                onRouteUpdate(route.path, method, target, priority, enabled)
            },
        )
    }
    if (showAddDelegation) {
        // Open until the delegation is made: a step-up backed out of or a
        // refusal keeps what was typed and the user picked, as the web does.
        DelegationDialog(
            userResults = userResults,
            searchError = userSearchError,
            busy = isDelegating,
            onSearch = onUserSearch,
            onDismiss = { onClearUserResults(); showAddDelegation = false },
            onConfirm = { path, owner, onFailed ->
                onDelegationCreate(path, owner) { reason ->
                    if (reason == null) {
                        onClearUserResults()
                        showAddDelegation = false
                    } else {
                        onFailed(reason)
                    }
                }
            },
        )
    }
}

/**
 * The TXT record the domain is verified by: its name and value, each copied
 * with a tap into the DNS provider's form, and the button that looks it up.
 */
@Composable
internal fun VerificationBlock(domain: Domain, isVerifying: Boolean, onVerify: () -> Unit) {
    MochiCard {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.domain_dns_hint),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
            DataChip(value = "_mochi-verify.${domain.domain}", wrap = true)
            DataChip(value = "mochi-verify=${domain.token}", wrap = true)
            MochiOutlinedButton(onClick = onVerify, enabled = !isVerifying) {
                if (isVerifying) {
                    CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                }
                Text(stringResource(R.string.domain_verify))
            }
        }
    }
}

@Composable
private fun RouteRow(route: Route, onEdit: () -> Unit, onDelete: () -> Unit) {
    var confirm by remember(route.path) { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = route.path.ifBlank { "/" },
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                text = routeSummary(route),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (route.priority != 0 || route.enabled == 0) {
                Text(
                    text = routeMeta(route),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // A delegate sees the administrator's routes on their domain, which
        // only the administrator may change.
        if (route.manageable) {
            MochiIconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.route_edit))
            }
            MochiIconButton(onClick = { confirm = true }) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = stringResource(R.string.route_delete),
                )
            }
        }
    }
    if (confirm) {
        MochiAlertDialog(
            onDismissRequest = { confirm = false },
            title = stringResource(R.string.route_delete_title),
            text = stringResource(R.string.route_delete_message, route.path.ifBlank { "/" }),
            confirmText = stringResource(R.string.route_delete),
            destructive = true,
            onConfirm = {
                confirm = false
                onDelete()
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

@Composable
private fun DelegationRow(delegation: Delegation, onDelete: () -> Unit) {
    var confirm by remember(delegation.id) { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = delegation.username,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = delegation.path.ifBlank { "/" },
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MochiIconButton(onClick = { confirm = true }) {
            Icon(
                Icons.Default.Delete,
                contentDescription = stringResource(R.string.domain_delegation_delete),
            )
        }
    }
    if (confirm) {
        MochiAlertDialog(
            onDismissRequest = { confirm = false },
            title = stringResource(R.string.domain_delegation_delete_title),
            text = stringResource(R.string.domain_delegation_delete_message, delegation.username),
            confirmText = stringResource(R.string.domain_delegation_delete),
            destructive = true,
            onConfirm = {
                confirm = false
                onDelete()
            },
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

@Composable
private fun AddDomainDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.domain_add_title),
        content = {
            MochiTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text(stringResource(R.string.domain_name)) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmText = stringResource(R.string.domain_add),
        onConfirm = { if (name.isNotBlank()) onConfirm(name.trim()) },
        confirmEnabled = name.isNotBlank(),
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

@Composable
internal fun RouteDialog(
    initial: Route?,
    apps: List<org.mochios.settings.api.RouteApp>,
    entities: List<org.mochios.settings.api.RouteEntity>,
    onDismiss: () -> Unit,
    onConfirm: (path: String, method: String, target: String, priority: Int, enabled: Boolean) -> Unit,
    error: String? = null,
) {
    var path by remember { mutableStateOf(initial?.path ?: "") }
    var method by remember { mutableStateOf(initial?.method ?: "app") }
    var target by remember { mutableStateOf(initial?.target ?: "") }
    var priority by remember { mutableStateOf((initial?.priority ?: 0).toString()) }
    var enabled by remember { mutableStateOf((initial?.enabled ?: 1) == 1) }
    val editing = initial != null

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(if (editing) R.string.route_edit_title else R.string.route_add_title),
        content = {
            Column {
                MochiTextField(
                    value = path,
                    onValueChange = { path = it },
                    singleLine = true,
                    enabled = !editing,
                    label = { Text(stringResource(R.string.route_path)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                MethodPicker(method, onChange = { method = it; target = "" })
                Spacer(Modifier.height(8.dp))
                // App and entity targets pick from the server-provided lists so
                // the user never types a raw id; redirect targets stay free-text
                // (an arbitrary URL). The route's own target is named as the
                // route row names it while it is still the one picked: the lists
                // load as the dialog opens, and an administrator's lists hold
                // none of another user's entities.
                val current = initial?.takeIf { it.method == method && it.target == target }?.let { routeTarget(it) }
                when (method) {
                    "app" -> TargetPicker(
                        label = stringResource(R.string.route_target_app),
                        selected = target,
                        selectedLabel = apps.firstOrNull { it.id == target }?.name ?: current,
                        options = apps.map { it.id to it.name },
                        onSelect = { target = it },
                    )
                    "entity" -> TargetPicker(
                        label = stringResource(R.string.route_target_entity),
                        selected = target,
                        selectedLabel = entities.firstOrNull { it.id == target }?.name ?: current,
                        options = entities.map { it.id to it.name },
                        onSelect = { target = it },
                    )
                    else -> MochiTextField(
                        value = target,
                        onValueChange = { target = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.route_target_url)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(8.dp))
                MochiTextField(
                    value = priority,
                    onValueChange = { priority = it.filter(Char::isDigit) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.route_priority)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (editing) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.route_enabled), modifier = Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                }
            }
        },
        confirmText = stringResource(if (editing) R.string.route_save else R.string.route_add),
        onConfirm = {
            onConfirm(path.trim(), method, target.trim(), priority.toIntOrNull() ?: 0, enabled)
        },
        confirmEnabled = target.isNotBlank(),
        dismissText = stringResource(MochiR.string.common_cancel),
        // The pickers' lists are read as the dialog opens.
        error = error,
    )
}

/**
 * Whether an administrator may open a domain to everyone's handles: one the
 * server set up because someone connected through it, which no route at /
 * (stored as "" in an older row) gives an owner.
 */
internal fun openable(domain: Domain, details: DomainDetailsData): Boolean =
    domain.automatic && details.routes.none { it.path.ifEmpty { "/" } == "/" }

/** A route method's label: the route list and the method picker name it alike. */
internal fun routeMethodLabel(method: String): Int = when (method) {
    "entity" -> R.string.route_method_entity
    "redirect" -> R.string.route_method_redirect
    else -> R.string.route_method_app
}

/** A route row's second line: how the path is served, then what serves it. */
@Composable
internal fun routeSummary(route: Route): String =
    stringResource(R.string.route_summary, stringResource(routeMethodLabel(route.method)), routeTarget(route))

/** An entity's id, as core writes one. */
private val ENTITY_ID = Regex("^\\w{49,51}$")

/**
 * What a route points at: the app's or entity's name, a redirect's address, or,
 * for a target the server has no name for, its fingerprint rather than its id.
 */
internal fun routeTarget(route: Route): String = when {
    !route.targetName.isNullOrBlank() -> route.targetName
    route.method != "redirect" && ENTITY_ID.matches(route.target) -> fingerprint(route.target)
    else -> route.target
}

/** A route's priority, written as the user writes numbers, and whether it is on. */
@Composable
internal fun routeMeta(route: Route): String = stringResource(
    R.string.route_meta,
    LocalFormat.current.formatNumber(route.priority),
    stringResource(if (route.enabled == 1) R.string.route_enabled else R.string.route_disabled),
)

/** A picker button names the field it sets and the value chosen for it. */
@Composable
internal fun pickerValue(label: String, value: String): String = stringResource(R.string.route_picker_value, label, value)

@Composable
private fun MethodPicker(value: String, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val labelRes = routeMethodLabel(value)
    Box {
        MochiOutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(pickerValue(stringResource(R.string.route_method), stringResource(labelRes)))
        }
        MochiDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.route_method_app)) },
                onClick = { onChange("app"); open = false },
                selected = value == "app",
            )
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.route_method_entity)) },
                onClick = { onChange("entity"); open = false },
                selected = value == "entity",
            )
            MochiDropdownMenuItem(
                text = { Text(stringResource(R.string.route_method_redirect)) },
                onClick = { onChange("redirect"); open = false },
                selected = value == "redirect",
            )
        }
    }
}

@Composable
private fun TargetPicker(
    label: String,
    selected: String,
    selectedLabel: String?,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        MochiOutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(pickerValue(label, selectedLabel ?: stringResource(R.string.route_target_select)))
        }
        MochiDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (options.isEmpty()) {
                MochiDropdownMenuItem(
                    text = { Text(stringResource(R.string.route_target_none)) },
                    onClick = { open = false },
                    enabled = false,
                )
            }
            options.forEach { (id, name) ->
                MochiDropdownMenuItem(
                    text = { Text(name) },
                    onClick = { onSelect(id); open = false },
                    selected = selected == id,
                )
            }
        }
    }
}

@Composable
private fun DelegationDialog(
    userResults: List<org.mochios.settings.api.UserSearchResult>,
    searchError: String?,
    busy: Boolean,
    onSearch: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (path: String, owner: String, onFailed: (String) -> Unit) -> Unit,
) {
    var path by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    // Why the server would not make the delegation, until the next try.
    var failure by remember { mutableStateOf<String?>(null) }
    // The picked user: null until a search result is tapped. Selecting clears the
    // dropdown; editing the query again re-opens the search.
    var selected by remember { mutableStateOf<org.mochios.settings.api.UserSearchResult?>(null) }

    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.domain_delegation_add_title),
        content = {
            Column {
                MochiTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        selected = null
                        failure = null
                        onSearch(it)
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.domain_delegation_user)) },
                    // A search that failed is said here, never read as there
                    // being no such user.
                    isError = searchError != null,
                    supportingText = searchError?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                // Show matches while the user is typing and hasn't picked one yet.
                if (selected == null && userResults.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    userResults.forEach { user ->
                        MochiTextButton(
                            onClick = {
                                selected = user
                                query = user.username
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = user.username,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                MochiTextField(
                    value = path,
                    onValueChange = { path = it; failure = null },
                    singleLine = true,
                    label = { Text(stringResource(R.string.domain_delegation_path)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        error = failure,
        confirmText = stringResource(R.string.domain_delegation_add),
        onConfirm = {
            val uid = selected?.uid ?: return@MochiAlertDialog
            failure = null
            onConfirm(path.trim(), uid) { failure = it }
        },
        confirmEnabled = selected != null,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}
