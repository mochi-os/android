// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * An FCM registration cancelled as its token is minted is cancelled, not
 * failed: reported as [FcmRegistrar.Outcome.FAILED], its caller, cancelled
 * too, went on to UnifiedPush and started the push service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RegistrationCancelTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun begin() = RegistrationStore(context).clear()

    @After
    fun end() = RegistrationStore(context).clear()

    @Test
    fun `a registration cancelled as its token is minted ends cancelled, with no outcome`() {
        val minting = CompletableDeferred<Unit>()
        var outcome: FcmRegistrar.Outcome? = null
        var ended: Throwable? = null
        runBlocking {
            val registering = launch(Dispatchers.IO) {
                try {
                    outcome = FcmRegistrar.registerWith(
                        context,
                        OkHttpClient(),
                        "http://127.0.0.1:1",
                        "installation",
                        identity = "A",
                        token = {
                            minting.complete(Unit)
                            awaitCancellation()
                        },
                        device = { "device-0001" },
                        accepted = { },
                        keys = { FcmKeys.Public("auth", "key") },
                    )
                } catch (e: CancellationException) {
                    ended = e
                    throw e
                }
            }
            withTimeout(5_000) { minting.await() }
            registering.cancelAndJoin()
        }
        assertNull("THE POINT: no outcome, FAILED least of all", outcome)
        assertTrue("the cancellation reaches the caller", ended is CancellationException)
    }
}
