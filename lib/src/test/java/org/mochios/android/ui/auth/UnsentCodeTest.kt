// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.mochios.android.i18n.AppContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A sign-in that still needs the emailed code, where the server sent none:
 * the screen says so, and why, where it would ask for the code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnsentCodeTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    private var state by mutableStateOf(AuthUiState(email = "alice@example.com", mfaPartial = "partial", mfaRemaining = listOf("email")))

    @Before
    fun begin() {
        AppContext.set(context)
        rule.setContent {
            AccountMethodsScreen(
                uiState = state,
                onRequestCode = {},
                onUpdateCode = {},
                onVerifyCode = {},
                onUpdateTotpCode = {},
                onVerifyTotp = {},
                onBeginPasskey = {},
                onShowRecovery = {},
                onBack = {},
                onUpdateMfaEmailCode = {},
                onUpdateMfaTotpCode = {},
                onCompleteMfa = {},
            )
        }
    }

    private fun shown(text: String): Boolean {
        rule.waitForIdle()
        return rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private val asking get() = context.getString(R.string.auth_mfa_subtitle)

    private val limit get() = context.getString(R.string.auth_unsent_limit)

    @Test
    fun `the emailed code the server did not send is said not to have been, and why`() {
        assertTrue("CONTROL: with no reason given, the steps are asked for", shown(asking))
        assertFalse(shown(context.getString(R.string.auth_unsent)))

        state = state.copy(mfaUnsent = "too_many_codes")
        assertTrue("THE POINT: no code was sent, and why", shown(limit))
        assertFalse("THE POINT: in place of asking for it", shown(asking))

        // Beside another factor, said above the code's field.
        state = state.copy(mfaRemaining = listOf("email", "totp"))
        assertTrue("THE POINT: beside another factor", shown(limit))
        assertTrue("which is still asked for", shown(asking))

        // No emailed code remaining, there is none to say was not sent.
        state = state.copy(mfaRemaining = listOf("totp"))
        assertFalse(shown(limit))
    }

    @Test
    fun `each reason is its own sentence, and one a later server gives says only that none was sent`() {
        val reasons = listOf("too_many_codes", "unable_to_send", "email_disabled", "signup_disabled", "invalid_email")
        val said = reasons.map { reason -> context.getString(unsent(reason)) }
        val bare = context.getString(R.string.auth_unsent)
        assertEquals("THE POINT: one sentence each", reasons.size, (said + bare).toSet().size - 1)
        assertEquals(bare, context.getString(unsent("unforeseen")))

        state = state.copy(mfaUnsent = "unforeseen")
        assertTrue(shown(bare))
    }
}
