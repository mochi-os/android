// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchTest {

    @Test
    fun `every item is attempted even when an early one fails`() = runBlocking {
        val attempted = mutableListOf<Int>()
        val ok = attemptAll(listOf(1, 2, 3, 4)) { item ->
            attempted.add(item)
            if (item == 1) throw IllegalStateException("consumed")
        }
        assertEquals(listOf(1, 2, 3, 4), attempted)
        assertFalse(ok)
    }

    @Test
    fun `a failure anywhere is reported`() = runBlocking {
        assertFalse(attemptAll(listOf(1, 2, 3)) { if (it == 3) throw IllegalStateException() })
        assertFalse(attemptAll(listOf(1, 2, 3)) { throw IllegalStateException() })
    }

    @Test
    fun `an all-clear run reports success`() = runBlocking {
        val attempted = mutableListOf<Int>()
        assertTrue(attemptAll(listOf(1, 2, 3)) { attempted.add(it) })
        assertEquals(listOf(1, 2, 3), attempted)
    }

    @Test
    fun `an empty batch succeeds without attempting anything`() = runBlocking {
        var calls = 0
        assertTrue(attemptAll(emptyList<Int>()) { calls++ })
        assertEquals(0, calls)
    }

    // A batch whose screen was left took the cancellation for one item
    // failing: it went on to the items after it and reported a failure.
    @Test
    fun `a batch cancelled part way attempts nothing after it and reports nothing`() = runBlocking {
        val attempted = mutableListOf<Int>()
        val started = CompletableDeferred<Unit>()
        var reported: Boolean? = null
        val batch = launch {
            reported = attemptAll(listOf(1, 2, 3)) { item ->
                attempted.add(item)
                if (item == 1) {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        withTimeout(5_000) { started.await() }
        batch.cancelAndJoin()
        assertEquals("THE POINT: nothing is attempted once the batch is cancelled", listOf(1), attempted)
        assertNull("nor is an outcome reported", reported)
    }

    /** Order matters: these calls mutate a shared list on the server. */
    @Test
    fun `items are attempted in order`() = runBlocking {
        val seen = mutableListOf<String>()
        attemptAll(listOf("a", "b", "c")) { seen.add(it) }
        assertEquals(listOf("a", "b", "c"), seen)
    }
}
