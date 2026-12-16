// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.settings

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.delay
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.Section
import org.mochios.android.api.MochiError
import org.mochios.forums.R
import org.mochios.forums.model.ModerationSettings
import org.mochios.forums.ui.moderation.ModerationViewModel

/** How long typing must pause before the edit is saved. */
private const val SAVE_DEBOUNCE_MS = 700L

/**
 * Number boxes: wide enough for a four-digit seconds value, no more - the label
 * beside them needs the room.
 */
private val NUMBER_FIELD_WIDTH = 80.dp
private val NUMBER_FIELD_HEIGHT = 44.dp

/** The number boxes, to say which one has focus. */
private enum class NumberBox { DAYS, POSTS, COMMENTS, WINDOW }

/**
 * Moderation settings tab. Edits save themselves - toggles at once, typed
 * numbers after [SAVE_DEBOUNCE_MS], or as their box loses focus or the
 * keyboard's Done is pressed - and each save reports a string resource
 * through [onMessage]; the settings screen owns the snackbar.
 */
@Composable
fun ModerationTab(
    onMessage: (Int) -> Unit,
    onError: (MochiError) -> Unit,
    viewModel: ModerationViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()

    LaunchedEffect(Unit) { viewModel.loadSettings() }

    // A refused save has to be said out loud: the toggles show the edit until
    // the reload lands, so silence reads as "saved".
    LaunchedEffect(uiState.error) {
        uiState.error?.let { error ->
            onError(error)
            viewModel.clearError()
        }
    }

    LaunchedEffect(uiState.actionMessage) {
        uiState.actionMessage?.let { messageRes ->
            onMessage(messageRes)
            viewModel.clearActionMessage()
        }
    }

    var moderationPosts by remember { mutableStateOf(false) }
    var moderationComments by remember { mutableStateOf(false) }
    var moderationNew by remember { mutableStateOf(false) }
    var newUserDays by remember { mutableStateOf("") }
    var postLimit by remember { mutableStateOf("") }
    var commentLimit by remember { mutableStateOf("") }
    var limitWindow by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf<NumberBox?>(null) }
    // The edit last sent, so a pause and a focus loss do not both send it.
    var sent by remember { mutableStateOf<ModerationSettings?>(null) }
    var seeded by remember { mutableStateOf<Int?>(null) }

    val saved = uiState.settings
    // The controls follow what the forum holds - after a load, a save, or a
    // failed save, read again or not - but never the box being typed in:
    // rewriting it would put a value under the moderator's cursor mid-edit. By
    // revision: a failed save leaves settings equal to what was seeded, and
    // must still put the controls back.
    if (saved != null && uiState.revision != seeded) {
        seeded = uiState.revision
        sent = null
        moderationPosts = saved.moderationPosts
        moderationComments = saved.moderationComments
        moderationNew = saved.moderationNew
        if (focused != NumberBox.DAYS) newUserDays = saved.newUserDays.toString()
        if (focused != NumberBox.POSTS) postLimit = saved.postLimit.toString()
        if (focused != NumberBox.COMMENTS) commentLimit = saved.commentLimit.toString()
        if (focused != NumberBox.WINDOW) limitWindow = saved.limitWindow.toString()
    }
    val current by rememberUpdatedState(saved)

    if (saved == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    // The edits as they stand, or null while a number box holds no number: an
    // empty box is not a value, and saved as 0 it lifted the limit. Reads the
    // state vars directly, so a row that writes its var before calling this
    // sees its own new value.
    fun draft(): ModerationSettings? = ModerationSettings(
        moderationPosts = moderationPosts,
        moderationComments = moderationComments,
        moderationNew = moderationNew,
        newUserDays = newUserDays.toIntOrNull() ?: return null,
        postLimit = postLimit.toIntOrNull() ?: return null,
        commentLimit = commentLimit.toIntOrNull() ?: return null,
        limitWindow = limitWindow.toIntOrNull() ?: return null,
    )

    fun save(edited: ModerationSettings) {
        if (edited == current || edited == sent) return
        sent = edited
        viewModel.saveSettings(edited)
    }

    // A switch saves at once, with the numbers as saved while a box is empty.
    fun switched() = draft() ?: saved.copy(
        moderationPosts = moderationPosts,
        moderationComments = moderationComments,
        moderationNew = moderationNew,
    )

    // A box losing focus saves what it holds, as does the keyboard's Done,
    // which takes the focus away.
    fun leave(box: NumberBox, hasFocus: Boolean) {
        if (hasFocus) {
            focused = box
            return
        }
        if (focused == box) focused = null
        draft()?.let(::save)
    }

    // Typing saves once the user pauses; a per-keystroke POST would be a
    // request per digit. Toggles save on the spot instead (see below), so this
    // is keyed on the numeric fields only.
    LaunchedEffect(newUserDays, postLimit, commentLimit, limitWindow) {
        val edited = draft() ?: return@LaunchedEffect
        if (edited == current) return@LaunchedEffect
        delay(SAVE_DEBOUNCE_MS)
        save(edited)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Section(
            title = stringResource(R.string.forums_moderation_section_premoderation),
            description = stringResource(
                R.string.forums_moderation_section_premoderation_description
            ),
        ) {
            ToggleRow(
                title = stringResource(R.string.forums_moderation_require_posts),
                description = stringResource(R.string.forums_moderation_require_posts_description),
                checked = moderationPosts,
                onCheckedChange = { checked ->
                    moderationPosts = checked
                    save(switched())
                },
            )
            ToggleRow(
                title = stringResource(R.string.forums_moderation_require_comments),
                description = stringResource(
                    R.string.forums_moderation_require_comments_description
                ),
                checked = moderationComments,
                onCheckedChange = { checked ->
                    moderationComments = checked
                    save(switched())
                },
            )
            ToggleRow(
                title = stringResource(R.string.forums_moderation_require_new_users),
                description = stringResource(
                    R.string.forums_moderation_require_new_users_description
                ),
                checked = moderationNew,
                onCheckedChange = { checked ->
                    moderationNew = checked
                    save(switched())
                },
            )
            // The threshold only bites while new users are pre-moderated, so it
            // sits inside that toggle's section rather than standing on its own.
            if (moderationNew) {
                Spacer(Modifier.height(12.dp))
                MochiCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.forums_moderation_new_user_days),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Spacer(Modifier.width(12.dp))
                        NumberField(
                            value = newUserDays,
                            onValueChange = { value -> newUserDays = value },
                            onFocus = { hasFocus -> leave(NumberBox.DAYS, hasFocus) },
                        )
                        Spacer(Modifier.width(8.dp))
                        UnitLabel(stringResource(R.string.forums_moderation_unit_days))
                    }
                }
            }
        }

        Section(
            title = stringResource(R.string.forums_moderation_section_ratelimiting),
            description = stringResource(
                R.string.forums_moderation_section_ratelimiting_description
            ),
        ) {
            LimitRow(
                label = stringResource(R.string.forums_moderation_post_limit),
                unit = stringResource(R.string.forums_moderation_unit_posts),
                value = postLimit,
                onValueChange = { value -> postLimit = value },
                onFocus = { hasFocus -> leave(NumberBox.POSTS, hasFocus) },
            )
            LimitRow(
                label = stringResource(R.string.forums_moderation_comment_limit),
                unit = stringResource(R.string.forums_moderation_unit_replies),
                value = commentLimit,
                onValueChange = { value -> commentLimit = value },
                onFocus = { hasFocus -> leave(NumberBox.COMMENTS, hasFocus) },
            )
            LimitRow(
                label = stringResource(R.string.forums_moderation_limit_window),
                unit = stringResource(R.string.forums_moderation_unit_seconds),
                value = limitWindow,
                onValueChange = { value -> limitWindow = value },
                onFocus = { hasFocus -> leave(NumberBox.WINDOW, hasFocus) },
            )
        }
    }
}

