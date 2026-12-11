// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.userMessage
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTab
import org.mochios.android.ui.components.MochiTabRow
import org.mochios.android.ui.components.SubscriberSettings as SubscriberSettingsLayout
import org.mochios.projects.R
import org.mochios.projects.model.Project
import org.mochios.projects.ui.router.forgetProject
import org.mochios.android.R as MochiR

private enum class SettingsTab(val titleRes: Int, val icon: ImageVector) {
    General(R.string.projects_settings_tab_general, Icons.Outlined.Settings),
    Access(R.string.projects_settings_tab_access, Icons.Outlined.Shield),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectSettingsScreen(
    onBack: () -> Unit,
    onProjectDeleted: () -> Unit,
    viewModel: ProjectSettingsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    // A project the user has left or deleted is no longer the one Projects
    // opens on.
    val context = LocalContext.current
    val left = {
        forgetProject(context, viewModel.projectId, uiState.project)
        onProjectDeleted()
    }
    var selectedTabKey by rememberSaveable { mutableStateOf(SettingsTab.General.name) }
    val tabs = SettingsTab.entries
    val selectedTab = tabs.firstOrNull { tab -> tab.name == selectedTabKey } ?: SettingsTab.General
    val selectedIndex = tabs.indexOf(selectedTab).coerceAtLeast(0)
    // The whole tabbed editor edits the project, so it is owner/manage-only;
    // everyone else gets the read-only identity view with an unsubscribe action.
    val canManage = uiState.project?.owner?.local == true
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current

    // Confirm successful edits (field save, access change, revoke) via the
    // snackbar, mirroring the forum settings screen.
    LaunchedEffect(uiState.actionMessage) {
        uiState.actionMessage?.let { messageRes ->
            snackbarHostState.showSnackbar(resources.getString(messageRes))
            viewModel.clearActionMessage()
        }
    }

    // Surface transient errors (post-load) via the snackbar; a hard load failure
    // with no project yet still renders as centred text below.
    LaunchedEffect(uiState.error) {
        val err = uiState.error
        if (err != null && uiState.project != null) {
            snackbarHostState.showSnackbar(err.userMessage())
            viewModel.clearError()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.projects_settings_title)) },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(MochiR.string.common_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            val project = uiState.project
            val error = uiState.error
            when {
                project == null && error != null -> ErrorState(
                    error = error,
                    onRetry = { viewModel.retry() }
                )

                project == null -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }

                !canManage -> SubscriberSettings(
                    project = project,
                    onUnsubscribe = { viewModel.unsubscribe { left() } }
                )

                else -> {
                    MochiTabRow(
                        tabs = tabs.map { tab ->
                            MochiTab(stringResource(tab.titleRes), tab.icon)
                        },
                        selectedIndex = selectedIndex,
                        onSelect = { index -> selectedTabKey = tabs[index].name },
                    )

                    when (selectedTab) {
                        SettingsTab.General -> GeneralTab(
                            uiState = uiState,
                            viewModel = viewModel,
                            onProjectDeleted = left
                        )
                        SettingsTab.Access -> AccessTab(
                            uiState = uiState,
                            viewModel = viewModel
                        )
                    }
                }
            }
        }
    }
}
@Composable
private fun SubscriberSettings(
    project: Project,
    onUnsubscribe: () -> Unit
) {
    SubscriberSettingsLayout(
        unsubscribeTitle = stringResource(R.string.projects_settings_unsubscribe_section),
        unsubscribeLabel = stringResource(R.string.projects_settings_unsubscribe),
        confirmTitle = stringResource(R.string.projects_settings_unsubscribe_title),
        confirmMessage = stringResource(R.string.projects_settings_unsubscribe_message),
        onUnsubscribe = onUnsubscribe,
        identity = { ProjectIdentitySection(project = project) }
    )
}
