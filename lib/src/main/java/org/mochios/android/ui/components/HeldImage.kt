// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.useExistingImageAsPlaceholder
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest

/**
 * An image drawn from the copy the image loader holds before its server is
 * asked about it. An avatar's address does not change with it, so its server
 * gives it a short lifetime; a copy past it is still drawn at once, and
 * replaced only if the server answers with another.
 *
 * The first load asks for the held copy alone, whatever its age, and draws it.
 * Only when that copy had outlived its lifetime
 * ([RevalidatingCacheStrategy.overdue]), or there was none, does a second load
 * ask the server, with the held copy drawn until the answer replaces it. A
 * refusal fails the second load, and the copy drawn from memory goes with it.
 *
 * Hand [request] to an [coil3.compose.AsyncImage] as its model, and each of its
 * states to [settle].
 */
@Stable
class HeldImage internal constructor(
    private val model: Any?,
    private val context: PlatformContext,
    private val loader: ImageLoader,
) {
    /** Whether the load that may ask the server runs; with no model there is nothing to hold. */
    internal var asking by mutableStateOf(model == null)
        private set

    /** The memory cache entry the held copy was drawn from. */
    private var drawn: MemoryCache.Key? = null

    /**
     * The request for the load now due, built on [model] (data, or an
     * [ImageRequest]) and [configure].
     */
    @OptIn(ExperimentalCoilApi::class)
    fun request(configure: ImageRequest.Builder.() -> Unit = {}): ImageRequest {
        val builder = (model as? ImageRequest)?.newBuilder() ?: ImageRequest.Builder(context).data(model)
        builder.configure()
        if (asking) {
            // The held copy may be what memory holds: the answer replaces it
            // there, and stays drawn until the answer comes.
            builder.memoryCachePolicy(CachePolicy.WRITE_ONLY)
            builder.useExistingImageAsPlaceholder(true)
        } else {
            builder.networkCachePolicy(CachePolicy.DISABLED)
            builder.extras[RevalidatingCacheStrategy.HELD] = true
        }
        return builder.build()
    }

    /**
     * [state] as the caller should take it, or null for one it should not see:
     * the held load failing says only that there is no copy to draw.
     */
    fun settle(state: AsyncImagePainter.State): AsyncImagePainter.State? {
        if (!asking) {
            when (state) {
                is AsyncImagePainter.State.Error -> {
                    asking = true
                    return null
                }
                is AsyncImagePainter.State.Success -> {
                    drawn = state.result.memoryCacheKey
                    if (RevalidatingCacheStrategy.overdue(state.result.diskCacheKey)) asking = true
                }
                else -> Unit
            }
            return state
        }
        if (state is AsyncImagePainter.State.Error) drawn?.let { key -> loader.memoryCache?.remove(key) }
        return state
    }
}

/** A [HeldImage] for [model], begun again when the model changes. */
@Composable
fun rememberHeldImage(model: Any?): HeldImage {
    val context = LocalPlatformContext.current
    val loader = SingletonImageLoader.get(context)
    return remember(model, loader) { HeldImage(model, context, loader) }
}
