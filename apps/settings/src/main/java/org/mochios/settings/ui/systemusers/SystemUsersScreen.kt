// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.systemusers

import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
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
import org.mochios.settings.R
import org.mochios.android.R as MochiR
import org.mochios.settings.api.SystemUser
import org.mochios.settings.api.SystemUserSession
import org.mochios.settings.ui.login.StepUpHost

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemUsersScreen(
    onBack: () -> Unit,
    viewModel: SystemUsersViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    // A failed action, said once whether or not any users are listed.
    LaunchedEffect(Unit) {
        viewModel.messages.collect { snackbar.showSnackbar(it) }
    }
    // A failed read while users are listed is shown over them rather than
    // replacing them: the full-screen arm below only fires when there is
    // nothing to show, and nothing on it can reach a refresh to clear it.
    LaunchedEffect(state.error) {
        val failure = state.error
        if (failure != null && state.users.isNotEmpty()) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }

    val toastMessages = systemUsersToastMessages(state.sessionsRevokedCount)
    LaunchedEffect(state.toast, state.sessionsRevokedCount) {
        val key = state.toast ?: return@LaunchedEffect
        val msg = toastMessages[key]
        if (msg != null) snackbar.showSnackbar(msg)
        viewModel.clearToast()
    }

    var createOpen by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<SystemUser?>(null) }
    var deleteTarget by remember { mutableStateOf<SystemUser?>(null) }
    var sessionsTarget by remember { mutableStateOf<SystemUser?>(null) }
    var revokeAllConfirm by remember { mutableStateOf(false) }

    StepUpHost(viewModel.stepUp)
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(usersTitle(state.count))
                },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back),
                        )
                    }
                },
                actions = {
                    MochiIconButton(onClick = { createOpen = true }) {
                        Icon(
                            Icons.Default.PersonAdd,
                            contentDescription = stringResource(R.string.system_users_add_user),
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                MochiTextField(
                    value = state.search,
                    onValueChange = viewModel::setSearch,
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    placeholder = { Text(stringResource(R.string.system_users_search_placeholder)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )

                SortBar(
                    sort = state.sort,
                    order = state.order,
                    onSort = viewModel::toggleSort,
                )

                when {
                    state.isLoading && state.users.isEmpty() -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator() }

                    state.error != null && state.users.isEmpty() -> ErrorState(
                        error = state.error!!,
                        onRetry = viewModel::refresh,
                    )

                    state.users.isEmpty() -> EmptyUsers(searchActive = state.search.isNotBlank())

                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.users, key = { it.uid }) { user ->
                            UserCard(
                                user = user,
                                isSelf = user.username == state.currentUsername,
                                onEdit = { editTarget = user },
                                onDelete = { deleteTarget = user },
                                onToggleStatus = { viewModel.toggleStatus(user) {} },
                                onUnlock = if (state.unlockable) {
                                    { viewModel.unlock(user) }
                                } else {
                                    null
                                },
                                onSessions = {
                                    sessionsTarget = user
                                    viewModel.loadSessions(user.uid)
                                },
                            )
                        }
                        // The server pages a search and counts its matches, as it
                        // does the whole list.
                        if (state.count > state.limit) {
                            item("pager") {
                                PaginationBar(
                                    offset = state.offset,
                                    limit = state.limit,
                                    count = state.count,
                                    onLimit = viewModel::setLimit,
                                    onPrev = viewModel::previousPage,
                                    onNext = viewModel::nextPage,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (createOpen) {
        UserDialog(
            title = stringResource(R.string.system_users_create_title),
            confirmLabel = stringResource(R.string.system_users_create_title),
            initialUsername = "",
            initialRole = "user",
            requireEmail = true,
            saving = state.mutating,
            onDismiss = { createOpen = false },
            onConfirm = { username, role, refused ->
                viewModel.create(username, role) { reason ->
                    if (reason == null) createOpen = false else refused(reason)
                }
            },
        )
    }

    editTarget?.let { user ->
        UserDialog(
            title = stringResource(R.string.system_users_edit_title),
            confirmLabel = stringResource(R.string.system_users_save_changes),
            initialUsername = user.username,
            initialRole = user.role,
            requireEmail = true,
            saving = state.mutating,
            onDismiss = { editTarget = null },
            onConfirm = { username, role, refused ->
                viewModel.update(user.uid, username, role) { reason ->
                    if (reason == null) editTarget = null else refused(reason)
                }
            },
        )
    }

    deleteTarget?.let { user ->
        DeleteDialog(
            user = user,
            busy = state.mutating,
            onDelete = { refused ->
                viewModel.delete(user.uid) { reason ->
                    if (reason == null) deleteTarget = null else refused(reason)
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    sessionsTarget?.let { user ->
        SessionsDialog(
            user = user,
            sessions = state.sessions,
            loading = state.sessionsLoadingFor == user.uid,
            error = state.sessionsError,
            onRetry = { viewModel.loadSessions(user.uid) },
            mutating = state.mutating,
            onRevoke = { sid -> viewModel.revokeSession(user.uid, sid) },
            onRevokeAll = { revokeAllConfirm = true },
            onClose = {
                sessionsTarget = null
                viewModel.clearSessions()
            },
        )
    }

    if (revokeAllConfirm) {
        val user = sessionsTarget
        MochiAlertDialog(
            onDismissRequest = { revokeAllConfirm = false },
            title = stringResource(R.string.system_users_revoke_all_title),
            text = stringResource(R.string.system_users_revoke_all_message),
            confirmText = stringResource(R.string.system_users_revoke_all),
            onConfirm = {
                revokeAllConfirm = false
                if (user != null) viewModel.revokeSession(user.uid, null)
            },
            confirmEnabled = !state.mutating,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

@Composable
internal fun systemUsersToastMessages(revokedCount: Int): Map<SystemUsersToast, String> {
    val plural = pluralStringResource(
        R.plurals.system_users_sessions_revoked,
        revokedCount.coerceAtLeast(0),
        LocalFormat.current.formatNumber(revokedCount),
    )
    return mapOf(
        SystemUsersToast.USER_CREATED to stringResource(R.string.system_users_toast_created),
        SystemUsersToast.USER_UPDATED to stringResource(R.string.system_users_toast_updated),
        SystemUsersToast.USER_DELETED to stringResource(R.string.system_users_toast_deleted),
        SystemUsersToast.USER_SUSPENDED to stringResource(R.string.system_users_toast_suspended),
        SystemUsersToast.SUSPENSION_REMOVED to stringResource(R.string.system_users_toast_suspension_removed),
        SystemUsersToast.UNLOCKED to stringResource(R.string.system_users_toast_unlocked),
        SystemUsersToast.SESSION_REVOKED to stringResource(R.string.system_users_toast_session_revoked),
        SystemUsersToast.SESSIONS_REVOKED to plural,
    )
}

@Composable
private fun SortBar(
    sort: SystemUsersSort,
    order: SystemUsersOrder,
    onSort: (SystemUsersSort) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.system_users_sort_by),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SortChip(
            label = stringResource(R.string.system_users_col_user),
            active = sort == SystemUsersSort.USERNAME,
            ascending = order == SystemUsersOrder.ASC,
            onClick = { onSort(SystemUsersSort.USERNAME) },
        )
        SortChip(
            label = stringResource(R.string.system_users_col_status),
            active = sort == SystemUsersSort.STATUS,
            ascending = order == SystemUsersOrder.ASC,
            onClick = { onSort(SystemUsersSort.STATUS) },
        )
        SortChip(
            label = stringResource(R.string.system_users_col_last),
            active = sort == SystemUsersSort.LAST,
            ascending = order == SystemUsersOrder.ASC,
            onClick = { onSort(SystemUsersSort.LAST) },
        )
    }
}

@Composable
private fun SortChip(label: String, active: Boolean, ascending: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = active,
        onClick = onClick,
        label = { Text(label) },
        trailingIcon = if (active) {
            {
                Icon(
                    if (ascending) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else null,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UserCard(
    user: SystemUser,
    isSelf: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleStatus: () -> Unit,
    onSessions: () -> Unit,
    onUnlock: (() -> Unit)? = null,
) {
    val format = LocalFormat.current
    val isAdmin = user.role == "administrator"
    val isSuspended = user.status == "suspended"
    var menu by remember { mutableStateOf(false) }

    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    user.username,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 1,
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    AssistChip(
                        onClick = {},
                        enabled = false,
                        label = {
                            Text(
                                stringResource(
                                    if (isAdmin) R.string.system_users_role_administrator
                                    else R.string.system_users_role_user
                                ),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        colors = AssistChipDefaults.assistChipColors(),
                    )
                    if (isSuspended) {
                        AssistChip(
                            onClick = {},
                            enabled = false,
                            label = {
                                Text(
                                    stringResource(R.string.system_users_status_suspended),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            colors = AssistChipDefaults.assistChipColors(
                                disabledLabelColor = MaterialTheme.colorScheme.error,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                val lastLabel = if (user.last > 0) format.formatTimestamp(user.last)
                else stringResource(R.string.system_users_last_never)
                Text(
                    text = stringResource(R.string.system_users_last_login, lastLabel),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                MochiIconButton(onClick = { menu = true }) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.system_users_open_actions),
                    )
                }
                MochiDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.system_users_edit)) },
                        onClick = {
                            menu = false
                            onEdit()
                        },
                        leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                    )
                    MochiDropdownMenuItem(
                        text = { Text(stringResource(R.string.system_users_manage_sessions)) },
                        onClick = {
                            menu = false
                            onSessions()
                        },
                        leadingIcon = { Icon(Icons.Outlined.Key, contentDescription = null) },
                    )
                    if (onUnlock != null) {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.system_users_unlock)) },
                            onClick = {
                                menu = false
                                onUnlock()
                            },
                            leadingIcon = { Icon(Icons.Outlined.LockOpen, contentDescription = null) },
                        )
                    }
                    if (!isSelf) {
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(
                                        if (isSuspended) R.string.system_users_remove_suspension
                                        else R.string.system_users_suspend,
                                    )) },
                            onClick = {
                                menu = false
                                onToggleStatus()
                            },
                            leadingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                        )
                        MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.system_users_delete)) },
                            onClick = {
                                menu = false
                                onDelete()
                            },
                            leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                            destructive = true,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A user's address and role, to create or change. Open until the server has
 * the change: a refusal, handed back to [onConfirm]'s last argument, is said
 * under the form, since the server's words do not say which field it is
 * about (the address, the role, or neither).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UserDialog(
    title: String,
    confirmLabel: String,
    initialUsername: String,
    initialRole: String,
    requireEmail: Boolean,
    saving: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, String, onRefused: (String) -> Unit) -> Unit,
) {
    var username by remember { mutableStateOf(initialUsername) }
    var role by remember { mutableStateOf(initialRole) }
    var failure by remember { mutableStateOf<String?>(null) }
    val canSubmit = username.isNotBlank() && (!requireEmail || username.contains('@'))

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        error = failure,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MochiTextField(
                    value = username,
                    onValueChange = { username = it; failure = null },
                    label = { Text(stringResource(R.string.system_users_email_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                RoleDropdown(role = role, onChange = { role = it; failure = null })
            }
        },
        confirmText = confirmLabel,
        onConfirm = {
            failure = null
            onConfirm(username.trim(), role) { failure = it }
        },
        confirmEnabled = canSubmit && !saving,
        confirmLoading = saving,
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

/** Deleting a user once confirmed; a refusal is said in the dialog, which stays open. */
@Composable
internal fun DeleteDialog(
    user: SystemUser,
    busy: Boolean,
    onDelete: (onRefused: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var failure by remember(user.uid) { mutableStateOf<String?>(null) }
    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.system_users_delete_title),
        text = stringResource(R.string.system_users_delete_message, user.username),
        error = failure,
        confirmText = stringResource(R.string.system_users_delete),
        onConfirm = {
            failure = null
            onDelete { failure = it }
        },
        confirmEnabled = !busy,
        confirmLoading = busy,
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoleDropdown(role: String, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val labelAdmin = stringResource(R.string.system_users_role_administrator)
    val labelUser = stringResource(R.string.system_users_role_user)
    val current = if (role == "administrator") labelAdmin else labelUser
    Column {
        Text(
            stringResource(R.string.system_users_role_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            MochiTextField(
                value = current,
                onValueChange = {},
                readOnly = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )
            MochiDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                MochiDropdownMenuItem(
                    text = { Text(labelAdmin) },
                    onClick = {
                        expanded = false
                        onChange("administrator")
                    },
                    selected = role == "administrator",
                )
                MochiDropdownMenuItem(
                    text = { Text(labelUser) },
                    onClick = {
                        expanded = false
                        onChange("user")
                    },
                    selected = role == "user",
                )
            }
        }
    }
}

@Composable
private fun SessionsDialog(
    user: SystemUser,
    sessions: List<SystemUserSession>,
    loading: Boolean,
    error: MochiError?,
    onRetry: () -> Unit,
    mutating: Boolean,
    onRevoke: (String) -> Unit,
    onRevokeAll: () -> Unit,
    onClose: () -> Unit,
) {
    val format = LocalFormat.current
    MochiAlertDialog(
        onDismissRequest = onClose,
        title = stringResource(R.string.system_users_sessions_title, user.username),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    loading -> Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator() }

                    error != null -> InlineErrorState(error = error, onRetry = onRetry)

                    sessions.isEmpty() -> Text(
                        stringResource(R.string.system_users_sessions_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        sessions.forEach { session ->
                            HorizontalDivider()
                            SessionRow(
                                session = session,
                                onRevoke = { onRevoke(session.id) },
                                disabled = mutating,
                                accessedLabel = format.formatTimestamp(session.accessed),
                            )
                        }
                    }
                }
            }
        },
        // With no sessions to revoke there is nothing to confirm, so close takes
        // the confirm slot rather than leaving the dialog with a lone dismiss.
        confirmText = if (sessions.isNotEmpty()) stringResource(R.string.system_users_revoke_all)
            else stringResource(MochiR.string.common_close),
        onConfirm = if (sessions.isNotEmpty()) onRevokeAll else onClose,
        confirmEnabled = sessions.isEmpty() || !mutating,
        dismissText = if (sessions.isNotEmpty()) stringResource(MochiR.string.common_close) else null,
        onDismiss = onClose,
    )
}

@Composable
private fun SessionRow(
    session: SystemUserSession,
    accessedLabel: String,
    disabled: Boolean,
    onRevoke: () -> Unit,
) {
    val browser = when {
        session.agent.contains("Chrome") -> "Chrome"
        session.agent.contains("Firefox") -> "Firefox"
        session.agent.contains("Safari") -> "Safari"
        else -> stringResource(R.string.system_users_unknown_browser)
    }
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(browser, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = session.address.ifBlank { stringResource(R.string.system_users_unknown) },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.system_users_session_last_accessed, accessedLabel),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MochiTextButton(enabled = !disabled, onClick = onRevoke) {
            Text(stringResource(R.string.system_users_revoke))
        }
    }
}

/** A list's place and page size, with Previous and Next; status names the list's items. */
@Composable
internal fun PaginationBar(
    offset: Int,
    limit: Int,
    count: Int,
    onLimit: (Int) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    status: Int = R.plurals.system_users_pagination_status,
) {
    val from = offset + 1
    val to = minOf(offset + limit, count)
    val format = LocalFormat.current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            // The noun agrees with the total, the number it sits beside.
            text = pluralStringResource(
                status,
                count,
                format.formatNumber(from),
                format.formatNumber(to),
                format.formatNumber(count),
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PageSizeDropdown(limit = limit, onChange = onLimit)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MochiOutlinedButton(onClick = onPrev, enabled = offset > 0) {
                    Text(stringResource(R.string.system_users_previous))
                }
                MochiOutlinedButton(onClick = onNext, enabled = offset + limit < count) {
                    Text(stringResource(R.string.system_users_next))
                }
            }
        }
    }
}

/** The page title, with the number of users beside it once there are any. */
@Composable
internal fun usersTitle(count: Int): String {
    val title = stringResource(R.string.system_users_title)
    return if (count > 0) "$title (${LocalFormat.current.formatNumber(count)})" else title
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageSizeDropdown(limit: Int, onChange: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        MochiTextField(
            value = limit.toString(),
            onValueChange = {},
            readOnly = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .width(96.dp),
        )
        MochiDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            listOf(10, 25, 50, 100).forEach { size ->
                MochiDropdownMenuItem(
                    text = { Text(size.toString()) },
                    onClick = {
                        expanded = false
                        onChange(size)
                    },
                    selected = limit == size,
                )
            }
        }
    }
}

@Composable
private fun EmptyUsers(searchActive: Boolean) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(
                if (searchActive) R.string.system_users_empty_search
                else R.string.system_users_empty,
            ),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
