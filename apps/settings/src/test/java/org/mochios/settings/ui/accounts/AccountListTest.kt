// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.accounts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.content.Context
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.mochios.settings.R
import org.mochios.settings.api.ConnectedAccount
import org.mochios.settings.api.Device
import org.mochios.settings.api.Provider
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.mochios.android.R as MochiR

/** Lists of names read as the language writes a list, as the web's formatList does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccountListTest {

    @get:Rule
    val rule = createComposeRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    // An account's type is named through the app's resources.
    @Before
    fun begin() {
        AppContext.set(RuntimeEnvironment.getApplication())
    }

    /** The transports used to be joined with ", " in every language. */
    @Test
    fun `a device's transports read as a list`() {
        rule.setContent {
            DeviceRow(
                device = Device(id = "phone", label = "Phone"),
                accounts = listOf(ConnectedAccount(type = "ntfy"), ConnectedAccount(type = "github")),
                onForget = {},
            )
        }
        rule.onNodeWithText("ntfy and GitHub").assertExists()
    }

    /** The grants used to be joined with ", " in every language. */
    @Test
    fun `an account's grants read as a list`() {
        rule.setContent {
            AccountRow(
                account = ConnectedAccount(id = "a", type = "google", granted = listOf("login", "calendar")),
                providers = listOf(Provider(type = "google", flow = "oauth")),
                onVerify = {},
                onSettings = {},
                onTest = {},
                onRemove = {},
                onToggleNotify = {},
                onSetAiDefault = {},
            )
        }
        rule.onNodeWithText("Sign-in and Calendar").assertExists()
    }

    /**
     * A network's account can notify, but its switch would turn the account
     * itself off, so Notify by default is never offered there.
     */
    @Test
    fun `a network's account offers no Notify by default switch, an email one does`() {
        val providers = listOf(
            Provider(type = "email", capabilities = listOf("notify")),
            Provider(type = "matrix", capabilities = listOf("network", "chat", "notify"), flow = "handle"),
        )
        var shown by mutableStateOf(ConnectedAccount(id = "m", type = "matrix", identifier = "@ada:example.org", enabled = 1))
        rule.setContent {
            AccountRow(
                account = shown,
                providers = providers,
                onVerify = {},
                onSettings = {},
                onTest = {},
                onRemove = {},
                onToggleNotify = {},
                onSetAiDefault = {},
            )
        }
        rule.onAllNodes(isToggleable()).assertCountEquals(0)
        shown = ConnectedAccount(id = "e", type = "email", identifier = "ada@example.org", enabled = 1)
        rule.onAllNodes(isToggleable()).assertCountEquals(1)
    }

    /**
     * Test and Settings used to be offered on an account that only signs the
     * user in: core has no test for GitHub's ("Unknown account type"), a
     * Google one with no calendar answered "No calendar access has been
     * granted", and its name was the provider's address.
     */
    @Test
    fun `an account that only signs the user in offers no actions, one holding a calendar does`() {
        val providers = listOf(
            Provider(type = "github", capabilities = listOf("login"), flow = "oauth"),
            Provider(type = "google", capabilities = listOf("login", "calendar"), flow = "oauth"),
        )
        var shown by mutableStateOf(ConnectedAccount(id = "g", type = "github", identifier = "ada@example.org", granted = listOf("login")))
        rule.setContent {
            AccountRow(
                account = shown,
                providers = providers,
                onVerify = {},
                onSettings = {},
                onTest = {},
                onRemove = {},
                onToggleNotify = {},
                onSetAiDefault = {},
            )
        }
        val actions = context.getString(R.string.networks_account_actions)
        rule.onNodeWithText("ada@example.org").assertExists()
        rule.onNodeWithContentDescription(actions).assertDoesNotExist()
        shown = ConnectedAccount(id = "o", type = "google", identifier = "ada@example.org", granted = listOf("login", "calendar"))
        rule.onNodeWithContentDescription(actions).performClick()
        rule.onNodeWithText(context.getString(R.string.accounts_test)).assertExists()
        rule.onNodeWithText(context.getString(R.string.accounts_settings)).assertExists()
        rule.onNodeWithText(context.getString(R.string.accounts_revoke)).assertExists()
    }

    /**
     * The server lists no provider whose sign-in the administrator has turned
     * off, yet the account it linked still signs the user in, and Test still
     * fails on it.
     */
    @Test
    fun `a sign-in account whose provider the server no longer lists still offers no actions`() {
        rule.setContent {
            AccountRow(
                account = ConnectedAccount(id = "g", type = "github", identifier = "ada@example.org", granted = listOf("login")),
                providers = emptyList(),
                onVerify = {},
                onSettings = {},
                onTest = {},
                onRemove = {},
                onToggleNotify = {},
                onSetAiDefault = {},
            )
        }
        rule.onNodeWithText("ada@example.org").assertExists()
        rule.onNodeWithContentDescription(context.getString(R.string.networks_account_actions)).assertDoesNotExist()
    }

    /**
     * Such an account read "Connected", and one holding a calendar offered
     * Remove, though removing it only revokes the calendar.
     */
    @Test
    fun `a sign-in account whose provider the server no longer lists still reads what it was granted`() {
        rule.setContent {
            AccountRow(
                account = ConnectedAccount(id = "o", type = "google", identifier = "ada@example.org", granted = listOf("login", "calendar")),
                providers = emptyList(),
                onVerify = {},
                onSettings = {},
                onTest = {},
                onRemove = {},
                onToggleNotify = {},
                onSetAiDefault = {},
            )
        }
        rule.onNodeWithText("Sign-in and Calendar").assertExists()
        rule.onNodeWithContentDescription(context.getString(R.string.networks_account_actions)).performClick()
        rule.onNodeWithText(context.getString(R.string.accounts_revoke)).assertExists()
    }

    /**
     * Saving the dialog as it opened wrote the name it showed, the address of
     * an account with no name of its own, over the empty label.
     */
    @Test
    fun `account settings save only a change`() {
        val saved = mutableListOf<String>()
        rule.setContent {
            AccountSettingsDialog(
                account = ConnectedAccount(id = "c", type = "caldav", identifier = "ada@example.org"),
                onDismiss = {},
                onSave = { name, _ -> saved += name },
            )
        }
        val save = rule.onNodeWithText(context.getString(MochiR.string.common_save))
        rule.onNode(hasSetTextAction()).assert(hasText("ada@example.org"))
        save.assertIsNotEnabled()
        save.performClick()
        assertEquals(emptyList<String>(), saved)
        rule.onNode(hasSetTextAction()).performTextReplacement("Work calendar")
        save.assertIsEnabled()
        save.performClick()
        assertEquals(listOf("Work calendar"), saved)
    }
}
