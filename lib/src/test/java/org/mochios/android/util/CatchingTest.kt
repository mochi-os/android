// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [catching] answers as runCatching does, except that a cancellation goes
 * on to cancel: a coroutine cancelled inside the block must not carry on past
 * it as though the block had only failed.
 */
class CatchingTest {

    @Test
    fun `a block's answer is its success`() {
        val result = catching { 42 }
        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun `a failure is captured as runCatching captures it`() {
        val failure = IllegalStateException("refused")
        val result = catching { throw failure }
        assertTrue(result.isFailure)
        assertSame(failure, result.exceptionOrNull())
    }

    @Test
    fun `a cancellation thrown in the block is thrown on, not captured`() {
        val cancellation = CancellationException("left")
        val thrown = assertThrows(CancellationException::class.java) { catching<Unit> { throw cancellation } }
        assertSame(cancellation, thrown)
    }

    // A best-effort read's Error - out of memory, a class that would not
    // load - was taken for the read failing, and the screen went on as
    // though it had only had no answer.
    @Test
    fun `an Error is thrown on by an attempt, not captured`() {
        val error = Error("broken")
        val thrown = assertThrows(Error::class.java) { attempt<Unit> { throw error } }
        assertSame("THE POINT: the Error itself, not a failed result", error, thrown)
    }

    @Test
    fun `a cancellation is thrown on by an attempt`() {
        val cancellation = CancellationException("left")
        assertSame(cancellation, assertThrows(CancellationException::class.java) { attempt<Unit> { throw cancellation } })
    }

    @Test
    fun `a coroutine cancelled inside the block goes no further`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var after = false
        val job = launch {
            catching {
                started.complete(Unit)
                awaitCancellation()
            }
            after = true
        }
        withTimeout(5_000) { started.await() }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse("THE POINT: nothing runs after the cancelled block", after)
    }
}
