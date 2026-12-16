// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.display

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.R
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.ThemeInfo
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiBottomSheet
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiSheetHeader
import org.mochios.android.ui.components.MochiSheetPadding
import org.mochios.android.ui.theme.oklch
import org.mochios.settings.ui.preferences.PrefRow
import org.mochios.settings.ui.preferences.PrefSpec

private val DISPLAY_PREF_KEYS: List<String> = listOf(
    "appearance",
    "theme",
    "density",
    "radius",
    "card",
    "background",
    "font",
    "font_size",
)

/** Keys reset by the Display "Reset display" button. Mirrors the web feature. */
private val DISPLAY_RESET_KEYS: List<String> = DISPLAY_PREF_KEYS

@Composable
private fun displaySchemaTop(): List<PrefSpec> = listOf(
    PrefSpec(
        key = "appearance",
        label = stringResource(R.string.settings_appearance),
        options = listOf(
            "auto" to stringResource(R.string.settings_value_auto),
            "light" to stringResource(R.string.settings_appearance_light),
            "dark" to stringResource(R.string.settings_appearance_dark),
        ),
    ),
)

@Composable
private fun displaySchemaBottom(): List<PrefSpec> = listOf(
    PrefSpec(
        key = "density",
        label = stringResource(R.string.settings_density),
        options = listOf(
            "theme" to stringResource(R.string.settings_value_theme),
            "compact" to stringResource(R.string.settings_density_compact),
            "comfortable" to stringResource(R.string.settings_density_comfortable),
            "spacious" to stringResource(R.string.settings_density_spacious),
        ),
    ),
    PrefSpec(
        key = "radius",
        label = stringResource(R.string.settings_radius),
        options = listOf(
            "theme" to stringResource(R.string.settings_value_theme),
            "0rem" to stringResource(R.string.settings_radius_none),
            "0.375rem" to stringResource(R.string.settings_radius_small),
            "0.75rem" to stringResource(R.string.settings_radius_medium),
            "1.75rem" to stringResource(R.string.settings_radius_large),
        ),
    ),
    PrefSpec(
        key = "card",
        label = stringResource(R.string.settings_card),
        options = listOf(
            "theme" to stringResource(R.string.settings_card_theme),
            "flat" to stringResource(R.string.settings_card_flat),
            "raised" to stringResource(R.string.settings_card_raised),
        ),
    ),
    PrefSpec(
        key = "background",
        label = stringResource(R.string.settings_background),
        options = listOf(
            "theme" to stringResource(R.string.settings_background_theme),
            "off" to stringResource(R.string.settings_background_off),
        ),
    ),
    PrefSpec(
        key = "font",
        label = stringResource(R.string.settings_font),
        options = listOf(
            "theme" to stringResource(R.string.settings_value_theme),
            "system" to stringResource(R.string.settings_font_system),
            "serif" to stringResource(R.string.settings_font_serif),
            "dyslexia" to stringResource(R.string.settings_font_dyslexia),
        ),
    ),
    PrefSpec(
        key = "font_size",
        label = stringResource(R.string.settings_font_size),
        options = listOf(
            "theme" to stringResource(R.string.settings_value_theme),
            "small" to stringResource(R.string.settings_font_size_small),
            "normal" to stringResource(R.string.settings_font_size_normal),
            "large" to stringResource(R.string.settings_font_size_large),
            "extra-large" to stringResource(R.string.settings_font_size_extra_large),
        ),
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DisplayScreen(
    onBack: () -> Unit,
    viewModel: DisplayViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val topSchema = displaySchemaTop()
    val bottomSchema = displaySchemaBottom()
    val snackbar = remember { SnackbarHostState() }
    // A failed load, save or reset is shown over the settings, which stay put.
    LaunchedEffect(uiState.error) {
        val failure = uiState.error
        if (failure != null) {
            snackbar.showSnackbar(failure.userMessage())
            viewModel.clearError()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_display_title)) },
                navigationIcon = {
                    MochiIconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        if (uiState.isLoading) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        var showResetConfirm by remember { mutableStateOf(false) }
        var showThemeSheet by remember { mutableStateOf(false) }
        val currentTheme = uiState.values["theme"].orEmpty()

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(topSchema, key = { it.key }) { spec ->
                PrefRow(
                    spec = spec,
                    current = uiState.values[spec.key] ?: "",
                    onChange = { value -> viewModel.set(spec.key, value) },
                )
            }

            if (uiState.themes.isNotEmpty()) {
                item(key = "theme") {
                    ThemeRow(
                        themes = uiState.themes,
                        currentThemeId = currentTheme,
                        onClick = { showThemeSheet = true },
                    )
                }
            }

            items(bottomSchema, key = { it.key }) { spec ->
                PrefRow(
                    spec = spec,
                    current = uiState.values[spec.key] ?: "",
                    onChange = { value -> viewModel.set(spec.key, value) },
                )
            }

            item(key = "reset") {
                Spacer(Modifier.height(16.dp))
                MochiOutlinedButton(
                    onClick = { showResetConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_display_reset))
                }
            }
        }

        if (showResetConfirm) {
            // Why the reset was refused, said in the dialog, which stays open.
            var failure by remember { mutableStateOf<String?>(null) }
            MochiAlertDialog(
                onDismissRequest = { if (!uiState.isResetting) showResetConfirm = false },
                title = stringResource(R.string.settings_display_reset_confirm_title),
                text = stringResource(R.string.settings_display_reset_confirm_message),
                error = failure,
                confirmText = stringResource(R.string.settings_reset),
                onConfirm = {
                    failure = null
                    viewModel.reset(DISPLAY_RESET_KEYS) { reason ->
                        if (reason == null) showResetConfirm = false else failure = reason
                    }
                },
                confirmLoading = uiState.isResetting,
                dismissText = stringResource(R.string.common_cancel),
                dismissEnabled = !uiState.isResetting,
            )
        }

        if (showThemeSheet) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            MochiBottomSheet(
                onDismissRequest = { showThemeSheet = false },
                sheetState = sheetState,
            ) {
                MochiSheetHeader(
                    title = stringResource(R.string.settings_theme_title),
                )
                ThemePickerContent(
                    themes = uiState.themes,
                    currentThemeId = currentTheme,
                    onPick = { themeId ->
                        // Tapping the selected card clears the choice, so the
                        // server's default theme applies again. Only a theme
                        // the user chose shows as selected: the server sends ""
                        // for none. A clear is an unset, not a set of "", which
                        // the server refuses as not one of its themes.
                        when (themePick(themeId, currentTheme)) {
                            null -> viewModel.reset(listOf("theme"))
                            else -> viewModel.set("theme", themeId)
                        }
                        showThemeSheet = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ThemeRow(
    themes: List<ThemeInfo>,
    currentThemeId: String,
    onClick: () -> Unit,
) {
    val current = themes.firstOrNull { it.id == currentThemeId }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.settings_theme_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (current != null) {
                    ThemeSwatch(theme = current, size = 18.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(current.label, style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        stringResource(R.string.settings_theme_default),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ThemePickerContent(
    themes: List<ThemeInfo>,
    currentThemeId: String,
    onPick: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(MochiSheetPadding),
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp),
            contentPadding = PaddingValues(vertical = 4.dp, horizontal = 2.dp),
        ) {
            items(themes, key = { it.id }) { theme ->
                ThemeCard(
                    theme = theme,
                    selected = theme.id == currentThemeId,
                    onClick = { onPick(theme.id) },
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun ThemeCard(
    theme: ThemeInfo,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val borderColor =
        if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (selected) 2.dp else 1.dp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(borderWidth, borderColor, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ThemeSwatch(theme = theme, size = 24.dp)
            Spacer(Modifier.size(8.dp))
            ThemeSwatch(theme = theme, size = 16.dp, neutral = true)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = theme.label,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * Palette dot built with the same OKLCH conversion as [ColorSchemeGenerator];
 * `neutral` shows the background tint (`hue_bg`) instead of the accent.
 */
@Composable
private fun ThemeSwatch(
    theme: ThemeInfo,
    size: androidx.compose.ui.unit.Dp,
    neutral: Boolean = false,
) {
    // Lightness is fixed at the accent tone the light scheme uses, so a swatch
    // reads as the button colour the theme will actually paint.
    val color = if (neutral) {
        oklch(0.55f, theme.chroma * 0.06f, theme.hueBg)
    } else {
        oklch(0.55f, theme.chroma, theme.hue)
    }
    Box(
        modifier = Modifier
            .size(size)
            .background(color, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f), CircleShape),
    )
}

/** What tapping a theme card does: the theme to choose, or null to clear the
 *  choice when the card is the one already chosen. */
internal fun themePick(picked: String, chosen: String): String? =
    if (picked == chosen) null else picked
