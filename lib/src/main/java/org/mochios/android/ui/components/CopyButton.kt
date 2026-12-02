// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.mochios.android.R

/**
 * Small icon button that copies [value] and shows a brief check-mark. Pass
 * [contentDescription] when a screen has several copy targets; it defaults to
 * the localised "Copy". A [sensitive] value — a token, a secret — goes to the
 * clipboard as a clip Android 13+ keeps out of its preview overlay.
 */
@Composable
fun CopyButton(
    value: String,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    sensitive: Boolean = false,
) {
    val copier = rememberCopier()
    // Keyed on the value: a new one has not been copied, so the check mark
    // must not carry over to it. Counted, so each copy keeps it its own two
    // seconds, a copy of the same value again included.
    var copies by remember(value) { mutableIntStateOf(0) }
    var copied by remember(value) { mutableStateOf(false) }

    if (copied) {
        // Revert after a short feedback window.
        LaunchedEffect(value, copies) {
            delay(2000)
            copied = false
        }
    }

    val label = contentDescription ?: stringResource(R.string.common_copy)

    MochiIconButton(
        onClick = {
            copier.copy(value, label = label, sensitive = sensitive, quiet = true)
            copies++
            copied = true
        },
        // A live region, so a screen reader says the new name as it changes:
        // with no toast (quiet), and no system overlay before Android 13,
        // nothing else would.
        modifier = modifier.size(28.dp).semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (copied) {
            // Material 3 doesn't ship a semantic "success" colour; use the
            // primary tint so the feedback reads as "something good happened"
            // against any theme without hard-coding green.
            // Named for what happened, so a screen reader hears the copy
            // confirmed: the button tells no one else (quiet).
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = stringResource(R.string.common_copied),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        } else {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = label,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
