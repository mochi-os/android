// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.login

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Setting up an authenticator, a code typed on a keyboard that writes another
 * script's digits is sent as the ASCII digits the server compares against,
 * and why a code was not taken is said in the dialog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TotpCodeTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `a setup code typed in Arabic-Indic digits is verified as ASCII`() {
        var verified = ""
        rule.setContent {
            TotpSetupDialog(
                secret = "SECRET",
                url = "otpauth://totp/a?secret=SECRET",
                onCancel = {},
                onVerify = { code -> verified = code },
            )
        }
        rule.onNode(hasSetTextAction()).performTextInput("١٢٣٤٥٦")
        rule.onNodeWithText("Verify").performClick()
        rule.waitForIdle()
        assertEquals("123456", verified)
    }

    @Test
    fun `a wrong code is said on its field, another failure under the form, and Verify waits while checking`() {
        var check by mutableStateOf(TotpCheck(failure = "Invalid code", code = true))
        var edits = 0
        rule.setContent {
            TotpSetupDialog(
                secret = "SECRET",
                url = "",
                onCancel = {},
                onVerify = {},
                check = check,
                onEdit = { edits++ },
            )
        }
        rule.onNode(hasSetTextAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)).assertExists()
        rule.onNodeWithText("Invalid code", useUnmergedTree = true).assertExists()
        rule.onNode(hasSetTextAction()).performTextInput("1")
        assertEquals(1, edits)
        check = TotpCheck(failure = "Database locked")
        rule.onNode(hasText("Database locked") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)).assertExists()
        rule.onNode(hasSetTextAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)).assertDoesNotExist()
        check = TotpCheck(verifying = true)
        rule.onNode(hasSetTextAction()).performTextInput("23456")
        rule.onNodeWithText("Verify").assertIsNotEnabled()
    }
}
