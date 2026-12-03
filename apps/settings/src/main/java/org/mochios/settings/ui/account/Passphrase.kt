// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.account

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.security.SecureRandom

/**
 * Passphrases for the data export. The bundle carries the account's private
 * keys and is attacked offline, so entropy is what matters: ten words from
 * this list (the web client's word list; the web joins them with hyphens)
 * is about 80 bits. The server refuses anything shorter than [MINIMUM] code
 * points.
 */
object Passphrase {
    const val MINIMUM = 12
    const val WORDS = 10

    val LIST: List<String> = listOf(
        "able", "acid", "aged", "also", "area", "army", "away", "baby",
        "back", "ball", "band", "bank", "base", "bath", "bear", "beat",
        "been", "bell", "best", "bird", "bite", "blue", "bold", "bolt",
        "bond", "bone", "book", "boot", "born", "both", "bowl", "burn",
        "calm", "came", "camp", "card", "care", "cart", "case", "cash",
        "cast", "cave", "chef", "chip", "city", "clan", "clay", "clip",
        "coal", "coat", "code", "coil", "cold", "cone", "cook", "cool",
        "cord", "core", "corn", "cost", "cozy", "crop", "crow", "curl",
        "damp", "dare", "dark", "dart", "dash", "data", "dawn", "dear",
        "deck", "deep", "deer", "deny", "desk", "dial", "dirt", "disk",
        "dock", "dome", "done", "door", "down", "draw", "drum", "dusk",
        "dust", "earn", "ease", "east", "edge", "else", "emit", "even",
        "ever", "exam", "face", "fact", "fade", "fair", "fall", "farm",
        "fast", "fear", "felt", "file", "fill", "find", "fine", "fire",
        "firm", "fish", "fist", "flag", "flat", "flew", "flip", "flow",
        "foam", "fold", "folk", "fond", "font", "food", "fool", "fork",
        "form", "fort", "fowl", "free", "from", "fuel", "full", "fund",
        "gain", "game", "gate", "gave", "gaze", "gear", "glow", "glue",
        "gnat", "goal", "goat", "gold", "golf", "good", "grab", "gray",
        "grew", "grid", "grip", "grow", "gulf", "gust", "half", "hall",
        "halt", "hand", "hard", "harm", "harp", "hash", "hate", "haze",
        "head", "heal", "heap", "heat", "heel", "held", "helm", "help",
        "hero", "hide", "high", "hill", "hint", "hole", "holy", "home",
        "hood", "hook", "hope", "horn", "hose", "host", "hour", "huge",
        "hull", "hunt", "hurt", "icon", "idea", "inch", "into", "iris",
        "iron", "isle", "item", "jade", "jail", "jazz", "join", "joke",
        "jump", "just", "keen", "keep", "kelp", "kind", "king", "knot",
        "know", "lace", "lack", "lake", "lamp", "land", "lane", "last",
        "late", "lava", "lawn", "lead", "leaf", "lean", "leap", "left",
        "lend", "lens", "lift", "lime", "link", "lion", "list", "live",
        "load", "lock", "loft", "logo", "lone", "long", "look", "loop",
    )

    fun generate(random: SecureRandom = SecureRandom()): String =
        List(WORDS) { LIST[random.nextInt(LIST.size)] }.joinToString(" ")

    /** Whether [passphrase] meets the server's floor, counted in code points
     *  as the server counts it. */
    fun long(passphrase: String): Boolean =
        passphrase.codePointCount(0, passphrase.length) >= MINIMUM

    // Tab, then the line breaks: LF, vertical tab, form feed, CR, next line,
    // line separator and paragraph separator. The web client's set is the same.
    private const val BREAKS = "\t\n\u000B\u000C\r\u0085\u2028\u2029"

    /**
     * [value] with each line break, tab and CR LF pair made one space, and its
     * selection and composition carried across. The field wraps, but the
     * restore form is one line, where neither can be typed: the phrase sealed
     * is one that can be typed there. Every other character stays as typed, as
     * the restore takes the phrase as given, but for its ends: a no-break
     * space typed in the middle at both must match.
     */
    fun spaced(value: TextFieldValue): TextFieldValue {
        val text = value.text
        val out = StringBuilder(text.length)
        // Where each offset of the old text lands in the new.
        val offsets = IntArray(text.length + 1)
        var i = 0
        while (i < text.length) {
            offsets[i] = out.length
            if (text[i] == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
                offsets[i + 1] = out.length
                out.append(' ')
                i += 2
                continue
            }
            out.append(if (text[i] in BREAKS) ' ' else text[i])
            i++
        }
        offsets[text.length] = out.length
        if (out.contentEquals(text)) return value
        fun map(range: TextRange) = TextRange(offsets[range.start], offsets[range.end])
        return TextFieldValue(out.toString(), map(value.selection), value.composition?.let(::map))
    }

    /**
     * [request] asking the keyboard neither to learn what is typed nor to
     * suggest anything, for a field that stays plain text. A password
     * variation, even a visible one, would make Gboard's and Samsung
     * Keyboard's layouts Latin-only, so a phrase in another script could not
     * be typed, and would mark the field for a keyboard's password manager.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    fun unlearned(request: PlatformTextInputMethodRequest): PlatformTextInputMethodRequest =
        object : PlatformTextInputMethodRequest by request {
            override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
                val connection = request.createInputConnection(outAttributes)
                outAttributes.inputType = outAttributes.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                return connection
            }
        }
}
