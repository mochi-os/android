// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import kotlinx.coroutines.CancellationException

/**
 * [block]'s answer as a [Result], as [runCatching] gives it, except a
 * cancellation, which is thrown on: captured, it would let a coroutine
 * cancelled inside [block], its screen left or its scope cancelled, carry on
 * past it as though the block had only failed. For a block that suspends;
 * [runCatching] stays for one that does not.
 */
inline fun <T> catching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}

/**
 * [catching] for a block whose Errors must not be taken for its failure: an
 * Exception is captured, and an Error, a fault of the process rather than of
 * the request, is thrown on, as a cancellation is.
 */
inline fun <T> attempt(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
