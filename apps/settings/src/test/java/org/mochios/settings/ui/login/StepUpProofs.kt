// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.login

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import java.net.URLDecoder

/** Where a step-up's emailed code is verified. */
internal const val CODE_VERIFY = "settings/-/user/account/code/verify"

/**
 * [inner], with a step-up's emailed code answered by a proof named as the
 * code is, as the server answers a code the user typed. The code never
 * reaches [inner], so what a test records of its requests is unchanged.
 */
internal fun proving(inner: Dispatcher): Dispatcher = object : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path.orEmpty().substringBefore("?").removePrefix("/")
        if (path != CODE_VERIFY) return inner.dispatch(request)
        val code = URLDecoder.decode(request.body.readUtf8().substringAfter("code=").substringBefore("&"), "UTF-8")
        return MockResponse().setBody("""{"token": "$code"}""").setHeader("Content-Type", "application/json")
    }
}

/**
 * Prove the step-up this controller waits on with an emailed code, answered
 * with the proof [token] by the server its client asks ([proving]), and hand
 * the proof over, as the dialog does: the client then knows the server that
 * issued it, as a change carrying it must.
 */
internal fun StepUpController.prove(token: String) {
    val proof = runBlocking { withTimeout(5_000) { client.verifyEmail(token) } }.token
    onVerified(checkNotNull(proof) { "the server answered no proof" })
}
