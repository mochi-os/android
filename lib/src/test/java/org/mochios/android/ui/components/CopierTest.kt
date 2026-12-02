// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * The shared copy: the text always reaches the clipboard, and the app says so
 * in a toast only where Android does not confirm a copy itself.
 */
@RunWith(RobolectricTestRunner::class)
class CopierTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    private fun clipboard(): String? {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return manager.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun extras(): PersistableBundle? {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return manager.primaryClipDescription?.extras
    }

    private fun copier(): Copier {
        lateinit var copier: Copier
        rule.setContent {
            copier = rememberCopier()
        }
        rule.waitForIdle()
        return copier
    }

    @Test
    @Config(sdk = [32])
    fun `before Android 13 a copy says so in a toast`() {
        val copier = copier()
        rule.runOnIdle { copier.copy("abc") }
        rule.waitForIdle()
        assertEquals("abc", clipboard())
        assertEquals("Copied to clipboard", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(sdk = [32])
    fun `a copy with more to say says that instead`() {
        val copier = copier()
        rule.runOnIdle { copier.copy("abc", message = "RSS URL copied") }
        rule.waitForIdle()
        assertEquals("RSS URL copied", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(sdk = [32])
    fun `a quiet copy leaves the message to the caller`() {
        val copier = copier()
        rule.runOnIdle { copier.copy("abc", quiet = true) }
        rule.waitForIdle()
        assertEquals("abc", clipboard())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    @Config(sdk = [35])
    fun `from Android 13 the system confirms the copy, so the app says nothing`() {
        val copier = copier()
        rule.runOnIdle { copier.copy("abc") }
        rule.waitForIdle()
        assertEquals("abc", clipboard())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    @Config(sdk = [35])
    fun `a data chip holding a secret copies it as a sensitive clip, and any other plainly`() {
        rule.setContent {
            Column {
                DataChip(value = "recovery key", sensitive = true, modifier = Modifier.testTag("secret"))
                DataChip(value = "identifier", modifier = Modifier.testTag("plain"))
            }
        }
        rule.onNodeWithTag("secret").performClick()
        rule.waitForIdle()
        assertEquals("recovery key", clipboard())
        assertEquals(true, extras()?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        rule.onNodeWithTag("plain").performClick()
        rule.waitForIdle()
        assertEquals("identifier", clipboard())
        assertEquals(false, extras()?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) ?: false)
    }

    @Test
    @Config(sdk = [35])
    fun `a message that says more than the copy shows on every version`() {
        val copier = copier()
        rule.runOnIdle { copier.copy("abc", message = "New RSS URL copied", always = true) }
        rule.waitForIdle()
        assertEquals("New RSS URL copied", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(sdk = [35])
    fun `the copy button confirms a copy to a screen reader, and only for the value it copied`() {
        var value by mutableStateOf("first")
        rule.setContent { CopyButton(value = value) }
        val copy = context.getString(R.string.common_copy)
        val copied = context.getString(R.string.common_copied)
        rule.onNodeWithContentDescription(copy).performClick()
        rule.waitForIdle()
        assertEquals("first", clipboard())
        rule.onNodeWithContentDescription(copied).assertExists()
        // A regenerated secret has not been copied: the tick must not carry over to it.
        value = "second"
        rule.waitForIdle()
        rule.onNodeWithContentDescription(copied).assertDoesNotExist()
        rule.onNodeWithContentDescription(copy).assertExists()
    }

    @Test
    @Config(sdk = [35])
    fun `the copy button is a live region, so a screen reader hears the tick without a toast`() {
        rule.setContent { CopyButton(value = "abc") }
        rule.onNodeWithContentDescription(context.getString(R.string.common_copy))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test
    @Config(sdk = [35])
    fun `a second copy of the same value keeps the tick its own two seconds`() {
        rule.setContent { CopyButton(value = "abc") }
        val copy = context.getString(R.string.common_copy)
        val copied = context.getString(R.string.common_copied)
        rule.onNodeWithContentDescription(copy).performClick()
        rule.onNodeWithContentDescription(copied).assertExists()
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(1500)
        rule.onNodeWithContentDescription(copied).performSemanticsAction(SemanticsActions.OnClick)
        // The click's change reaches the composition, the clock still held.
        rule.waitForIdle()
        // Two and a half seconds after the first copy, one after the second
        rule.mainClock.advanceTimeBy(1000)
        rule.onNodeWithContentDescription(copied).assertExists()
        rule.mainClock.advanceTimeBy(1500)
        rule.onNodeWithContentDescription(copy).assertExists()
    }
}
