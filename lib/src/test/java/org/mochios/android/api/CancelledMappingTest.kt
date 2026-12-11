// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A cancellation is no failure to show. Mapped to [MochiError.Unknown], a
 * repository's `throw e.toMochiError()` turned a screen being left into an
 * error its own cancellation check could no longer tell apart, and the screen
 * showed it once gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CancelledMappingTest {

    @Test
    fun `a cancellation is thrown on, not mapped`() {
        val cancellation = CancellationException("left")
        val thrown = assertThrows(CancellationException::class.java) { cancellation.toMochiError() }
        assertSame("THE POINT: the cancellation itself, not an error made of it", cancellation, thrown)
    }

    @Test
    fun `a request mapped by its repository as the screen is left shows nothing`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var shown: MochiError? = null
        val screen = launch {
            try {
                // The repository's mapping, as every `throw e.toMochiError()` does it.
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } catch (e: Exception) {
                    throw e.toMochiError()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                shown = e.toMochiError()
            }
        }
        withTimeout(5_000) { started.await() }
        screen.cancelAndJoin()
        assertNull("THE POINT: the screen's cancellation check sees the cancellation, and shows nothing", shown)
    }
}
