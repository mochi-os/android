// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.account

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.view.WindowManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.settings.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The export section follows the build: it says so while the bundle is built,
 * saves a built one straight away, and a passphrase generated in its dialog
 * keeps the window out of screenshots, wraps on a phone's width, and is
 * copied as a secret. Plain config: a field dialog under display qualifiers
 * never settles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DataSectionTest {

    @get:Rule
    val rule = createComposeRule()

    private fun text(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    @Test
    fun `while the bundle is built the section says so and takes no tap`() {
        rule.setContent { DataSection(export = Export.Building, onExport = {}, onSave = {}) }
        rule.onNodeWithText(text(R.string.account_data_preparing)).assertIsNotEnabled()
    }

    @Test
    fun `a built bundle is saved straight from the section`() {
        val saved = mutableListOf<String>()
        rule.setContent { DataSection(export = Export.Ready("b.zip"), onExport = {}, onSave = { saved += it }) }
        rule.onNodeWithText(text(R.string.account_data_download)).performClick()
        assertEquals(listOf("b.zip"), saved)
        rule.onNodeWithText(text(R.string.account_data_dialog_title)).assertDoesNotExist()
    }

    @Test
    fun `a generated passphrase keeps the window out of screenshots`() {
        var host: Context? = null
        rule.setContent {
            host = LocalContext.current
            DataSection(export = Export.None, onExport = {}, onSave = {})
        }
        val window = (host as Activity).window
        fun secure() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE
        rule.onNodeWithText(text(R.string.account_data_download)).performClick()
        rule.onNodeWithText(text(R.string.account_data_dialog_title)).assertExists()
        assertEquals("a typed phrase is masked, so the window is not flagged", 0, secure())
        rule.onNodeWithContentDescription(text(R.string.account_data_generate)).performClick()
        rule.waitForIdle()
        assertEquals("THE POINT: kept out of screenshots, recordings and Recents", WindowManager.LayoutParams.FLAG_SECURE, secure())
    }

    private fun open(onExport: (String) -> Unit = {}) {
        rule.setContent { DataSection(export = Export.None, onExport = onExport, onSave = {}) }
        rule.onNodeWithText(text(R.string.account_data_download)).performClick()
    }

    private fun field() = rule.onNode(hasSetTextAction())

    private fun value(): String =
        field().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    // Native graphics so the text is measured as on a device, on Robolectric's
    // default 320dp-wide screen.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a generated passphrase wraps on a phone rather than scrolling its tail out of view`() {
        open()
        rule.onNodeWithContentDescription(text(R.string.account_data_generate)).performClick()
        rule.waitForIdle()
        assertEquals(Passphrase.WORDS, value().split(" ").size)
        val layouts = mutableListOf<TextLayoutResult>()
        field().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val lines = layouts.first().lineCount
        assertTrue("THE POINT: the whole phrase is on screen, over $lines line(s)", lines >= 2)
    }

    @Test
    fun `the passphrase is copied as a secret, once there is one`() {
        open()
        val copy = text(org.mochios.android.R.string.common_copy)
        rule.onNodeWithContentDescription(copy).assertDoesNotExist()
        rule.onNodeWithContentDescription(text(R.string.account_data_generate)).performClick()
        rule.onNodeWithContentDescription(copy).performClick()
        rule.waitForIdle()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals("THE POINT: the phrase in the field is the one copied", value(), clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(
            "kept out of the clipboard's preview",
            true,
            clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE),
        )
    }

    @Test
    fun `a line break never enters the passphrase, though the field wraps`() {
        val exported = mutableListOf<String>()
        open(onExport = { exported += it })
        assertEquals(ImeAction.Done, field().fetchSemanticsNode().config[SemanticsProperties.ImeAction])
        field().performTextReplacement("correct horse\nbattery\r\nstaple")
        // A typed phrase is masked, so the field's own text reads as dots: the
        // phrase the server is sent is the one that counts.
        rule.onNode(hasText(text(R.string.account_data_download)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        assertEquals(listOf("correct horse battery staple"), exported)
    }
}
