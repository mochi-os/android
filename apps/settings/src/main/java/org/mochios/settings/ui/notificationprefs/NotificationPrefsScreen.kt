// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.notificationprefs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.notifications.NotificationCategory
import org.mochios.android.notifications.ordered
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiDropdownField
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTab
import org.mochios.android.ui.components.MochiTabRow
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.util.NaturalCompare
import org.mochios.settings.R
import org.mochios.android.R as MochiR
import org.mochios.settings.api.DestinationsAvailable
import org.mochios.settings.api.TestResult
import org.mochios.settings.api.NotifTopic

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationPrefsScreen(
    onBack: () -> Unit,
    onAddCategory: () -> Unit,
    onEditCategory: (String) -> Unit,
    savedSignal: Long = 0L,
    viewModel: NotificationPrefsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    // pluralStringResource is @Composable, so the result is held in state and
    // the sentence is built during composition rather than in the collector.
    var tested by remember { mutableStateOf<TestResult?>(null) }
    LaunchedEffect(Unit) {
        viewModel.testSent.collect { tested = it }
    }
    val testedMessage = tested?.let { result -> testMessage(result) }

    var deleting by remember { mutableStateOf<NotificationCategory?>(null) }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(testedMessage) {
        if (testedMessage != null) {
            snackbar.showSnackbar(testedMessage)
            tested = null
        }
    }

    LaunchedEffect(savedSignal) {
        if (savedSignal != 0L) {
            viewModel.refresh(quiet = true)
        }
    }

    // An error while content is on screen is shown over it rather than
    // replacing it: the full-screen arm below only fires when there is
    // nothing to show, and nothing on it can reach a refresh to clear it.
    LaunchedEffect(state.error) {
        val failure = state.error
        if (failure != null && (state.categories.isNotEmpty() || state.topics.isNotEmpty())) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.notifprefs_title)) },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back),
                        )
                    }
                },
                actions = {
                    if (state.tab == NotifTab.CATEGORIES) {
                        MochiIconButton(onClick = onAddCategory) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = stringResource(R.string.notifprefs_add_category),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                MochiTabRow(
                    tabs = listOf(
                        MochiTab(stringResource(R.string.notifprefs_tab_categories)),
                        MochiTab(stringResource(R.string.notifprefs_tab_topics)),
                    ),
                    selectedIndex = state.tab.ordinal,
                    onSelect = { index -> viewModel.setTab(NotifTab.entries[index]) },
                )
                // The spinner only while the tab has nothing to show: a list
                // read again after a change stays where the reader left it.
                val topicsError = state.topicsError
                when {
                    state.tab == NotifTab.CATEGORIES && state.isLoading && state.categories.isEmpty() -> Box(Modifier.fillMaxSize()) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                    state.error != null && state.categories.isEmpty() && state.topics.isEmpty() -> ErrorState(
                        error = state.error!!,
                        onRetry = {
                            viewModel.refresh()
                            if (state.tab == NotifTab.TOPICS) {
                                viewModel.loadTopics()
                            }
                        },
                    )
                    state.tab == NotifTab.TOPICS && !state.topicsLoaded && topicsError != null -> ErrorState(
                        error = topicsError,
                        onRetry = { viewModel.loadTopics() },
                    )
                    state.tab == NotifTab.TOPICS && !state.topicsLoaded -> Box(Modifier.fillMaxSize()) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                    state.tab == NotifTab.CATEGORIES -> CategoriesList(
                        categories = state.categories,
                        available = state.available,
                        onEdit = { category -> onEditCategory(category.id) },
                        onDelete = { category -> deleting = category },
                        onTest = { category -> viewModel.testCategory(category) },
                    )
                    else -> TopicsList(
                        topics = state.topics,
                        categories = state.categories,
                        onSetCategory = { topic, id -> viewModel.setTopicCategory(topic, id) },
                        onRemove = { viewModel.removeTopic(it) },
                    )
                }
            }
        }
    }

    deleting?.let { cat ->
        val others = state.categories.filter { it.id != cat.id }
        DeleteCategoryDialog(
            category = cat,
            others = others,
            busy = state.isDeletingCategory,
            onDismiss = { deleting = null },
            onConfirm = { reassignTo, refused ->
                viewModel.deleteCategory(cat.id, reassignTo) { reason -> if (reason == null) deleting = null else refused(reason) }
            },
        )
    }
}

