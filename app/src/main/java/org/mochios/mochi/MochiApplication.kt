// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.mochi

import android.app.Application
import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.memory.MemoryCache
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.mochios.android.api.AnonymousAssetHttpClient
import org.mochios.android.api.AssetHttpClient
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.android.ui.components.AnonymousImageFetcherFactory
import org.mochios.android.ui.components.AnonymousImageKeyer
import org.mochios.android.ui.components.Latest
import org.mochios.android.ui.components.OwnedAddressMapper
import org.mochios.android.ui.components.OwnedInterceptor
import org.mochios.android.ui.components.imageFetcher
import org.mochios.android.ui.components.RelativeAssetUrlMapper
import org.mochios.android.ui.components.VideoFrameFetcher
import org.mochios.android.ui.components.VideoFrameKeyer
import org.mochios.android.ui.components.Versioning
import org.mochios.android.i18n.LanguageStore
import org.mochios.android.i18n.LocaleHelper
import org.mochios.android.i18n.PreferencesManager
import org.mochios.android.push.PushServiceWatchdog
import org.mochios.android.push.setupSettingsNotificationChannel
import org.mochios.android.update.UpdateChecker
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.calendars.notifications.setupCalendarsNotificationChannel
import org.mochios.chat.notifications.setupChatNotificationChannel
import org.mochios.crm.notifications.setupCrmsNotificationChannel
import org.mochios.feeds.notifications.setupFeedsNotificationChannel
import org.mochios.forums.notifications.setupForumsNotificationChannel
import org.mochios.people.notifications.setupPeopleNotificationChannel
import org.mochios.projects.notifications.setupProjectsNotificationChannel
import org.mochios.wikis.notifications.setupWikisNotificationChannel
import org.mochios.chess.notifications.setupChessNotificationChannel
import org.mochios.go.notifications.setupGoNotificationChannel
import org.mochios.words.notifications.setupWordsNotificationChannel
import org.mochios.market.notifications.setupMarketNotificationChannel
import org.mochios.staff.access.StaffAccessController
import org.mochios.staff.notifications.setupStaffNotificationChannel
import javax.inject.Inject

@HiltAndroidApp
class MochiApplication : Application(), SingletonImageLoader.Factory {

    @Inject lateinit var staffAccessController: StaffAccessController

    @Inject @AssetHttpClient lateinit var assetHttpClient: OkHttpClient

    @Inject @AnonymousAssetHttpClient lateinit var anonymousAssetHttpClient: OkHttpClient

    @Inject lateinit var sessionManager: SessionManager

    @Inject lateinit var preferencesManager: PreferencesManager

    @Inject lateinit var webSocket: MochiWebSocket

    /**
     * Coil loader authenticated like the API clients: attachment and avatar
     * routes are session-gated, and the default loader sends neither the cookie
     * nor the bearer token, so images 401.
     *
     * Concurrent requests for one URL share a single fetch: a forum thread shows
     * the same author's avatar many times at once, and each would otherwise go
     * to the network before the first had reached the disk cache.
     */
    @OptIn(ExperimentalCoilApi::class)
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            // Coil's own memory, which gives no image older than its copy's
            // latest answer: decodes end in any order, and an answer's own
            // load may be given up on before it writes the answer there.
            .memoryCache { Latest(MemoryCache.Builder().maxSizePercent(context).build()) }
            .components {
                // Mark a request for one of the app's own addresses, an
                // OwnedAddress, the only kind the asset client sends a
                // credential with: any String may be a peer's choice.
                add(OwnedInterceptor(sessionManager))
                // Note which answer for its copy each load read, for the
                // memory above.
                add(Versioning)
                // Expand server-relative addresses ("/people/<id>/-/avatar")
                // to absolute URLs, so call sites pass relative paths without
                // threading the server URL through; a String one goes without
                // a credential.
                add(OwnedAddressMapper(sessionManager))
                add(RelativeAssetUrlMapper(sessionManager))
                // Avatars live at addresses that do not change with them; the
                // strategy asks again once the server's max-age has passed, and
                // a server that fails the asking leaves the held image shown.
                add(imageFetcher { assetHttpClient })
                // Images in peer-written bodies: same caches, no credentials.
                add(AnonymousImageKeyer(sessionManager))
                add(AnonymousImageFetcherFactory(sessionManager) { anonymousAssetHttpClient })
                add(VideoFrameKeyer())
                add(VideoFrameFetcher.Factory(sessionManager) { assetHttpClient })
            }
            .build()

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrap(base, LanguageStore.get(base)))
    }

    override fun onCreate() {
        super.onCreate()
        AppContext.set(this)
        setupFeedsNotificationChannel(this)
        setupChatNotificationChannel(this)
        setupForumsNotificationChannel(this)
        setupProjectsNotificationChannel(this)
        setupCrmsNotificationChannel(this)
        setupPeopleNotificationChannel(this)
        setupWikisNotificationChannel(this)
        setupChessNotificationChannel(this)
        setupGoNotificationChannel(this)
        setupWordsNotificationChannel(this)
        setupMarketNotificationChannel(this)
        setupStaffNotificationChannel(this)
        setupCalendarsNotificationChannel(this)
        setupSettingsNotificationChannel(this)
        PushServiceWatchdog.schedule(this)
        UpdateChecker.schedule(this)
        // Shows and hides the Mochi Staff launcher alias as the bound
        // identity's staff role changes.
        staffAccessController.start(applicationScope)
        // Reads the account's preferences again each time the app comes back
        // to the foreground, so a change made on the web applies.
        preferencesManager.watch(ProcessLifecycleOwner.get().lifecycle, applicationScope)
        // Closes the screens' websockets while the app is in the background,
        // and opens them again as it returns.
        webSocket.watch(ProcessLifecycleOwner.get().lifecycle)
    }
}
