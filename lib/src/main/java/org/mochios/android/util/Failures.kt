// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import android.util.Log
import org.mochios.android.BuildConfig
import org.mochios.android.api.ApiException
import retrofit2.HttpException

/**
 * Logging of a request to the user's server, or a file of theirs, that
 * failed. The platform's and the HTTP client's connection failures name the
 * server's host, its address and port, and for a timeout the phone's own
 * address, in their messages and stack traces, as a file's failures name its
 * path; which server the user is on and what their files are called stay out
 * of a release log, so a release writes the fixed text, the exception's kind
 * and any HTTP status, and only a debug build the message and the stack.
 */
object Failures {

    /**
     * Log that [what] failed with [failure], in [tag]: see [Failures].
     * [status] is the HTTP status of a failure of the caller's own kind, which
     * this cannot read.
     */
    fun log(tag: String, what: String, failure: Throwable, status: Int? = null) {
        Log.w(tag, "$what failed: ${kind(failure, status)}")
        if (BuildConfig.DEBUG) Log.d(tag, "$what failed: ${failure.message}", failure)
    }

    /** [failure]'s class, with the HTTP status an answer refused it with. */
    internal fun kind(failure: Throwable, given: Int? = null): String {
        val status = given ?: when (failure) {
            is ApiException -> failure.code
            is HttpException -> failure.code()
            else -> null
        }
        val name = failure.javaClass.simpleName.ifEmpty { failure.javaClass.name }
        return if (status == null) name else "$name $status"
    }
}
