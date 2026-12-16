// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The board writes [Turns] holds: one container's in order, others beside them, none past an account change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TurnsTest {

    private val generation = AtomicInteger()
    private val turns = Turns { generation.get() }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `a container's writes go one at a time in the order made, beside another container's`() {
        val sent = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        turns.queue("a") {
            sent += "a1"
            release.await()
            sent += "a1 answered"
        }
        turns.queue("a") { sent += "a2" }
        turns.queue("b") { sent += "b1" }
        until { "b1" in sent }
        assertEquals("THE POINT: the second waits for the first's answer", listOf("a1", "b1"), sent)
        release.complete(Unit)
        until { "a2" in sent }
        assertEquals(listOf("a1", "b1", "a1 answered", "a2"), sent)
    }

    @Test
    fun `a write whose turn comes after another account signs in is dropped, and the next is sent`() {
        val sent = mutableListOf<String>()
        val dropped = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        turns.queue("a", dropped = { dropped += "first" }) {
            sent += "first"
            release.await()
        }
        turns.queue("a", dropped = { dropped += "second" }) { sent += "second" }
        until { sent == listOf("first") }
        generation.incrementAndGet()
        release.complete(Unit)
        until { dropped.isNotEmpty() }
        assertEquals(listOf("first"), sent)
        assertEquals("THE POINT: made as the last account, not sent as the next", listOf("second"), dropped)
        turns.queue("a", dropped = { dropped += "third" }) { sent += "third" }
        until { sent.size == 2 }
        assertEquals(listOf("first", "third"), sent)
    }
}
