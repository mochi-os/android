// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImage
import coil3.compose.AsyncImageModelEqualityDelegate
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalAsyncImageModelEqualityDelegate
import coil3.compose.LocalPlatformContext
import coil3.compose.asPainter
import coil3.compose.useExistingImageAsPlaceholder
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.crossfade

/**
 * An [AsyncImage] of [model] drawn from the copy the image loader holds before
 * its server is asked about it ([HeldImage]). [onState] is told the states of
 * the image as its caller should take them: not the held load failing for want
 * of a copy, which is followed by a load that asks the server, nor that load
 * failing otherwise than by a refusal while a copy is drawn, which stays. A
 * caller told of an error shows something in the image's place: what the
 * image draws then is not its to rely on.
 *
 * @param configure Applied to each request, as to an [ImageRequest.Builder].
 */
@OptIn(ExperimentalCoilApi::class)
@Composable
fun HeldAsyncImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    contentScale: ContentScale = ContentScale.Fit,
    configure: ImageRequest.Builder.() -> Unit = {},
    onState: (AsyncImagePainter.State) -> Unit = {},
) {
    val held = rememberHeldImage(model)
    CompositionLocalProvider(LocalAsyncImageModelEqualityDelegate provides phases) {
        AsyncImage(
            model = held.request(configure),
            contentDescription = contentDescription,
            modifier = modifier,
            alignment = alignment,
            contentScale = contentScale,
            onState = { state -> held.settle(state)?.let(onState) },
        )
    }
}

/**
 * An image drawn from the copy the image loader holds before its server is
 * asked about it. An avatar's address does not change with it, so its server
 * gives it a short lifetime; a copy past it is still drawn at once, and
 * replaced only if the server answers with another.
 *
 * The first load asks for the held copy alone, whatever its age, and draws it.
 * Only when that copy had outlived its lifetime
 * ([RevalidatingCacheStrategy.Reading.stale], or
 * [RevalidatingCacheStrategy.overdue] for one drawn from memory), or there was
 * none, does a second load ask the server, with the held copy drawn until the
 * answer replaces it: an answer that is the same image changes nothing seen,
 * and another fades in over it. A refusal fails the second load, and the copy
 * drawn from memory goes with it; any other failure leaves the copy drawn.
 *
 * Hand [request] to an [AsyncImage] as its model, under [phases], and each of
 * its states to [settle]; [HeldAsyncImage] does.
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

    /** What the held load found of the copy it drew. */
    private val reading = RevalidatingCacheStrategy.Reading()

    /** What the held load drew, drawn on if the server cannot be asked. */
    private var kept: SuccessResult? = null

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
            // there, and stays drawn until the answer comes. Drawn from
            // memory, it is the placeholder the answer fades in over, not
            // one faded out beneath it. A load that fails draws it still
            // (see settle).
            builder.memoryCachePolicy(CachePolicy.WRITE_ONLY)
            builder.useExistingImageAsPlaceholder(true)
            kept?.let { result ->
                result.memoryCacheKey?.let { key -> builder.placeholderMemoryCacheKey(key) }
                builder.error(result.image)
            }
        } else {
            builder.networkCachePolicy(CachePolicy.DISABLED)
            builder.fetcherCoroutineContext(loader.defaults.fetcherCoroutineContext + reading)
            builder.crossfade(false)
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
                    kept = state.result
                    val overdue = RevalidatingCacheStrategy.overdue(copy(state.result))
                    if (reading.stale || overdue) asking = true
                    // A stale copy its server has answered for since it was
                    // read may be older than the answer: decoded after the
                    // answer reached memory, it replaced the answer there for
                    // every view, and this one's asking load, which would put
                    // the answer back, may never run. It is let go of, so
                    // the next view reads the answer from disk.
                    if (reading.stale && !overdue) forget(state.result)
                }
                else -> Unit
            }
            return state
        }
        if (state !is AsyncImagePainter.State.Error) return state
        // A refusal draws nothing: the error image the request carries is
        // the copy refused.
        if (RevalidatingCacheStrategy.refusal(state.result.throwable)) {
            kept?.memoryCacheKey?.let { key -> loader.memoryCache?.remove(key) }
            return AsyncImagePainter.State.Error(null, state.result)
        }
        // Any other failure says nothing of the copy, which stays drawn, as
        // one held on disk does when its server fails ([StaleIfError]): one
        // drawn from memory may have no copy on disk for the server's failure
        // to be covered by. The copy is left due, so the next view asks again.
        val result = kept ?: return state
        return AsyncImagePainter.State.Success(state.painter ?: result.image.asPainter(context), result)
    }

    /** Removes [result]'s image from memory, if memory still holds it rather than another written since. */
    private fun forget(result: SuccessResult) {
        val cache = loader.memoryCache ?: return
        val key = result.memoryCacheKey ?: return
        if (cache[key]?.image === result.image) cache.remove(key)
    }
}

/**
 * The disk cache key of the copy [result] drew. One kept in memory from an
 * answer the loader could not store names none of its own; it is the
 * request's, which the strategy keys the copy by: the one the request names,
 * or else its address, which its memory key is.
 */
internal fun copy(result: SuccessResult): String? =
    result.diskCacheKey ?: result.request.diskCacheKey ?: result.memoryCacheKey?.key

/** A [HeldImage] for [model], begun again when the image loader would load another image. */
@Composable
internal fun rememberHeldImage(model: Any?): HeldImage {
    val context = LocalPlatformContext.current
    val loader = SingletonImageLoader.get(context)
    return remember(Model(model), loader) { HeldImage(model, context, loader) }
}

/**
 * [value], an image's model, as the image loader compares models to decide
 * whether to load again ([AsyncImageModelEqualityDelegate.Default]): two
 * requests built alike are the same model, though a crossfade each builds
 * anew makes them unequal.
 */
@OptIn(ExperimentalCoilApi::class)
internal class Model(private val value: Any?) {
    override fun equals(other: Any?): Boolean =
        other is Model && AsyncImageModelEqualityDelegate.Default.equals(value, other.value)

    override fun hashCode(): Int = AsyncImageModelEqualityDelegate.Default.hashCode(value)
}

/**
 * Model equality for a [HeldImage]'s image: the loader's own, with the held
 * load and the one asking the server told apart. The loader's own sees only
 * what names the image, so the second would never start.
 */
@OptIn(ExperimentalCoilApi::class)
internal val phases = object : AsyncImageModelEqualityDelegate {
    override fun equals(self: Any?, other: Any?): Boolean =
        AsyncImageModelEqualityDelegate.Default.equals(self, other) && held(self) == held(other)

    override fun hashCode(self: Any?): Int =
        31 * AsyncImageModelEqualityDelegate.Default.hashCode(self) + held(self).hashCode()

    private fun held(model: Any?): Boolean =
        (model as? ImageRequest)?.fetcherCoroutineContext?.get(RevalidatingCacheStrategy.Reading) != null
}
