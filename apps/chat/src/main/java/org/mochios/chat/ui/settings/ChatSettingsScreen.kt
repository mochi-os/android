// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chat.ui.settings

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.outlined.PersonRemove
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.userMessage
import org.mochios.android.ui.components.CompactTextField
import org.mochios.android.ui.components.CopyButton
import org.mochios.android.ui.components.DataChip
import org.mochios.android.ui.components.EntityAvatar
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiButtonTone
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.Truncate
import org.mochios.chat.R
import org.mochios.chat.model.ChatMember
import org.mochios.chat.model.ChatStatus
import org.mochios.chat.model.chatLinked
import org.mochios.chat.model.ordered
import org.mochios.chat.model.outsider
import org.mochios.chat.model.personAvatarUrl
import org.mochios.chat.ui.encryption.EncryptionSection
import org.mochios.android.R as MochiR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatSettingsScreen(
    onBack: () -> Unit,
    onChatLeft: () -> Unit,
    onChatCreated: (String) -> Unit,
    viewModel: ChatSettingsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    var nameDraft by remember(uiState.chat.id) { mutableStateOf(uiState.chat.name) }
    var memberToRemove by remember { mutableStateOf<ChatMember?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showAddMember by remember { mutableStateOf(false) }
    var editingName by remember { mutableStateOf(false) }
    // Someone chosen to join a chat between two, which takes no third member:
    // they join a group of the three, under a name the user gives it.
    var joining by remember { mutableStateOf<String?>(null) }
    var groupName by remember { mutableStateOf("") }

    LaunchedEffect(uiState.chat.name) {
        if (nameDraft.isEmpty()) nameDraft = uiState.chat.name
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(uiState.notice) {
        val notice = uiState.notice ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(notice.userMessage())
        viewModel.clearNotice()
    }

    LaunchedEffect(uiState.leftOrDeleted) {
        if (uiState.leftOrDeleted) onChatLeft()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = uiState.chat.name.takeIf { it.isNotBlank() }
                            ?.let { name ->
                                stringResource(
                                    R.string.chat_settings_screen_title,
                                    name
                                )
                            }
                            ?: stringResource(R.string.chat_settings_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        when {
            uiState.isLoading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }

            uiState.error != null && uiState.chat.id.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                ) {
                    ErrorState(
                        error = uiState.error!!,
                        onRetry = viewModel::load,
                    )
                }
            }

            else -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    item {
                        Column {
                            SettingsSectionHeader(
                                title = stringResource(R.string.chat_settings_general),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            SettingsFieldRow(label = stringResource(R.string.chat_settings_rename_label)) {
                                if (editingName) {
                                    CompactTextField(
                                        value = nameDraft,
                                        onValueChange = { draft -> nameDraft = draft },
                                        modifier = Modifier.weight(1f),
                                    )
                                    MochiIconButton(
                                        onClick = {
                                            // A refused name stays in the editor.
                                            if (nameDraft.isNotBlank() && nameDraft != uiState.chat.name) {
                                                viewModel.rename(nameDraft) { editingName = false }
                                            } else {
                                                editingName = false
                                            }
                                        },
                                        enabled = nameDraft.isNotBlank() && !uiState.isSaving,
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Check,
                                            contentDescription = stringResource(R.string.chat_settings_save),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    MochiIconButton(
                                        onClick = {
                                            nameDraft = uiState.chat.name
                                            editingName = false
                                        },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = stringResource(MochiR.string.common_cancel),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                } else {
                                    Text(
                                        text = uiState.chat.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (uiState.chat.status == ChatStatus.ACTIVE) {
                                        MochiIconButton(
                                            onClick = {
                                                nameDraft = uiState.chat.name
                                                editingName = true
                                            },
                                            modifier = Modifier.size(36.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.Edit,
                                                contentDescription = stringResource(R.string.chat_settings_rename),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            SettingsFieldRow(label = stringResource(R.string.chat_settings_id)) {
                                DataChip(value = uiState.chat.id, truncate = Truncate.MIDDLE)
                                if (uiState.chat.id.isNotBlank()) {
                                    CopyButton(value = uiState.chat.id)
                                }
                            }
                        }
                    }

                    if (chatLinked(uiState.chat.network)) {
                        item {
                            EncryptionSection()
                        }
                    }

                    item {
                        // A conversation on another network keeps the people it
                        // began with, who have no Mochi avatar.
                        val remote = uiState.chat.account.isNotEmpty()
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SettingsSectionHeader(
                                title = stringResource(R.string.chat_settings_members),
                                action = if (uiState.chat.status == ChatStatus.ACTIVE && !remote) {
                                    {
                                        MochiOutlinedButton(onClick = {
                                            viewModel.loadFriends()
                                            showAddMember = true
                                        }) {
                                            Text(stringResource(R.string.chat_settings_add_member))
                                        }
                                    }
                                } else {
                                    null
                                },
                            )
                            if (uiState.chat.members.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.chat_members_empty),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    uiState.chat.members.ordered(uiState.identity).forEach { member ->
                                        MemberRow(
                                            member = member,
                                            isMe = member.id == uiState.identity,
                                            remote = remote && member.id != uiState.identity,
                                            canRemove = uiState.chat.status == ChatStatus.ACTIVE && !remote &&
                                                    member.id != uiState.identity,
                                            onRemove = { memberToRemove = member }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (uiState.chat.status != ChatStatus.ACTIVE) {
                        item {
                            MochiButton(
                                onClick = { showDeleteDialog = true },
                                tone = MochiButtonTone.Neutral,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.chat_settings_delete))
                            }
                        }
                    }
                }
            }
        }
    }

    val removeTitle = stringResource(R.string.chat_settings_remove_member_title)
    val removeMessageTemplate = stringResource(R.string.chat_settings_remove_member_message)
    val removeLabel = stringResource(R.string.chat_settings_remove_member)
    val cancelLabel = stringResource(MochiR.string.common_cancel)

    memberToRemove?.let { member ->
        MochiAlertDialog(
            onDismissRequest = { memberToRemove = null },
            title = removeTitle,
            text = removeMessageTemplate.format(member.name),
            confirmText = removeLabel,
            onConfirm = {
                viewModel.removeMember(member)
                memberToRemove = null
            },
            destructive = true,
            dismissText = cancelLabel,
        )
    }

    if (showDeleteDialog) {
        MochiAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = stringResource(R.string.chat_settings_delete_title),
            text = stringResource(R.string.chat_settings_delete_message),
            confirmText = stringResource(R.string.chat_settings_delete),
            onConfirm = {
                showDeleteDialog = false
                viewModel.deleteLocally()
            },
            destructive = true,
            dismissText = cancelLabel,
        )
    }

    if (showAddMember) {
        val existingMemberIds = uiState.chat.members.map { it.id }.toSet()
        val candidates = uiState.friends.filter { it.id !in existingMemberIds }
        AddMemberDialog(
            friends = candidates,
            hasFriends = uiState.friends.isNotEmpty(),
            isLoading = uiState.isLoadingFriends,
            members = existingMemberIds,
            // A refused member keeps the dialog, and an address typed into it.
            onConfirm = { friendId ->
                // One the other member has left takes them, or another, back.
                if (uiState.pair && uiState.chat.members.size >= 2) {
                    showAddMember = false
                    groupName = ""
                    joining = friendId
                } else {
                    viewModel.addMember(friendId) { showAddMember = false }
                }
            },
            onDismiss = { showAddMember = false },
        )
    }

    joining?.let { person ->
        MochiAlertDialog(
            onDismissRequest = { joining = null },
            title = stringResource(R.string.chat_new_start_group),
            content = {
                MochiTextField(
                    value = groupName,
                    onValueChange = { groupName = it },
                    label = { Text(stringResource(R.string.chat_new_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmText = stringResource(R.string.chat_new_start_group),
            confirmEnabled = groupName.isNotBlank() && !uiState.isSaving,
            confirmLoading = uiState.isSaving,
            onConfirm = {
                viewModel.startGroup(groupName.trim(), person) { id ->
                    joining = null
                    onChatCreated(id)
                }
            },
            dismissText = cancelLabel,
        )
    }
}

@Composable
private fun AddMemberDialog(
    friends: List<org.mochios.chat.model.Friend>,
    hasFriends: Boolean,
    isLoading: Boolean,
    members: Set<String>,
    onConfirm: (friendId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = if (query.isBlank()) friends
    else friends.filter { it.name.contains(query, ignoreCase = true) }
    // Someone on Matrix or XMPP, by their address, joins the group through
    // this member's server, which relays them.
    val address = outsider(query, members)

    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_settings_add_member),
        content = {
            Column {
                MochiTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.chat_settings_add_member_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (address != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onConfirm(address) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        EntityAvatar(name = address, src = null, seed = address, size = 24.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(address)
                    }
                } else if (isLoading && friends.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (filtered.isEmpty()) {
                    val message = when {
                        !hasFriends -> stringResource(R.string.chat_settings_add_member_no_friends)
                        friends.isEmpty() ->
                            stringResource(R.string.chat_settings_add_member_all_added)
                        else -> stringResource(R.string.chat_settings_add_member_no_match)
                    }
                    Text(
                        message,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(filtered, key = { it.id }) { f ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp)
                                    .clickable { onConfirm(f.id) },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                EntityAvatar(
                                    name = f.name,
                                    src = personAvatarUrl(f.id),
                                    seed = f.id,
                                    size = 24.dp,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(f.name)
                            }
                        }
                    }
                }
            }
        },
        dismissText = stringResource(MochiR.string.common_cancel),
    )
}

@Composable
private fun SettingsSectionHeader(
    title: String,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        if (action != null) {
            Spacer(modifier = Modifier.width(8.dp))
            action()
        }
    }
}

@Composable
private fun SettingsFieldRow(
    label: String,
    content: @Composable RowScope.() -> Unit,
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
private fun MemberRow(
    member: ChatMember,
    isMe: Boolean,
    remote: Boolean,
    canRemove: Boolean,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        EntityAvatar(
            name = member.name,
            src = if (remote) null else personAvatarUrl(member.id),
            seed = member.id,
            size = 32.dp,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = member.name, style = MaterialTheme.typography.bodyLarge)
            val detail = if (isMe) stringResource(R.string.chat_members_you) else roleLabel(member.role)
            if (detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (canRemove) {
            MochiIconButton(onClick = onRemove) {
                Icon(
                    Icons.Outlined.PersonRemove,
                    contentDescription = stringResource(R.string.chat_settings_remove_member),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** A member's role in a room on another network, in the user's words; none for anyone without one. */
@Composable
internal fun roleLabel(role: String): String? = when (role) {
    "owner" -> stringResource(R.string.chat_role_owner)
    "admin" -> stringResource(R.string.chat_role_admin)
    "moderator" -> stringResource(R.string.chat_role_moderator)
    "visitor" -> stringResource(R.string.chat_role_visitor)
    else -> null
}
