// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.
package org.mochios.android.util

import java.security.SecureRandom

/**
 * The id a create is sent under, for a server that answers a repeat of an id
 * with what the first made. A send whose answer was lost has most likely been
 * made, so sending the same content again reuses its id and finds it, rather
 * than making it twice. Different content, the draft edited or another one
 * written, is a new send with an id of its own.
 *
 * [content] describes what is sent, the same text for the same send: files by
 * their uri. [done] forgets the id once the send is known to have gone
 * through. The web client's useResend keeps the same rule.
 */
class Resend {
    private val pending = mutableMapOf<String, String>()

    /**
     * [known] says whether the screen already shows what an id names: then the
     * first send went through, though its answer was lost, and the same
     * content sent now is a new send, made with an id of its own.
     */
    @Synchronized
    fun id(content: String, known: (String) -> Boolean = { false }): String {
        val held = pending[content]
        if (held != null && !known(held)) return held
        return mintId().also { pending[content] = it }
    }

    @Synchronized
    fun done(content: String) {
        pending.remove(content)
    }

    companion object {
        private val random = SecureRandom()
        private const val HEX = "0123456789abcdef"

        /** A new id in the shape servers accept from a client: 32 lowercase hex digits. */
        fun mintId(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            val out = StringBuilder(32)
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                out.append(HEX[value shr 4]).append(HEX[value and 0x0f])
            }
            return out.toString()
        }
    }
}
