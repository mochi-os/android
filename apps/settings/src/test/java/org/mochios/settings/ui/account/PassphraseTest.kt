// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.account

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PassphraseTest {
    @Test
    fun generatesTenWordsFromTheSharedList() {
        val words = Passphrase.generate().split(" ")
        assertEquals(Passphrase.WORDS, words.size)
        assertTrue(words.all { it in Passphrase.LIST })
        assertEquals(248, Passphrase.LIST.size)
    }

    @Test
    fun twoPhrasesDiffer() {
        assertNotEquals(Passphrase.generate(), Passphrase.generate())
    }

    @Test
    fun floorCountsCodePoints() {
        assertFalse(Passphrase.long("a".repeat(11)))
        assertTrue(Passphrase.long("a".repeat(12)))
        // Twelve code points that are 36 UTF-8 bytes and 12 UTF-16 units.
        assertTrue(Passphrase.long("日本語日本語日本語日本語"))
        // Six code points that are 12 UTF-16 units: not long enough.
        assertFalse(Passphrase.long("😀".repeat(6)))
        assertTrue(Passphrase.long(Passphrase.generate()))
    }

    @Test
    fun lineBreaksAndTabsBecomeOneSpaceWithTheCursorCarriedAcross() {
        // A CR LF pair is one space, so the cursor after "b" moves back one.
        val pasted = Passphrase.spaced(TextFieldValue("a\r\nb c", TextRange(4)))
        assertEquals("a b c", pasted.text)
        assertEquals(TextRange(3), pasted.selection)
        // Single characters keep their offsets, a lone CR and one at the end
        // among them, and a selection made backwards stays backwards.
        val single = Passphrase.spaced(TextFieldValue("a\tb\nc\rd\r", TextRange(7, 1)))
        assertEquals("a b c d ", single.text)
        assertEquals(TextRange(7, 1), single.selection)
        // Every character drawn as a line break, not CR and LF alone.
        val separators = Passphrase.spaced(TextFieldValue("a\u000Bb\u000Cc\u0085d\u2028e\u2029f", TextRange(11)))
        assertEquals("a b c d e f", separators.text)
        assertEquals(TextRange(11), separators.selection)
        // A CR LF pair before a backwards selection moves both ends back.
        val backwards = Passphrase.spaced(TextFieldValue("a\r\nbcd", TextRange(5, 3)))
        assertEquals("a bcd", backwards.text)
        assertEquals(TextRange(4, 2), backwards.selection)
        // Text with nothing to replace comes back as it was, composition and all.
        val plain = TextFieldValue("a b", TextRange(3), TextRange(2, 3))
        assertSame(plain, Passphrase.spaced(plain))
    }

    @Test
    fun everyOtherSpaceStaysAsTypedSinceTheRestoreTakesItAsGiven() {
        // A no-break space (macOS Option+Space) typed at export is typed again
        // at restore, which does not normalise: changing it here would seal the
        // bundle with a phrase the user cannot type.
        val typed = "a\u00A0b\u202Fc\u3000d\u2007e"
        val value = TextFieldValue(typed, TextRange(typed.length))
        assertSame(value, Passphrase.spaced(value))
    }

    @Test
    fun `an IME's composing range is carried across what is replaced before it`() {
        val value = TextFieldValue("ab\r\ncd\nef", selection = TextRange(9), composition = TextRange(7, 9))
        val spaced = Passphrase.spaced(value)
        assertEquals("ab cd ef", spaced.text)
        assertEquals(TextRange(8), spaced.selection)
        assertEquals(TextRange(6, 8), spaced.composition)
    }
}
