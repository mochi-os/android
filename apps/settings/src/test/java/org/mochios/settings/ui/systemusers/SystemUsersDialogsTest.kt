// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.systemusers

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.settings.R
import org.mochios.settings.api.SystemUser
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A refused create, edit or delete, said in the dialog that asked. Plain
 * @Config: a MochiAlertDialog with text fields never idles under display
 * qualifiers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemUsersDialogsTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    private val error = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)

    @Test
    fun `the user dialog says a refusal under the form, and stays open`() {
        var closed = 0
        rule.setContent {
            UserDialog(
                title = "Create user",
                confirmLabel = "Create user",
                initialUsername = "bob@a.example",
                initialRole = "user",
                requireEmail = true,
                saving = false,
                onDismiss = { closed++ },
                onConfirm = { _, _, refused -> refused("That address is taken") },
            )
        }
        rule.onAllNodes(hasText("Create user") and hasClickAction()).onLast().performClick()
        rule.onNode(hasText("That address is taken") and error).assertExists()
        // Edited, the address is tried afresh.
        rule.onNode(hasSetTextAction() and hasText("bob@a.example")).performTextInput("x")
        rule.onNode(hasText("That address is taken")).assertDoesNotExist()
        assertEquals(0, closed)
    }

    @Test
    fun `the delete dialog says a refusal under its question, and stays open`() {
        var closed = 0
        rule.setContent {
            DeleteDialog(
                user = SystemUser(uid = "u1", username = "bob@a.example"),
                busy = false,
                onDelete = { refused -> refused("The last administrator cannot be deleted") },
                onDismiss = { closed++ },
            )
        }
        rule.onNodeWithText(context.getString(R.string.system_users_delete)).performClick()
        rule.onNode(hasText("The last administrator cannot be deleted") and error).assertExists()
        assertEquals(0, closed)
    }
}
