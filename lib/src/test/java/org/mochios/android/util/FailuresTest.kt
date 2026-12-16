// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import android.util.Log
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.ApiError
import org.mochios.android.api.ApiException
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * [Failures.log] writes a failed request's kind, never its message: a
 * connection failure's message names the user's server, which stays out of
 * a release log. Only a debug build's own level holds the message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FailuresTest {

    @Before
    fun begin() {
        ShadowLog.reset()
    }

    @Test
    fun `a failed request is logged by its kind, the host only at the debug level`() {
        Failures.log("MochiPush", "Drain", UnknownHostException("Unable to resolve host \"mochi.example\""))
        val logged = ShadowLog.getLogsForTag("MochiPush")
        val released = logged.filter { entry -> entry.type >= Log.INFO }
        assertEquals(listOf("Drain failed: UnknownHostException"), released.map { entry -> entry.msg })
        assertTrue("THE POINT", released.none { entry -> entry.msg.contains("mochi.example") || entry.throwable != null })
        assertTrue(logged.filter { entry -> entry.type < Log.INFO }.all { entry -> entry.type == Log.DEBUG })
    }

    @Test
    fun `a refusal is logged with its status`() {
        Failures.log("MochiPush", "markRead", ApiException(404, ApiError("not_found", "No notification at mochi.example")))
        val released = ShadowLog.getLogsForTag("MochiPush").filter { entry -> entry.type >= Log.INFO }
        assertEquals(listOf("markRead failed: ApiException 404"), released.map { entry -> entry.msg })
    }
}