@Composable
private fun CategoriesList(
    categories: List<NotificationCategory>,
    available: DestinationsAvailable,
    onEdit: (NotificationCategory) -> Unit,
    onDelete: (NotificationCategory) -> Unit,
    onTest: (NotificationCategory) -> Unit,
) {
    val visible = categories.filter { category -> category.id != "0" }.ordered()
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(visible, key = { category -> category.id }) { category ->
            CategoryCard(
                category = category,
                available = available,
                onEdit = { onEdit(category) },
                onDelete = { onDelete(category) },
                onTest = { onTest(category) },
            )
        }
    }
}

@Composable
internal fun CategoryCard(
    category: NotificationCategory,
    available: DestinationsAvailable,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val options = destinationOptions(available)
    val checkedKeys = category.destinations.map { row -> row.type to row.target }.toSet()
    val selected = options.filter { (row, _) -> (row.type to row.target) in checkedKeys }
    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = category.shown,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (category.default == 1) {
                        Spacer(Modifier.size(8.dp))
                        DefaultBadge()
                    }
                }
                MochiTextButton(onClick = onTest) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.notifprefs_test))
                }
                MochiIconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.notifprefs_edit))
                }
                MochiIconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.notifprefs_delete),
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (selected.isEmpty()) {
                            Modifier
                        } else {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { expanded = !expanded }
                        }
                    )
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selected.isEmpty()) {
                    Text(
                        text = stringResource(R.string.notifprefs_no_destinations),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    // The chosen destinations by name, as the web lists them;
                    // tapping expands them one to a line.
                    Text(
                        text = LocalFormat.current.formatList(
                            selected.map { (_, label) -> label }.sortedWith(NaturalCompare)
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (expanded) {
                            Icons.Default.ExpandLess
                        } else {
                            Icons.Default.ExpandMore
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded) {
                for ((_, label) in selected) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                    )
                }
            }
        }
    }
}

