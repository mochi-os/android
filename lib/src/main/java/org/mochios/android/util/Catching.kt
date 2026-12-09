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