/** Title over its explanation, with the switch trailing. */
@Composable
private fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Sized like a Material list row: the setting name leads at bodyLarge
        // with its explanation as supporting text. Normal weight on purpose —
        // the section header carries the bold, and semi-bold here would flatten
        // the gap between the two.
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(4.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** Label on the left, number box and its unit trailing. */
@Composable
private fun LimitRow(
    label: String,
    unit: String,
    value: String,
    onValueChange: (String) -> Unit,
    onFocus: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        NumberField(value = value, onValueChange = onValueChange, onFocus = onFocus)
        Spacer(Modifier.width(8.dp))
        UnitLabel(unit)
    }
}

/** Digits-only box sized for the numbers these settings hold; [onFocus] hears it gain and lose focus. */
@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    onFocus: (Boolean) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    // A plain MochiTextField can't go under its 56.dp minimum without
    // clipping its own padding, so this is a BasicTextField wearing the same
    // outline — the only way to a box this small that still centres its digits.
    val shape = RoundedCornerShape(8.dp)
    BasicTextField(
        value = value,
        onValueChange = { text -> onValueChange(text.filter { char -> char.isDigit() }) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        modifier = Modifier
            .onFocusChanged { state -> onFocus(state.isFocused) }
            .width(NUMBER_FIELD_WIDTH)
            .height(NUMBER_FIELD_HEIGHT)
            .border(1.dp, MaterialTheme.colorScheme.outline, shape)
            .clip(shape),
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                innerTextField()
            }
        },
    )
}

/** The unit a number box is counted in — "days", "posts", "seconds". */
@Composable
private fun UnitLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
