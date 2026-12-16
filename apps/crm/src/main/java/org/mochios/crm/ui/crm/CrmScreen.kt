// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.crm

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DragIndicator
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.launch
import org.mochios.android.R as MochiR
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.files.MIME_CSV
import org.mochios.android.files.MIME_ZIP
import org.mochios.android.files.rememberFileSaveLauncher
import org.mochios.android.files.shareExportFile
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.launcher.AddToHomeItem
import org.mochios.android.launcher.Shortcuts
import org.mochios.android.push.VisibleEntityEffect
import org.mochios.android.ui.components.DrawerActionRow
import org.mochios.android.ui.components.DrawerItem
import org.mochios.android.ui.components.DrawerPlaceholderScreen
import org.mochios.android.ui.components.DrawerTitle
import org.mochios.android.ui.components.EntityIconCircle
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.FilterChipRow
import org.mochios.android.ui.components.FilterSheet
import org.mochios.android.ui.components.HintBar
import org.mochios.android.ui.components.ForgetGone
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuDivider
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiFab
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiListDrawer
import org.mochios.android.ui.components.MochiSearchTopBar
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.NotFoundState
import org.mochios.android.ui.components.NotificationBell
import org.mochios.android.share.ShareSheet
import org.mochios.crm.R
import org.mochios.crm.model.Crm
import org.mochios.crm.model.CrmField
import org.mochios.crm.model.FieldOption
import org.mochios.crm.ui.`object`.ObjectDetailSheet
import org.mochios.crm.ui.board.BoardView
import org.mochios.crm.ui.crmlist.CrmListViewModel
import org.mochios.crm.ui.router.CRM_FEATURE
import org.mochios.crm.ui.router.crmMissing
import org.mochios.crm.ui.router.crmNames
import org.mochios.crm.ui.tree.TreeView

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CrmScreen(
    crmId: String,
    onSelectCrm: (String) -> Unit,
    onSelectAll: () -> Unit,
    onFindCrms: () -> Unit,
    onCreateCrm: () -> Unit,
    onSettings: (String) -> Unit,
    onDesign: (String) -> Unit,
    onAddColumn: (id: String, classId: String, fieldId: String) -> Unit,
    onCreateObject: (presetValues: Map<String, String>) -> Unit = {},
    onCopyObject: (String) -> Unit = {},
    onOpenNotifications: () -> Unit,
    initialObjectId: String? = null,
    listViewModel: CrmListViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val drawerState = rememberDrawerState(
        if (crmId.isEmpty()) DrawerValue.Open else DrawerValue.Closed
    )
    val drawerScope = rememberCoroutineScope()
    val listUiState by listViewModel.uiState.collectAsState()

    VisibleEntityEffect("crm", crmId, socketKey = crmId)

    // Every CRM: the All CRMs search filters its own list, not the drawer.
    val drawerItems = remember(listUiState.crm) {
        listUiState.crm.map { crm ->
            DrawerItem(
                id = crm.fingerprint.ifEmpty { crm.id },
                title = crm.name,
                icon = Icons.Outlined.FolderOpen,
            )
        }
    }
    val drawerAll = DrawerItem(
        id = LastViewedStore.ALL,
        title = stringResource(R.string.crm_all_crms),
        icon = Icons.Outlined.FolderOpen,
    )

    MochiListDrawer(
        drawerState = drawerState,
        header = { DrawerTitle(stringResource(R.string.crm_list_title)) },
        items = drawerItems,
        allItem = drawerAll,
        selectedId = crmId,
        onItemClick = { item ->
            drawerScope.launch { drawerState.close() }
            // Picking a CRM in the drawer, the one on screen too, makes it
            // the one the app opens on; opening one from a notification or a
            // link does not.
            LastViewedStore.set(context, CRM_FEATURE, item.id)
            when {
                item.id == LastViewedStore.ALL -> onSelectAll()
                item.id != crmId -> onSelectCrm(item.id)
            }
        },
        actions = {
            DrawerActionRow(
                title = stringResource(R.string.crm_list_find),
                icon = Icons.Outlined.Search,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onFindCrms()
                },
            )
            DrawerActionRow(
                title = stringResource(R.string.crm_list_create),
                icon = Icons.Outlined.Add,
                onClick = {
                    drawerScope.launch { drawerState.close() }
                    onCreateCrm()
                },
            )
        },
    ) {
        when {
            crmId == LastViewedStore.ALL -> {
                AllCrmsContent(
                    onOpenDrawer = { drawerScope.launch { drawerState.open() } },
                    // A CRM picked from the list is picked as from the drawer.
                    onCrmClick = { id ->
                        LastViewedStore.set(context, CRM_FEATURE, id)
                        onSelectCrm(id)
                    },
                    onOpenNotifications = onOpenNotifications,
                    viewModel = listViewModel,
                )
            }

            crmId.isEmpty() -> {
                DrawerPlaceholderScreen(
                    title = stringResource(R.string.crm_list_title),
                    message = stringResource(R.string.crm_list_empty),
                    onOpenDrawer = { drawerScope.launch { drawerState.open() } },
                )
            }

            else -> {
                CrmContent(
                    onOpenDrawer = { drawerScope.launch { drawerState.open() } },
                    onSettings = onSettings,
                    onDesign = onDesign,
                    onAddColumn = onAddColumn,
                    onCreateObject = onCreateObject,
                    onCopyObject = onCopyObject,
                    onOpenNotifications = onOpenNotifications,
                    initialObjectId = initialObjectId,
                    crms = listUiState.crm,
                    crmsLoaded = listUiState.loaded,
                    onAll = onSelectAll,
                )
            }
        }
    }

}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AllCrmsContent(
    onOpenDrawer: () -> Unit,
    onCrmClick: (String) -> Unit,
    onOpenNotifications: () -> Unit,
    viewModel: CrmListViewModel,
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    // An unsubscribe or a pull the server refused, over the list.
    LaunchedEffect(viewModel) {
        viewModel.actionFailed.collect { error ->
            Toast.makeText(context, error.userMessage(), Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        topBar = {
            if (uiState.showSearch) {
                MochiSearchTopBar(
                    query = uiState.searchQuery,
                    placeholder = stringResource(R.string.crm_list_search_placeholder),
                    onQueryChange = viewModel::updateSearchQuery,
                    onClose = { viewModel.toggleSearch() }
                )
            } else {
                TopAppBar(
                    title = { Text(stringResource(R.string.crm_all_crms)) },
                    navigationIcon = {
                        MochiIconButton(onClick = onOpenDrawer) {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = stringResource(R.string.crm_list_title)
                            )
                        }
                    },
                    actions = {
                        NotificationBell(onClick = onOpenNotifications)
                        MochiIconButton(onClick = { viewModel.toggleSearch() }) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = stringResource(R.string.crm_list_search)
                            )
                        }
                    }
                )
            }
        }
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                when {
                    uiState.isLoading && uiState.crm.isEmpty() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }

                    uiState.error != null && uiState.crm.isEmpty() -> {
                        ErrorState(
                            error = uiState.error!!,
                            onRetry = { viewModel.loadCrms() }
                        )
                    }

                    else -> {
                        val filteredCrm = viewModel.filteredCrm()
                        if (filteredCrm.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(top = 64.dp),
                                contentAlignment = Alignment.TopCenter
                            ) {
                                Text(
                                    text = if (uiState.searchQuery.isNotBlank()) {
                                        stringResource(R.string.crm_list_no_matching)
                                    } else {
                                        stringResource(R.string.crm_list_empty)
                                    },
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                items(filteredCrm, key = { crm -> crm.fingerprint.ifEmpty { crm.id } }) { crm ->
                                    CrmRow(
                                        crm = crm,
                                        onClick = {
                                            onCrmClick(crm.fingerprint.ifEmpty { crm.id })
                                        },
                                        onUnsubscribe = { viewModel.unsubscribe(crm.id) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Search field that takes over the whole top bar, as on the All CRMs list.
 */

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CrmRow(
    crm: Crm,
    onClick: () -> Unit,
    onUnsubscribe: () -> Unit
) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }
    var showUnsubscribeConfirm by remember { mutableStateOf(false) }
    val crmId = crm.fingerprint.ifEmpty { crm.id }
    val canUnsubscribe = crm.owner?.local != true
    val pinnable = remember(context) { Shortcuts.supported(context) }
    val unsubscribeTitle = stringResource(R.string.crm_settings_unsubscribe_title)
    val unsubscribeMessage = stringResource(R.string.crm_settings_unsubscribe_message)
    val unsubscribeLabel = stringResource(R.string.crm_settings_unsubscribe)
    val cancelLabel = stringResource(MochiR.string.common_cancel)
    val description = crm.description.takeIf { text -> text.isNotBlank() }

    MochiCard(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = { if (pinnable || canUnsubscribe) showMenu = true }),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EntityIconCircle(
                seed = crmId.ifEmpty { crm.id },
                icon = Icons.Default.Folder
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = crm.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (description != null) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (pinnable || canUnsubscribe) Box {
                MochiIconButton(onClick = { showMenu = true }) {
                    Icon(
                        Icons.Default.MoreHoriz,
                        contentDescription = stringResource(MochiR.string.common_more_options)
                    )
                }
                MochiDropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false }
                ) {
                    AddToHomeItem("crm", crmId, crm.name) { showMenu = false }
                    if (canUnsubscribe) {
                        MochiDropdownMenuItem(
                            text = { Text(unsubscribeLabel) },
                            onClick = {
                                showMenu = false
                                showUnsubscribeConfirm = true
                            },
                            leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                        )
                    }
                }
            }
        }
    }

    if (showUnsubscribeConfirm) {
        MochiAlertDialog(
            onDismissRequest = { showUnsubscribeConfirm = false },
            title = unsubscribeTitle,
            text = unsubscribeMessage,
            confirmText = unsubscribeLabel,
            onConfirm = {
                showUnsubscribeConfirm = false
                onUnsubscribe()
            },
            destructive = true,
            dismissText = cancelLabel,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CrmContent(
    onOpenDrawer: () -> Unit,
    onSettings: (String) -> Unit,
    onDesign: (String) -> Unit,
    onAddColumn: (id: String, classId: String, fieldId: String) -> Unit,
    onCreateObject: (presetValues: Map<String, String>) -> Unit,
    onCopyObject: (String) -> Unit,
    onOpenNotifications: () -> Unit,
    initialObjectId: String? = null,
    crms: List<Crm> = emptyList(),
    crmsLoaded: Boolean = false,
    onAll: () -> Unit = {},
    viewModel: CrmViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    var showOverflow by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var showFilters by remember { mutableStateOf(false) }
    // A column added or an object created on another screen is read again on
    // the way back: this screen's view model still holds what it had before.
    val owe = rememberReturnRefresh { viewModel.refreshOnReturn() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onScreenResumed()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        viewModel.onScreenPaused()
    }
    val create: (Map<String, String>) -> Unit = { values ->
        owe()
        onCreateObject(values)
    }

    LaunchedEffect(initialObjectId) {
        viewModel.openLinked(initialObjectId)
    }

    val context = LocalContext.current

    // A drag, delete or column edit the server refused: the card snaps back,
    // so say why.
    LaunchedEffect(viewModel) {
        viewModel.actionFailed.collect { error ->
            Toast.makeText(context, error.userMessage(), Toast.LENGTH_LONG).show()
        }
    }

    val exportSaved = stringResource(R.string.crm_export_saved)
    val exportFailed = stringResource(R.string.crm_export_failed)
    val exportMissing = pluralStringResource(
        R.plurals.crm_export_missing,
        uiState.exportMissing,
        LocalFormat.current.formatNumber(uiState.exportMissing),
    )
    val csvHeadings = listOf(
        stringResource(R.string.crm_export_csv_id),
        stringResource(R.string.crm_export_csv_class),
        stringResource(R.string.crm_export_csv_parent),
    )
    // The picker only reports where the file goes; the ViewModel writes it.
    // A launcher's type is fixed when it is remembered, so the two exports
    // need one each, chosen by what the pending export holds.
    val saveZip = rememberFileSaveLauncher(MIME_ZIP) { uri ->
        if (uri != null) viewModel.writeExportTo(uri) else viewModel.cancelExport()
    }
    val saveCsv = rememberFileSaveLauncher(MIME_CSV) { uri ->
        if (uri != null) viewModel.writeExportTo(uri) else viewModel.cancelExport()
    }
    LaunchedEffect(uiState.pendingExport) {
        uiState.pendingExport?.let { pending ->
            if (pending.mimeType == MIME_CSV) {
                saveCsv.launch(pending.suggestedName)
            } else {
                saveZip.launch(pending.suggestedName)
            }
        }
    }
    // A saved export goes straight to the share sheet. The file is already on
    // disk either way, so backing out of the sheet costs the user nothing.
    LaunchedEffect(uiState.savedExport, uiState.exportFailed) {
        val saved = uiState.savedExport
        if (saved != null) {
            if (uiState.exportMissing > 0) {
                Toast.makeText(context, exportMissing, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, exportSaved, Toast.LENGTH_SHORT).show()
            }
            shareExportFile(context, saved)
            viewModel.clearExportResult()
        } else if (uiState.exportFailed) {
            Toast.makeText(context, exportFailed, Toast.LENGTH_SHORT).show()
            viewModel.clearExportResult()
        }
    }

    val details = uiState.crmDetails
    // The CRM the app opens on, gone from the user's CRMs since: deleted, or
    // left on another device. It is forgotten, and one the router reopened
    // gives way to every CRM at once.
    ForgetGone(
        feature = CRM_FEATURE,
        id = viewModel.crmId,
        missing = crmMissing(
            viewModel.crmId,
            uiState.error is MochiError.NotFoundError && details == null,
            crms.takeIf { crmsLoaded },
        ),
        names = { crmNames(uiState.crmDetails?.crm) },
        onAll = onAll,
    )
    val activeView = viewModel.getActiveView()
    // "Re-order columns" names a gesture nothing on the board shows, so it puts
    // the instructions across the top of the board until closed.
    var reordering by rememberSaveable(activeView?.id) { mutableStateOf(false) }

    // The overflow icon carries a dot whenever the sheet holds something other
    // than the view's own defaults, so a filtered list still says so from the
    // bar. The search query is deliberately left out — it has its own visible
    // affordance in the top bar.
    val filtersActive = uiState.watchedOnly ||
        uiState.fieldFilters.isNotEmpty() ||
        viewModel.hasSortOverride()

    Scaffold(
        topBar = {
            if (showSearch) {
                MochiSearchTopBar(
                    query = uiState.searchQuery,
                    placeholder = stringResource(R.string.crm_search_objects_placeholder),
                    onQueryChange = viewModel::updateSearchQuery,
                    onClose = {
                        showSearch = false
                        viewModel.updateSearchQuery("")
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Text(
                            // Only claim to be loading while it is: on a failed
                            // load details stays null, and "Loading…" would sit
                            // there for good beside the error state's retry.
                            text = details?.crm?.name ?: stringResource(
                                if (uiState.error != null) R.string.crm_list_title
                                else R.string.crm_loading
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        MochiIconButton(onClick = onOpenDrawer) {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = stringResource(R.string.crm_list_title)
                            )
                        }
                    },
                    actions = {
                        NotificationBell(onClick = onOpenNotifications)
                        MochiIconButton(onClick = { showSearch = true }) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = stringResource(R.string.crm_search)
                            )
                        }
                        Box {
                            MochiIconButton(onClick = { showOverflow = true }) {
                                BadgedBox(
                                    badge = {
                                        // Says only that something in
                                        // the menu is on; the filter row inside
                                        // carries the same dot to say what.
                                        if (filtersActive) {
                                            Badge(modifier = Modifier.size(6.dp))
                                        }
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = stringResource(R.string.crm_more)
                                    )
                                }
                            }
                            MochiDropdownMenu(
                                expanded = showOverflow,
                                onDismissRequest = { showOverflow = false }
                            ) {
                                // Filter and sort used to be a fifth control
                                // in the bar. It opens a sheet either way, so it
                                // costs one tap more from in here and gives the
                                // bar back to the actions that act in place.
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.crm_filter)) },
                                    onClick = {
                                        showOverflow = false
                                        showFilters = true
                                    },
                                    leadingIcon = {
                                        // The same dot as the bar's, on the row
                                        // it belongs to. A check would read as
                                        // "chosen", which is what the views
                                        // below it mean by one.
                                        BadgedBox(
                                            badge = {
                                                if (filtersActive) {
                                                    Badge(modifier = Modifier.size(6.dp))
                                                }
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.FilterList,
                                                contentDescription = null
                                            )
                                        }
                                    },
                                )
                                MochiDropdownMenuDivider()
                                // Views the CRM defines, checked one at a time.
                                // Listed even when there is only one, so the menu
                                // always says which view is on screen and how it
                                // is drawn.
                                val views = details?.views.orEmpty()
                                if (views.isNotEmpty()) {
                                    views.forEach { view ->
                                        val isActive = view.id == activeView?.id
                                        MochiDropdownMenuItem(
                                            text = { Text(view.name) },
                                            onClick = {
                                                showOverflow = false
                                                viewModel.setActiveView(view.id)
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    if (view.viewtype == "board") {
                                                        Icons.Outlined.Dashboard
                                                    } else {
                                                        Icons.AutoMirrored.Outlined
                                                            .FormatListBulleted
                                                    },
                                                    contentDescription = null,
                                                )
                                            },
                                            selected = isActive,
                                        )
                                    }
                                    MochiDropdownMenuDivider()
                                }

                                // Add column — only meaningful on a board view that
                                // groups by a field (mirrors web's overflow "Add
                                // column"). Creates a new option on the grouping field.
                                if (activeView?.viewtype == "board" && activeView.columns.isNotBlank() &&
                                    viewModel.canDesign()
                                ) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.crm_board_add_column)) },
                                        onClick = {
                                            showOverflow = false
                                            val fieldId = activeView.columns
                                            val classId = viewModel.getBoardClass(activeView)
                                            if (classId != null) {
                                                owe()
                                                onAddColumn(viewModel.crmId, classId, fieldId)
                                            }
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.ViewColumn, contentDescription = null) },
                                    )
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.crm_board_reorder_columns)) },
                                        onClick = {
                                            showOverflow = false
                                            reordering = true
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.DragIndicator, contentDescription = null) },
                                    )
                                }
                                // Sharing a link is only offered on CRMs the user
                                // owns; it's hidden on subscribed ones.
                                if (details?.crm?.owner?.local == true) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(MochiR.string.share_title)) },
                                        onClick = {
                                            showOverflow = false
                                            viewModel.share()
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                                    )
                                }
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.crm_settings)) },
                                    onClick = {
                                        showOverflow = false
                                        onSettings(viewModel.crmId)
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                                )
                                // The design is for the owner and anyone they
                                // granted design access, whose changes the
                                // owner's server takes, as on the web.
                                if (viewModel.canDesign()) {
                                    MochiDropdownMenuItem(
                                        text = { Text(stringResource(R.string.crm_design)) },
                                        onClick = {
                                            showOverflow = false
                                            onDesign(viewModel.crmId)
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.Tune, contentDescription = null) },
                                    )
                                }
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.crm_export)) },
                                    onClick = {
                                        showOverflow = false
                                        viewModel.exportCrm()
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.FileDownload, contentDescription = null) },
                                )
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.crm_export_csv)) },
                                    onClick = {
                                        showOverflow = false
                                        viewModel.exportCsv(csvHeadings)
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.TableChart, contentDescription = null) },
                                )
                            }
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            // A board with columns offers a "+" per column that also sets the
            // column value, so the FAB stands down there.
            val boardHasColumns = activeView?.viewtype == "board" &&
                activeView.columns.isNotBlank()
            // A CRM with no class defined has nothing an object could be created
            // as, so the form would open with its Create permanently disabled
            // and no way to tell why. Hidden rather than dead.
            if (details != null && details.classes.isNotEmpty() && !boardHasColumns && viewModel.canCreate()) {
                MochiFab(onClick = { create(emptyMap()) }) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.crm_create_object))
                }
            }
        }
    ) { padding ->
        // No-op scrollable so pull-to-refresh also fires on the tabs/search
        // header, which is not scrollable on its own.
        val passThroughVerticalScroll = rememberScrollableState { 0f }
        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .scrollable(
                        state = passThroughVerticalScroll,
                        orientation = Orientation.Vertical
                    )
            ) {
                // Views moved to the overflow menu, which names the active one
                // and its type, so the row of tabs that used to sit here is gone.

                // Main content
                when {
                    uiState.isLoading && details == null -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }

                    uiState.error is MochiError.NotFoundError && details == null -> {
                        NotFoundState(
                            title = stringResource(R.string.crm_not_found),
                            onBack = onOpenDrawer,
                        )
                    }

                    uiState.error != null && details == null -> {
                        ErrorState(
                            error = uiState.error!!,
                            onRetry = { viewModel.loadCrm() }
                        )
                    }

                    details != null -> {
                        val filteredObjects = viewModel.getFilteredObjects()
                        val allObjects = uiState.objects
                        val shownPeople = remember(uiState.people, uiState.named) {
                            peopleShown(uiState.people, uiState.named)
                        }
                        when (activeView?.viewtype) {
                            "board" -> {
                                if (reordering) {
                                    HintBar(
                                        text = stringResource(R.string.crm_board_reorder_columns_hint),
                                        onClose = { reordering = false },
                                    )
                                }
                                BoardView(
                                    objects = allObjects,
                                    crmDetails = details,
                                    people = shownPeople,
                                    visibleIds = viewModel.getVisibleObjectIds(),
                                    view = activeView,
                                    viewModel = viewModel,
                                    onObjectClick = { viewModel.selectObject(it) },
                                    onStartCreate = { initialValues ->
                                        create(initialValues)
                                    }
                                )
                            }
                            else -> {
                                TreeView(
                                    objects = filteredObjects,
                                    crmDetails = details,
                                    people = shownPeople,
                                    allObjects = allObjects,
                                    view = activeView,
                                    viewModel = viewModel,
                                    onObjectClick = { viewModel.selectObject(it) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    ShareSheet(viewModel.shares)

    if (uiState.isExporting) {
        ExportProgressDialog()
    }

    // Object detail sheet
    if (uiState.selectedObjectId != null && details != null) {
        ObjectDetailSheet(
            crmId = viewModel.crmId,
            objectId = uiState.selectedObjectId!!,
            crmDetails = details,
            initialObject = uiState.objects.find { it.id == uiState.selectedObjectId },
            onDismiss = { viewModel.selectObject(null) },
            // deleteObject deletes, clears the selection when it matches, and
            // refreshes — so this must not pre-clear the selection it needs.
            onDeleteObject = { viewModel.deleteObject(uiState.selectedObjectId!!) },
            onNavigateToObject = { id -> viewModel.selectObject(id) },
            // The sheet gives way to the new-object form, filled from this
            // object; the return refreshes, as for any new object.
            onCopy = {
                val id = uiState.selectedObjectId!!
                viewModel.selectObject(null, refresh = false)
                owe()
                onCopyObject(id)
            },
        )
    }

    if (showFilters) {
        SortFilterSheet(
            fieldSortOptions = viewModel.getSortFieldOptions(),
            builtInSortOptions = builtInSortOptions(),
            activeSort = viewModel.getSelectedSortField(),
            activeDirection = viewModel.getActiveSortDirection(),
            filterFields = viewModel.getFilterableFields(),
            activeFieldFilters = uiState.fieldFilters,
            watchedOnly = uiState.watchedOnly,
            onSortChange = { field -> viewModel.setSortField(field) },
            onToggleDirection = { viewModel.toggleSortDirection() },
            onToggleFieldValue = { fieldId, optionId ->
                viewModel.toggleFieldFilter(fieldId, optionId)
            },
            onClearFieldFilter = { fieldId -> viewModel.clearFieldFilter(fieldId) },
            onToggleWatched = { viewModel.toggleWatchedOnly() },
            onClearAll = { viewModel.clearFilters() },
            onDismiss = { showFilters = false },
        )
    }
}

/** Sort keys the server understands regardless of the CRM's own fields. */
@Composable
private fun builtInSortOptions(): List<Pair<String, String>> = listOf(
    "rank" to stringResource(R.string.crm_sort_rank),
    "created" to stringResource(R.string.crm_sort_created),
    "updated" to stringResource(R.string.crm_sort_updated)
)

@Composable
private fun ExportProgressDialog() {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp
        ) {
            Row(
                modifier = Modifier.padding(24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.crm_exporting))
            }
        }
    }
}

/**
 * Sort and filter sheet for the object list. Changes apply live, so there is no
 * Apply button. [activeSort] null means no chip reads as selected.
 */
@Composable
private fun SortFilterSheet(
    fieldSortOptions: List<Pair<String, String>>,
    builtInSortOptions: List<Pair<String, String>>,
    activeSort: String?,
    activeDirection: String,
    filterFields: List<Pair<CrmField, List<FieldOption>>>,
    activeFieldFilters: Map<String, Set<String>>,
    watchedOnly: Boolean,
    onSortChange: (String) -> Unit,
    onToggleDirection: () -> Unit,
    onToggleFieldValue: (fieldId: String, optionId: String) -> Unit,
    onClearFieldFilter: (String) -> Unit,
    onToggleWatched: () -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    FilterSheet(
        title = stringResource(R.string.crm_sort_filter_title),
        onDismiss = onDismiss,
        headerAction = {
            MochiTextButton(onClick = onClearAll) {
                Text(stringResource(R.string.crm_filter_clear_all))
            }
        },
    ) {
        // Direction sits on the "Sort by" heading itself: it's a property of
        // the sort, and a labelled button there is a bigger, closer target
        // than a separate control below the chips.
        val descending = activeDirection == "desc"
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel(
                text = stringResource(R.string.crm_sort_field),
                modifier = Modifier.weight(1f),
            )
            MochiTextButton(onClick = onToggleDirection) {
                Icon(
                    imageVector = if (descending) {
                        Icons.Default.ArrowDownward
                    } else {
                        Icons.Default.ArrowUpward
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    stringResource(
                        if (descending) R.string.crm_sort_direction_desc
                        else R.string.crm_sort_direction_asc
                    )
                )
            }
        }
        // The CRM's own sortable fields keep their own row, above the sort
        // keys every CRM has — the split the old dropdown drew as a divider.
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (fieldSortOptions.isNotEmpty()) {
                FilterChipRow(
                    options = fieldSortOptions,
                    isSelected = { id -> id == activeSort },
                    onSelect = onSortChange,
                    verticalSpacing = 0.dp,
                )
            }
            FilterChipRow(
                options = builtInSortOptions,
                isSelected = { id -> id == activeSort },
                onSelect = onSortChange,
                verticalSpacing = 0.dp,
            )
        }

        filterFields.forEach { (field, options) ->
            val selected = activeFieldFilters[field.id].orEmpty()
            SectionLabel(field.name)
            FilterChipRow(
                options = listOf<Pair<String?, String>>(
                    null to stringResource(R.string.crm_filter_all),
                ) + options.map { option -> option.id to option.name },
                isSelected = { optionId ->
                    if (optionId == null) selected.isEmpty() else optionId in selected
                },
                onSelect = { optionId ->
                    if (optionId == null) {
                        onClearFieldFilter(field.id)
                    } else {
                        onToggleFieldValue(field.id, optionId)
                    }
                },
                verticalSpacing = 0.dp,
            )
        }

        SectionLabel(stringResource(R.string.crm_filter_other))
        FilterChip(
            selected = watchedOnly,
            onClick = onToggleWatched,
            label = { Text(stringResource(R.string.crm_watched)) },
            leadingIcon = if (watchedOnly) {
                {
                    Icon(
                        Icons.Default.Visibility,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            } else null,
        )
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * A refresh owed for something made on another screen, paid when this one
 * resumes: call what it returns before leaving, and [refresh] runs on the way
 * back, once.
 */
@Composable
internal fun rememberReturnRefresh(refresh: () -> Unit): () -> Unit {
    var pending by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (pending) {
            pending = false
            refresh()
        }
    }
    return { pending = true }
}
