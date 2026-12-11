// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.router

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
import org.mochios.people.ui.components.PeopleSidebarSection
import org.mochios.people.ui.components.peopleDrawerBook
import org.mochios.people.ui.components.peopleDrawerSection

@Composable
fun PeopleRouter(onResolve: (section: String) -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        onResolve(peopleSection(LastViewedStore.get(context, PEOPLE_FEATURE).orEmpty()))
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/**
 * Make the section of drawer row [itemId] the one People opens on: the user
 * picked it, the one on screen too. An address book is in Contacts; a group
 * is no section. Opening a section from a notification or a link leaves the
 * pick alone.
 */
fun pickPeopleSection(context: Context, itemId: String) {
    val section = if (peopleDrawerBook(itemId) != null) {
        PeopleSection.CONTACTS
    } else {
        when (peopleDrawerSection(itemId)) {
            PeopleSidebarSection.CONTACTS -> PeopleSection.CONTACTS
            PeopleSidebarSection.INVITATIONS -> PeopleSection.INVITATIONS
            PeopleSidebarSection.PROFILE -> PeopleSection.PROFILE
            null -> return
        }
    }
    LastViewedStore.set(context, PEOPLE_FEATURE, section)
}

/** [LastViewedStore] key for the people module. */
const val PEOPLE_FEATURE = "people"

/** Section tokens written to [LastViewedStore]. */
object PeopleSection {
    const val CONTACTS = "contacts"
    const val INVITATIONS = "invitations"
    const val PROFILE = "profile"

    /** What the module wrote for this section before contacts replaced friends. */
    const val LEGACY_FRIENDS = "friends"

    /** What the groups list wrote, before each group became a row of the drawer. */
    const val LEGACY_GROUPS = "groups"
}

/**
 * The section a stored token names. A token written for a section since
 * retired, friends or the groups list, lands on contacts, so an upgrade opens
 * a section that exists rather than one the drawer no longer has.
 */
fun peopleSection(stored: String): String = when (stored) {
    PeopleSection.LEGACY_FRIENDS, PeopleSection.LEGACY_GROUPS -> PeopleSection.CONTACTS
    else -> stored
}
