// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.account

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.assert
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.withKeyDown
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.settings.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The export section follows the build: it says so while the bundle is built,
 * saves a built one straight away, and its dialog shows the passphrase in the
 * clear with the window kept out of screenshots, wraps it on a phone's width,
 * keeps line breaks out of it and copies it as a secret, as the bundle is
 * sealed with it. Plain config: a field dialog under display qualifiers never
 * settles.
 */
@OptIn(ExperimentalTestApi::class)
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
        // Saved again, as the server keeps the bundle.
        rule.onNodeWithText(text(R.string.account_data_download)).performClick()
        assertEquals(listOf("b.zip", "b.zip"), saved)
    }

    @Test
    fun `beside a built bundle a new export can be started`() {
        val saved = mutableListOf<String>()
        rule.setContent { DataSection(export = Export.Ready("b.zip"), onExport = {}, onSave = { saved += it }) }
        rule.onNodeWithText(text(R.string.account_data_new)).performClick()
        rule.onNodeWithText(text(R.string.account_data_dialog_title)).assertExists()
        assertEquals("starting afresh saves nothing", emptyList<String>(), saved)
    }

    @Test
    fun `the window is kept out of screenshots while the dialog shows the phrase`() {
        var host: Context? = null
        rule.setContent {
            host = LocalContext.current
            DataSection(export = Export.None, onExport = {}, onSave = {})
        }
        val window = (host as Activity).window
        fun secure() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE
        assertEquals("no phrase on screen, so the window is not flagged", 0, secure())
        rule.onNodeWithText(text(R.string.account_data_download)).performClick()
        rule.onNodeWithText(text(R.string.account_data_dialog_title)).assertExists()
        rule.waitForIdle()
        assertEquals("Recents: the activity's window is flagged", WindowManager.LayoutParams.FLAG_SECURE, secure())
        // The phrase is drawn in the dialog's own window, which screenshots and recordings capture.
        val dialog = ShadowDialog.getLatestDialog().window!!
        assertEquals(
            "THE POINT: the dialog showing the phrase is kept out of screenshots and recordings",
            WindowManager.LayoutParams.FLAG_SECURE,
            dialog.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE,
        )
        rule.onNodeWithText(text(R.string.account_cancel)).performClick()
        rule.waitForIdle()
        assertEquals("the flag goes with the dialog", 0, secure())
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `the field grows with the phrase rather than stopping at two lines`() {
        open()
        field().performTextReplacement("short")
        rule.waitForIdle()
        val two = field().fetchSemanticsNode().size.height
        field().performTextReplacement("a".repeat(150))
        rule.waitForIdle()
        val layouts = mutableListOf<TextLayoutResult>()
        field().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("the long phrase needs more than two lines", layouts.first().lineCount > 2)
        assertTrue("THE POINT: every line is shown, none scrolled away", field().fetchSemanticsNode().size.height > two)
    }

    @Test
    fun `the dialog's content scrolls, so a large font or a short window cannot push the phrase out of reach`() {
        open()
        rule.onNode(
            hasAnyAncestor(isDialog()) and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                hasAnyDescendant(hasSetTextAction()),
        ).assertExists()
    }

    @Test
    fun `a blank passphrase offers nothing to copy`() {
        open()
        field().performTextReplacement("   ")
        rule.waitForIdle()
        rule.onNodeWithContentDescription(text(org.mochios.android.R.string.common_copy)).assertDoesNotExist()
    }

    private fun download() {
        rule.onNode(hasText(text(R.string.account_data_download)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
    }

    @Test
    fun `a generated passphrase is copied as a secret, and is the one the bundle is sealed with`() {
        val exported = mutableListOf<String>()
        open(onExport = { exported += it })
        val copy = text(org.mochios.android.R.string.common_copy)
        rule.onNodeWithContentDescription(copy).assertDoesNotExist()
        rule.onNodeWithContentDescription(text(R.string.account_data_generate)).performClick()
        rule.onNodeWithContentDescription(copy).performClick()
        rule.waitForIdle()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        assertEquals(
            "kept out of the clipboard's preview",
            true,
            clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE),
        )
        download()
        assertEquals("THE POINT: the phrase copied opens the bundle", listOf(clip), exported)
    }

    @Test
    fun `a typed passphrase is shown as typed and copied as the bundle is sealed with it`() {
        val exported = mutableListOf<String>()
        open(onExport = { exported += it })
        field().performTextReplacement("  correct horse battery staple  ")
        rule.waitForIdle()
        // THE POINT: a typo can be seen before it seals the bundle.
        assertFalse("not masked", field().fetchSemanticsNode().config.contains(SemanticsProperties.Password))
        assertEquals("  correct horse battery staple  ", value())
        rule.onNodeWithContentDescription(text(org.mochios.android.R.string.common_copy)).performClick()
        rule.waitForIdle()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        download()
        assertEquals("the copy is trimmed as the export is, so it opens the bundle", listOf(clip), exported)
        assertEquals(listOf("correct horse battery staple"), exported)
    }

    @Test
    fun `a line break or tab never enters the passphrase, though the field wraps`() {
        val exported = mutableListOf<String>()
        open(onExport = { exported += it })
        assertEquals(ImeAction.Done, field().fetchSemanticsNode().config[SemanticsProperties.ImeAction])
        field().performTextReplacement("correct horse\nbattery\r\nstaple\tfox")
        rule.waitForIdle()
        assertEquals("correct horse battery staple fox", value())
        download()
        assertEquals(listOf("correct horse battery staple fox"), exported)
    }

    @Test
    fun `a hardware keyboard's Enter types nothing`() {
        val exported = mutableListOf<String>()
        open(onExport = { exported += it })
        field().performClick()
        field().performTextInput("correct horse")
        field().performKeyInput { pressKey(Key.Enter) }
        field().performTextInput("battery")
        download()
        assertEquals("THE POINT: Enter put no character in the phrase", listOf("correct horsebattery"), exported)
    }

    @Test
    fun `a hardware keyboard's Tab moves on rather than typing`() {
        open()
        field().performClick()
        field().performTextInput("correct horse")
        rule.waitForIdle()
        field().assertIsFocused()
        field().performKeyInput { pressKey(Key.Tab) }
        rule.waitForIdle()
        field().assertIsNotFocused()
        // On to what follows it: the button that makes a phrase
        rule.onNodeWithContentDescription(text(R.string.account_data_generate)).assertIsFocused()
        assertEquals("Tab put no character in the phrase", "correct horse", value())
    }

    @Test
    fun `a hardware keyboard's Shift+Tab moves back rather than typing`() {
        open()
        field().performClick()
        field().performTextInput("correct horse")
        rule.waitForIdle()
        field().assertIsFocused()
        field().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        rule.waitForIdle()
        field().assertIsNotFocused()
        // Back, not on to what follows it
        rule.onNodeWithContentDescription(text(R.string.account_data_generate)).assertIsNotFocused()
        assertEquals("Shift+Tab put no character in the phrase", "correct horse", value())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `the phrase is offered to no password manager, and the keyboard neither learns nor suggests it`() {
        // A password field would have a password manager offer a saved
        // password to seal the bundle with, and offer to save the phrase.
        val info = EditorInfo()
        rule.setContent {
            InterceptPlatformTextInput(interceptor = { request, next ->
                request.createInputConnection(info)
                next.startInputMethod(request)
            }) {
                DataSection(export = Export.None, onExport = {}, onSave = {})
            }
        }
        rule.onNodeWithText(text(R.string.account_data_download)).performClick()
        field().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentType))
        // But sensitive: an autofill request is not given it
        field().assert(SemanticsMatcher.expectValue(SemanticsProperties.IsSensitiveData, true))
        field().performClick()
        rule.waitForIdle()
        assertEquals(InputType.TYPE_CLASS_TEXT, info.inputType and InputType.TYPE_MASK_CLASS)
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        // What the field is otherwise: it wraps, Enter is Done, and any script
        // can be typed - forced ASCII, or a password variation (visible or
        // not), would give common keyboards a Latin-only layout.
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        assertEquals(EditorInfo.IME_ACTION_DONE, info.imeOptions and EditorInfo.IME_MASK_ACTION)
        assertEquals(0, info.imeOptions and EditorInfo.IME_FLAG_FORCE_ASCII)
        assertEquals(InputType.TYPE_TEXT_VARIATION_NORMAL, info.inputType and InputType.TYPE_MASK_VARIATION)
    }
}
