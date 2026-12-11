// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.router

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.people.ui.components.PeopleSidebarSection
import org.mochios.people.ui.components.peopleBookItemId
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The section People opens on is the one last picked in its drawer; an
 * invitation's notification opening Invitations leaves it alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PeoplePickTest {

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun begin() {
        LastViewedStore.forget(context)
    }

    private fun kept(): String? = LastViewedStore.get(context, PEOPLE_FEATURE)

    @Test
    fun `each section's row makes that section the one People opens on`() {
        pickPeopleSection(context, PeopleSidebarSection.INVITATIONS.name)
        assertEquals(PeopleSection.INVITATIONS, kept())
        pickPeopleSection(context, PeopleSidebarSection.PROFILE.name)
        assertEquals(PeopleSection.PROFILE, kept())
        pickPeopleSection(context, PeopleSidebarSection.CONTACTS.name)
        assertEquals(PeopleSection.CONTACTS, kept())
    }

    @Test
    fun `an address book is in Contacts`() {
        pickPeopleSection(context, PeopleSidebarSection.PROFILE.name)
        pickPeopleSection(context, peopleBookItemId("b1"))
        assertEquals(PeopleSection.CONTACTS, kept())
    }

    @Test
    fun `a group is no section, and keeps the one picked`() {
        pickPeopleSection(context, PeopleSidebarSection.PROFILE.name)
        pickPeopleSection(context, "group:g1")
        assertEquals(PeopleSection.PROFILE, kept())
    }
}
