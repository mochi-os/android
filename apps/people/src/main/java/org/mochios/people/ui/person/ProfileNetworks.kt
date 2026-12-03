// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.person

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.mochios.android.util.isProfileUrl
import org.mochios.android.util.openProfileLink
import org.mochios.android.util.providerName
import org.mochios.people.model.ProfileAccount

/**
 * What a profile shows beyond the person's own words: their accounts on other
 * networks, each opening on its network.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfileNetworks(accounts: List<ProfileAccount>) {
    val context = LocalContext.current
    val shown = accounts.filter { isProfileUrl(it.url) }
    if (shown.isNotEmpty()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            for (account in shown) {
                Text(
                    text = "${providerName(account.type)} · ${account.identifier}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { openProfileLink(context, account.url) }
                        .padding(vertical = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
