// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import coil3.intercept.Interceptor
import coil3.map.Mapper
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageResult
import coil3.request.Options
import org.mochios.android.api.OWNED
import org.mochios.android.api.OwnedAddress
import org.mochios.android.api.owned
import org.mochios.android.auth.SessionManager

/**
 * Coil [Mapper] expanding a server-relative address held as a plain `String`
 * into an absolute URL on the session server. It is fetched without a
 * credential, as every `String` is; resolved here, it cannot be read as a
 * path on the device instead. Anything else returns null, meaning "not mine -
 * pass through unchanged".
 */
class RelativeAssetUrlMapper(
    private val sessionManager: SessionManager,
) : Mapper<String, String> {

    override fun map(data: String, options: Options): String? {
        if (!owned(data)) return null
        val base = sessionManager.server.value.trimEnd('/')
        return if (base.isBlank()) null else "$base$data"
    }
}

/** Coil [Mapper] expanding one of the app's own addresses into an absolute URL on the session server. */
class OwnedAddressMapper(
    private val sessionManager: SessionManager,
) : Mapper<OwnedAddress, String> {

    override fun map(data: OwnedAddress, options: Options): String? {
        val base = sessionManager.server.value.trimEnd('/')
        return if (base.isBlank()) null else base + data.address
    }
}

/**
 * Marks an image request for one of the app's own addresses, an
 * [OwnedAddress], with [OWNED] before [OwnedAddressMapper] makes it absolute,
 * so the asset client sends it a credential. Any other request goes without,
 * a server-relative `String` included: only the type says an address is the
 * app's own. The two are cached apart, so an absolute URL naming the same
 * file is never answered with what a credential fetched, nor an own address
 * with what an anonymous request was given.
 *
 * What a credential fetched is cached under the account the session signs in
 * ([SessionManager.account]) as well as the address, and the mark names that
 * account, so the credential goes with it only while that account is signed
 * in: the caches are cleared when the account changes, and a load in flight
 * across the change stores nothing of what it fetched once the change is
 * made, on disk or in memory ([RevalidatingCacheStrategy.generation]). While
 * no account is known,
 * what is fetched is not cached at all: sessions whose account is unknown
 * cannot be told apart. The disk cache is cleared on sign-out too, so the
 * server-relative key cannot answer for another server. One of the app's own
 * clips ([VideoFrame]) is given the account in the same way.
 */
class OwnedInterceptor(
    private val sessionManager: SessionManager,
) : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val account = sessionManager.account.value
        when (val data = chain.request.data) {
            is OwnedAddress -> {
                val headers = NetworkHeaders.Builder(chain.request.httpHeaders).set(OWNED, account.orEmpty()).build()
                val request = chain.request.newBuilder().httpHeaders(headers)
                if (account == null) {
                    request.memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
                } else {
                    request.memoryCacheKeyExtra(OWNED, account).diskCacheKey(ownedKey(account, data.address))
                }
                return chain.withRequest(request.build()).proceed()
            }
            is VideoFrame -> if (data.owned) return chain.withRequest(chain.request.newBuilder().data(data.under(account)).build()).proceed()
        }
        return chain.proceed()
    }
}

/** The disk cache key for [address], one of the app's own, fetched with [account]'s credential. */
internal fun ownedKey(account: String, address: String): String = "$OWNED $account $address"
