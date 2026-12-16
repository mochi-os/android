// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.api

import android.util.Log
import kotlinx.coroutines.CancellationException
import org.mochios.android.R
import org.mochios.android.i18n.AppContext
import retrofit2.HttpException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed class MochiError : Exception() {
    data class NetworkError(override val cause: Throwable? = null) : MochiError()
    data class AuthError(override val message: String? = null, val errorCode: String? = null) : MochiError()
    data class ForbiddenError(override val message: String? = null, val errorCode: String? = null) : MochiError()
    data class NotFoundError(override val message: String? = null) : MochiError()
    data class ServerError(val code: Int, override val message: String? = null) : MochiError()
    /**
     * Any other refusal - a 400, a 409, a 429 - or a failure the client could
     * not place. [code] is the HTTP status where the server answered one, and
     * [errorCode] the error's code where the body carries one beside its
     * message, as core's own refusals do. [label] is an app's labelled
     * refusal's key (`errors.encryption_lost`), which a caller tells one
     * refusal apart by; an older core sends the message alone, and a caller
     * then falls back to the status.
     */
    data class Unknown(
        override val message: String? = null,
        val code: Int? = null,
        val errorCode: String? = null,
        val label: String? = null,
    ) : MochiError()
    /**
     * Client-side validation or local error that resolves to a string
     * resource, formatted with [arguments] where it takes any (`%1$s`, ...).
     */
    data class Local(val messageRes: Int, val arguments: List<String> = emptyList()) : MochiError()
}

/**
 * The error a screen shows for this failure. A cancellation is thrown on, not
 * mapped: it is no failure but its coroutine ending, its screen left or its
 * request replaced, and as [MochiError.Unknown] it would let a catch that maps
 * through here, or a repository's `throw e.toMochiError()`, show an error for
 * a request no screen waits on any more.
 */
fun Throwable.toMochiError(): MochiError {
    if (this is CancellationException) throw this
    return when (this) {
        is MochiError -> this
        is ApiException -> when (code) {
            401 -> MochiError.AuthError(apiError.message ?: apiError.error, apiError.error)
            403 -> MochiError.ForbiddenError(apiError.message ?: apiError.error, apiError.error)
            404 -> MochiError.NotFoundError(apiError.message ?: apiError.error)
            in 500..599 -> MochiError.ServerError(code, apiError.message ?: apiError.error)
            // `error` is a code only where a message comes with it; alone, it
            // is the message.
            else -> MochiError.Unknown(
                apiError.message ?: apiError.error,
                code,
                apiError.error.takeIf { apiError.message != null },
                apiError.label?.takeIf { label -> label.isNotEmpty() },
            )
        }
        is HttpException -> when (code()) {
            401 -> MochiError.AuthError()
            403 -> MochiError.ForbiddenError()
            404 -> MochiError.NotFoundError()
            // Don't pass message() — it's the raw HTTP reason phrase, not a
            // user-facing string. userMessage() renders a clean localised line.
            in 500..599 -> MochiError.ServerError(code())
            else -> MochiError.Unknown(code = code())
        }
        // Never sent: another server was chosen as a ceremony one server
        // began was finishing. Nothing is wrong with the connection, and
        // trying again begins it on the server chosen.
        is Pinned.Refused -> MochiError.Local(R.string.error_server_changed)
        is UnknownHostException -> MochiError.NetworkError(this)
        is SocketTimeoutException -> MochiError.NetworkError(this)
        is IOException -> MochiError.NetworkError(this)
        // A client-side fault: its message is a raw Java/Gson string and must
        // not reach the screen, so log it and surface the localised fallback.
        else -> {
            Log.w("MochiError", "Unmapped client-side error: ${this.javaClass.name}: $message", this)
            MochiError.Unknown()
        }
    }
}

/**
 * Server-supplied messages are returned as-is - the server localises them
 * through `respond_error`. Only the fallbacks come from the Android catalogue.
 */
fun MochiError.userMessage(): String {
    val ctx = AppContext.get()
    return when (this) {
        is MochiError.NetworkError -> ctx.getString(R.string.error_network)
        is MochiError.AuthError -> message ?: ctx.getString(R.string.error_authentication_required)
        is MochiError.ForbiddenError -> message ?: ctx.getString(R.string.error_access_denied)
        is MochiError.NotFoundError -> message ?: ctx.getString(R.string.error_not_found)
        // The server's own refusal (a 502 "Feed returned status 404") or, for
        // an unhandled failure, its translated "Server error" with what failed;
        // only a body without either gets the generic line.
        is MochiError.ServerError -> message ?: ctx.getString(R.string.error_server, code.toString())
        is MochiError.Unknown -> message ?: ctx.getString(R.string.error_unexpected)
        is MochiError.Local ->
            if (arguments.isEmpty()) ctx.getString(messageRes) else ctx.getString(messageRes, *arguments.toTypedArray())
    }
}

/**
 * The line for an action that failed: the server's own message when it sent
 * one, [userMessage] when the request never reached it (no connection, a
 * timeout, a local check), and otherwise [fallback], which names the action -
 * "Failed to make move" says more than a bare "Not found" or "Server error".
 */
fun MochiError.messageOrFallback(fallback: String): String = when (this) {
    is MochiError.NetworkError, is MochiError.Local -> userMessage()
    else -> message?.takeIf { it.isNotBlank() } ?: fallback
}