/** Marks the category new topics are filed under. */
@Composable
private fun DefaultBadge() {
    Text(
        text = stringResource(MochiR.string.settings_theme_default),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun TopicsList(
    topics: List<NotifTopic>,
    categories: List<NotificationCategory>,
    onSetCategory: (NotifTopic, String?) -> Unit,
    onRemove: (NotifTopic) -> Unit,
) {
    if (topics.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                stringResource(R.string.notifprefs_topics_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    val groups = topics.grouped()
    var isFirstGroup = true
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (group in groups) {
            val app = group.first().app
            val appName = app.name
            val leadsWithSpace = !isFirstGroup
            isFirstGroup = false
            if (appName.isNotBlank()) {
                item("app/${app.id}") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (leadsWithSpace) {
                            Spacer(Modifier.height(16.dp))
                        }
                        Text(
                            text = appName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
            items(group, key = { topic -> "${topic.app.id}/${topic.topic}/${topic.`object`}" }) { topic ->
                TopicRow(
                    topic = topic,
                    categories = categories,
                    onSetCategory = onSetCategory,
                    onRemove = onRemove,
                )
            }
        }
    }
}

/** What a test send reached. The noun agrees with the total, the number it sits beside. */
@Composable
internal fun testMessage(result: TestResult): String {
    val format = LocalFormat.current
    return when {
        result.total == 0 -> stringResource(R.string.notifprefs_test_none)
        result.sent < result.total -> pluralStringResource(
            R.plurals.notifprefs_test_partial,
            result.total,
            format.formatNumber(result.sent),
            format.formatNumber(result.total),
        )
        else -> pluralStringResource(R.plurals.notifprefs_test_sent, result.sent, format.formatNumber(result.sent))
    }
}

/**
 * Topics grouped by the app they come from, the apps in order of name and each
 * app's topics by what happened, then by which thing.
 */
internal fun List<NotifTopic>.grouped(): List<List<NotifTopic>> =
    groupBy { topic -> topic.app.id }
        .values
        .map { group ->
            group.sortedWith(
                compareBy<NotifTopic, String>(NaturalCompare) { topic -> topicLabel(topic) }
                    .thenBy(NaturalCompare) { topic -> topic.name },
            )
        }
        .sortedWith(compareBy(NaturalCompare) { group -> group.first().app.name })

/**
 * A raw label key (dotted, lowercase) reaches the topics table when an app
 * labels a topic before adding the key; the calling app's labels are not
 * reachable here, so such a label falls back to the humanised topic name.
 */
private val rawLabelKey = Regex("^[a-z0-9_]+(\\.[a-z0-9_]+)+$", RegexOption.IGNORE_CASE)

internal fun isRawLabelKey(label: String): Boolean = rawLabelKey.matches(label)

/** A topic key as words: "/" and "_" become spaces, the first letter capitalised. */
internal fun humanizeTopic(topic: String): String {
    val flat = topic.replace(Regex("[/_]"), " ").trim()
    if (flat.isEmpty()) return topic
    return flat.replaceFirstChar { first -> first.uppercase() }
}

/** What happened, falling back to the humanised topic key. */
internal fun topicLabel(topic: NotifTopic): String =
    if (topic.label.isNotBlank() && !isRawLabelKey(topic.label)) topic.label else humanizeTopic(topic.topic)

/** A topic reads as "what happened: which thing". */
@Composable
internal fun topicTitle(topic: NotifTopic): String {
    val label = topicLabel(topic)
    return if (topic.name.isNotBlank()) stringResource(R.string.notifprefs_topic_title, label, topic.name) else label
}

@Composable
private fun TopicRow(
    topic: NotifTopic,
    categories: List<NotificationCategory>,
    onSetCategory: (NotifTopic, String?) -> Unit,
    onRemove: (NotifTopic) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val current = categories.firstOrNull { category -> category.id == topic.category }
    val unassigned = stringResource(R.string.notifprefs_unassigned)
    MochiCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = topicTitle(topic),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                MochiIconButton(onClick = { onRemove(topic) }) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.notifprefs_remove))
                }
            }
            Spacer(Modifier.height(8.dp))
            MochiDropdownField(
                value = current?.shown ?: unassigned,
                expanded = menu,
                onExpandedChange = { open -> menu = open },
                modifier = Modifier.fillMaxWidth(),
            ) {
                MochiDropdownMenuItem(
                    text = { Text(unassigned) },
                    onClick = {
                        menu = false
                        onSetCategory(topic, null)
                    },
                    selected = topic.category.isNullOrEmpty(),
                )
                for (category in categories.ordered()) {
                    MochiDropdownMenuItem(
                        text = { Text(category.shown) },
                        onClick = {
                            menu = false
                            onSetCategory(topic, category.id)
                        },
                        selected = topic.category == category.id,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DeleteCategoryDialog(
    category: NotificationCategory,
    others: List<NotificationCategory>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, onRefused: (String) -> Unit) -> Unit,
) {
    val preferred = others.firstOrNull { it.default == 1 } ?: others.firstOrNull { it.id != "0" } ?: others.firstOrNull()
    var target by remember { mutableStateOf(preferred?.id ?: "0") }
    var menu by remember { mutableStateOf(false) }
    // Why the deletion was refused, said in the dialog, which stays open.
    var failure by remember { mutableStateOf<String?>(null) }
    MochiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.notifprefs_delete_title, category.shown),
        error = failure,
        content = {
            Column {
                Text(stringResource(R.string.notifprefs_reassign_label))
                Spacer(Modifier.height(8.dp))
                MochiDropdownField(
                    value = others.firstOrNull { other -> other.id == target }?.shown.orEmpty(),
                    expanded = menu,
                    onExpandedChange = { open -> menu = open },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (other in others.ordered()) {
                        MochiDropdownMenuItem(
                            text = { Text(other.shown) },
                            onClick = {
                                target = other.id
                                menu = false
                                failure = null
                            },
                            selected = other.id == target,
                        )
                    }
                }
            }
        },
        confirmText = stringResource(R.string.notifprefs_delete),
        onConfirm = {
            failure = null
            onConfirm(target) { failure = it }
        },
        confirmLoading = busy,
        destructive = true,
        dismissText = stringResource(MochiR.string.common_cancel),
        dismissEnabled = !busy,
    )
}
