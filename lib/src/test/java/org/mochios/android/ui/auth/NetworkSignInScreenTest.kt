// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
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
 * What the sign-in screens show of a Mastodon or Bluesky sign-in, as the web's
 * login does: the email step names the network whose account waits on the
 * login made there, and each network's button carries its own mark.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkSignInScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun begin() {
        AppContext.set(context)
    }

    @Test
    fun `the email step names the network while its token is held`() {
        var state by mutableStateOf(AuthUiState())
        rule.setContent {
            EmailEntryScreen(uiState = state, onUpdateEmail = {}, onBeginLogin = {}, onBeginPasskey = {})
        }
        val line = "Enter your email address to finish signing in with Mastodon."
        rule.waitForIdle()
        rule.onNodeWithText(line).assertDoesNotExist()

        state = AuthUiState(networkHeld = "mastodon")
        rule.waitForIdle()
        rule.onNodeWithText(line).assertExists("THE POINT: the network the login joins is named")

        state = AuthUiState(networkHeld = "bluesky")
        rule.waitForIdle()
        rule.onNodeWithText("Enter your email address to finish signing in with Bluesky.").assertExists()
    }

    @Test
    fun `each network's button carries its own mark`() {
        assertEquals("THE POINT: Mastodon's mark", R.drawable.ic_provider_mastodon, providerIcon("mastodon"))
        assertEquals("THE POINT: Bluesky's mark", R.drawable.ic_provider_bluesky, providerIcon("bluesky"))
        assertEquals("CONTROL: another provider keeps its own", R.drawable.ic_provider_github, providerIcon("github"))

        // Drawn as the other marks are: 24 dp on a 24-unit viewport, one white
        // path for the Icon to tint.
        for (mark in listOf(R.drawable.ic_provider_mastodon, R.drawable.ic_provider_bluesky)) {
            val vector = ImageVector.vectorResource(res = context.resources, resId = mark)
            assertEquals(24.dp, vector.defaultWidth)
            assertEquals(24.dp, vector.defaultHeight)
            assertEquals(24f, vector.viewportWidth)
            assertEquals(24f, vector.viewportHeight)
            assertEquals(1, vector.root.size)
            val path = vector.root[0] as VectorPath
            assertTrue("the mark's path is read", path.pathData.size > 10)
            assertEquals(SolidColor(Color.White), path.fill)
        }
    }
}
