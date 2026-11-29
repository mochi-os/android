// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.accounts

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.staff.R
import org.mochios.staff.StaffServer
import org.mochios.staff.StaffServer.Companion.ok
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A search stops at a number of directory people, and the server says when it
 * did: the screen then tells staff to narrow the search, since accounts past
 * those people are missing from the list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccountsSearchCutTest {

    @get:Rule
    val rule = createComposeRule()

    @Volatile private var cut = true

    private val server = StaffServer { request ->
        val path = request.requestUrl!!.encodedPath
        when {
            path.endsWith("-/accounts/list") -> {
                val flag = if (cut) """, "cut": true""" else ""
                ok("""{"accounts": [{"id": "a1", "name": "Ann", "status": "active"}], "total": 1, "next": ""$flag}""")
            }
            else -> null
        }
    }

    @Before
    fun begin() {
        server.start()
    }

    @After
    fun end() = server.stop()

    private fun notice() = server.context.getString(R.string.staff_accounts_search_cut)

    @Test
    fun `a search the server cut short tells staff to narrow it`() {
        val model = AccountsViewModel(server.repository, SavedStateHandle())
        rule.setContent { AccountsScreen(viewModel = model) }
        server.until { !model.state.value.isLoading }
        rule.waitForIdle()
        rule.onNodeWithText("Ann").assertExists()
        rule.onNodeWithText(notice()).assertExists()
    }

    @Test
    fun `a search not cut says nothing of narrowing`() {
        cut = false
        val model = AccountsViewModel(server.repository, SavedStateHandle())
        rule.setContent { AccountsScreen(viewModel = model) }
        server.until { !model.state.value.isLoading }
        rule.waitForIdle()
        rule.onNodeWithText("Ann").assertExists()
        rule.onAllNodesWithText(notice()).assertCountEquals(0)
    }

    @Test
    fun `a new search the server did not cut takes the notice away`() {
        val model = AccountsViewModel(server.repository, SavedStateHandle())
        rule.setContent { AccountsScreen(viewModel = model) }
        server.until { !model.state.value.isLoading }
        rule.waitForIdle()
        rule.onNodeWithText(notice()).assertExists()
        cut = false
        model.setQuery("Ann")
        server.until { server.made("-/accounts/list").size == 2 && !model.state.value.isLoading }
        rule.waitForIdle()
        rule.onNodeWithText("Ann").assertExists()
        rule.onAllNodesWithText(notice()).assertCountEquals(0)
    }
}
