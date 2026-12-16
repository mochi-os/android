// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.router

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.crm.model.Crm

/**
 * Start destination: routes to the CRM the user last picked in the drawer or
 * the All CRMs list; an empty string means none was ever picked, and
 * [CrmScreen] opens the drawer. [onResolve] answers whether it opened it: a
 * link opened over the router as the app started is what opens instead, and
 * the CRM kept was then not reopened.
 */
@Composable
fun CrmsRouter(onResolve: (crmId: String) -> Boolean) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        LastViewedStore.reopen(context, CRM_FEATURE, none = "", open = onResolve)
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

const val CRM_FEATURE = "crm"

/** The names [crm] may be stored under: its id and its fingerprint. */
fun crmNames(crm: Crm?): List<String?> = listOf(crm?.id, crm?.fingerprint)

/**
 * Forget the CRM the app opens on if it is the one the user has left or
 * deleted, under any of its names: [crmId] as its screen was opened, or
 * [crm]'s own.
 */
fun forgetCrm(context: Context, crmId: String, crm: Crm?) {
    LastViewedStore.drop(context, CRM_FEATURE, listOf(crmId) + crmNames(crm))
}

/**
 * Whether [crmId] is gone from the user's CRMs: [notFound] on the server, or
 * not among [crms], the user's CRMs once they are read (null before).
 */
fun crmMissing(crmId: String, notFound: Boolean, crms: List<Crm>?): Boolean =
    LastViewedStore.gone(crmId, notFound, crms?.flatMap { crm -> listOf(crm.id, crm.fingerprint) })
