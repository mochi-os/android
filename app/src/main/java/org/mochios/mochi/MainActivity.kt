// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.mochi

import android.content.ComponentName
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.OAuthReturnKind
import org.mochios.android.auth.oauthReturnKind
import org.mochios.android.auth.shouldAcceptOAuthReturn
import org.mochios.android.util.Failures
import org.mochios.android.util.entityDeepLink
import org.mochios.android.util.followLink
import org.mochios.android.util.forwardedIntent
import org.mochios.android.util.linkParts
import org.mochios.android.util.plain
import org.mochios.android.util.segment
import org.mochios.android.util.uriName
import org.mochios.android.util.holds
import org.mochios.android.util.isAt
import org.mochios.android.util.openInPlace
import org.mochios.android.util.returnToRouter
import org.mochios.android.i18n.FormatProvider
import org.mochios.android.i18n.PreferencesManager
import org.mochios.android.push.NonceStore
import org.mochios.android.push.OemBackgroundHintDialog
import org.mochios.android.push.PushTransport
import org.mochios.android.push.RequestNotificationPermission
import org.mochios.android.launcher.launcherComponentFor
import org.mochios.android.launcher.launcherEnabled
import org.mochios.android.launcher.openInApp
import org.mochios.android.sync.CalendarsSync
import org.mochios.android.sync.ContactsSync
import org.mochios.android.ui.AppBootstrapHost
import org.mochios.android.ui.AppBootstrapViewModel
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.theme.MochiTheme
import org.mochios.android.R as MochiR
import org.mochios.android.update.UpdateInstaller
import org.mochios.chat.navigation.ChatApp
import org.mochios.calendars.navigation.CalendarsApp
import org.mochios.calendars.navigation.calendarsNavGraph
import org.mochios.chat.navigation.chatNavGraph
import org.mochios.crm.navigation.CrmsApp
import org.mochios.crm.navigation.crmsNavGraph
import org.mochios.feeds.navigation.FeedsApp
import org.mochios.feeds.navigation.feedsNavGraph
import org.mochios.forums.navigation.ForumsApp
import org.mochios.forums.navigation.forumsNavGraph
import org.mochios.people.navigation.PeopleApp
import org.mochios.people.navigation.peopleNavGraph
import org.mochios.wikis.navigation.WikisApp
import org.mochios.wikis.navigation.leaveEditors
import org.mochios.wikis.navigation.openWikis
import org.mochios.wikis.navigation.wikisNavGraph
import org.mochios.chess.navigation.ChessApp
import org.mochios.chess.navigation.chessNavGraph
import org.mochios.go.navigation.GoApp
import org.mochios.go.navigation.goNavGraph
import org.mochios.words.navigation.WordsApp
import org.mochios.words.navigation.wordsNavGraph
import org.mochios.market.navigation.MarketApp
import org.mochios.market.navigation.marketNavGraph
import org.mochios.staff.navigation.StaffApp
import org.mochios.staff.navigation.staffNavGraph
import org.mochios.projects.navigation.ProjectsApp
import org.mochios.projects.navigation.projectsNavGraph
import org.mochios.settings.navigation.SettingsApp
import org.mochios.settings.navigation.settingsNavGraph
import org.mochios.home.navigation.HomeApp
import org.mochios.home.navigation.homeNavGraph
import javax.inject.Inject

/**
 * The shell activity. Every Mochi app has a subclass of this (Launchers.kt)
 * whose manifest entry names the app it hosts and gives it a task of its own,
 * and an instance renders that one app for its whole life. Only the home
 * grid's subclass is a launcher entry. The bare
 * MainActivity hosts nothing: it receives every `mochi:` URI and forwards the
 * launch to the owning app's class - see [onCreate].
 */
@AndroidEntryPoint
open class MainActivity : ComponentActivity() {

    @Inject lateinit var sessionManager: SessionManager
    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var okHttpClient: okhttp3.OkHttpClient
    @Inject lateinit var notificationsRepository: org.mochios.android.notifications.NotificationsRepository
    @Inject lateinit var webSocket: org.mochios.android.websocket.MochiWebSocket
    @Inject lateinit var oauthVerifyReturn: org.mochios.android.auth.OAuthVerifyReturn

    // The same instance AppBootstrapHost draws from: both take the activity's.
    private val bootstrap: AppBootstrapViewModel by viewModels()

    /** The app this instance hosts; null for one that only forwards. */
    private var app: String? = null

    // A deep link waiting for this instance's NavHost: a tapped notification, a
    // pinned shortcut, a checkout or Stripe return. Held per instance, not
    // process-wide - with a task per app, a shared slot navigates every live
    // Mochi task to the link, not just the one that received it.
    private val pendingLink = MutableStateFlow<String?>(null)

    /** A staged update to offer, set on every resume; null once answered. */
    private val pendingUpdate = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val hosted = targetAppOf(componentName)
        val target = resolveStartTargetApp(intent, savedInstanceState, hosted)
        // A launch for another app - a URI at the bare MainActivity, a
        // shortcut's hint, the upgrade relaunch through the default launcher
        // entry - is handed to that app's class, so it lands in that app's
        // task rather than drawing here.
        if (hosted == null || target != hosted) {
            forward(target)
            finish()
            return
        }
        app = hosted
        enableEdgeToEdge()
        // Once per launch: the intent outlives a rotation, a theme or language
        // change and a restore after process death, and handled again it would
        // reopen a shortcut's item, a spent Stripe return or a sign-in prompt.
        // A link a restore must not lose is persisted, and taken up below.
        if (savedInstanceState == null) handleMochiUri(intent)
        // Restore a deep link persisted across process death - the update
        // installer kills the process between a notification tap and the
        // relaunch. One for another app stays on disk for that app's launch.
        if (pendingLink.value == null) {
            lastActiveAppPrefs().getString(KEY_PENDING_DEEP_LINK, null)
                ?.takeIf { link -> appForLink(link).let { it == null || it == hosted } }
                ?.let { pendingLink.value = it }
        }
        setContent {
            val themeAnchors by sessionManager.themeAnchors.collectAsState(initial = null)
            val userPrefs by preferencesManager.preferences.collectAsState()
            MochiTheme(themeAnchors = themeAnchors, preferences = userPrefs) {
                FormatProvider(manager = preferencesManager) {
                    RequestNotificationPermission()
                    OemBackgroundHintDialog()
                    // A staged update is offered here, never handed to the
                    // installer unasked: on a Samsung with Auto Blocker on
                    // the installer is refused, so it has to be the user's
                    // move. "Later" and a tap outside decline this version.
                    val update by pendingUpdate.collectAsState()
                    update?.let { version ->
                        MochiAlertDialog(
                            onDismissRequest = {
                                UpdateInstaller.decline(this@MainActivity, version)
                                pendingUpdate.value = null
                            },
                            title = stringResource(MochiR.string.update_available),
                            text = stringResource(MochiR.string.about_version, version),
                            confirmText = stringResource(MochiR.string.update_install),
                            onConfirm = {
                                pendingUpdate.value = null
                                UpdateInstaller.install(this@MainActivity, version)
                            },
                            dismissText = stringResource(MochiR.string.update_later),
                        )
                    }
                    // Push is set up as a session is held, and again as its
                    // account is bound, which comes only later for a session
                    // kept before its identity was read.
                    LaunchedEffect(Unit) {
                        PushTransport.follow(sessionManager) {
                            Log.i(TAG, "PushTransport.configure starting")
                            PushTransport.configure(applicationContext, sessionManager, okHttpClient)
                            Log.i(TAG, "PushTransport.configure returned")
                        }
                    }
                    AppBootstrapHost(
                        appName = hosted,
                        oauthScheme = "mochi",
                        onLocaleChangeRequested = { recreate() },
                        prefetchApps = MOCHI_APPS,
                    ) { onLogout ->
                        // Log out is the home page's user menu, and settings signs
                        // out after closing the account; both route through here,
                        // so one confirmation dialog covers them.
                        var showLogoutConfirm by remember { mutableStateOf(false) }
                        val requestLogout: () -> Unit = { showLogoutConfirm = true }
                        val navController = rememberNavController()
                        val link by pendingLink.collectAsState()
                        LaunchedEffect(link) {
                            val target = link ?: return@LaunchedEffect
                            navigateToLink(navController, target)
                            pendingLink.value = null
                            clearPersistedDeepLink()
                        }
                        val openNotifications: () -> Unit = {
                            navController.navigate(SettingsApp.NOTIFICATIONS) { launchSingleTop = true }
                        }
                        NavHost(navController = navController, startDestination = startDestinationFor(hosted)) {
                            homeNavGraph(
                                onOpenNotifications = openNotifications,
                                onLogout = requestLogout,
                                onOpenLink = { link -> openNotificationLink(navController, link) },
                                onManageCategories = {
                                    navController.navigate(SettingsApp.NOTIFICATION_PREFS) { launchSingleTop = true }
                                },
                            )
                            feedsNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            chatNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            forumsNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            projectsNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                            )
                            crmsNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                            )
                            peopleNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            settingsNavGraph(
                                navController,
                                onLogout = requestLogout,
                                onOpenLink = { link -> openNotificationLink(navController, link) },
                            )
                            wikisNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                            )
                            chessNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            goNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            wordsNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                            marketNavGraph(navController, onOpenNotifications = openNotifications)
                            staffNavGraph(navController, onOpenNotifications = openNotifications)
                            calendarsNavGraph(
                                navController,
                                onOpenNotifications = openNotifications,
                                onOpenLink = { link -> navigateToLink(navController, link) },
                            )
                        }

                        if (showLogoutConfirm) {
                            MochiAlertDialog(
                                onDismissRequest = { showLogoutConfirm = false },
                                title = stringResource(MochiR.string.common_logout),
                                text = stringResource(MochiR.string.common_logout_confirm_message),
                                confirmText = stringResource(MochiR.string.common_logout),
                                onConfirm = {
                                    showLogoutConfirm = false
                                    onLogout()
                                },
                                destructive = true,
                                dismissText = stringResource(MochiR.string.common_cancel),
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTop delivers only this class's own intents here, so the app
        // never changes; the URI may carry a deep link, a return or a prompt.
        handleMochiUri(intent)
    }

    /**
     * A tapped sign-in prompt, `mochi:reauth?account=<identity>&nonce=<nonce>`,
     * names the account whose session is dead; the app leads to signing that
     * account in. The activity is exported, so any app can send the URI: it
     * is acted on only with the nonce the prompt was posted with, and only
     * once.
     */
    private fun applyReauth(account: String?, nonce: String?) {
        if (account.isNullOrBlank()) return
        if (!NonceStore(this).consume(nonce)) {
            Log.w(TAG, "Ignoring mochi:reauth with no outstanding nonce")
            return
        }
        bootstrap.reauthenticate(account)
    }

    /**
     * The app a launcher class hosts, from the `org.mochios.targetApp`
     * meta-data on its manifest entry; null for the bare MainActivity.
     */
    private fun targetAppOf(component: ComponentName?): String? {
        component ?: return null
        return try {
            val info = packageManager.getActivityInfo(component, PackageManager.GET_META_DATA)
            info.metaData?.getString(META_TARGET_APP)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    /**
     * Which app this launch is for. A shortcut's [EXTRA_APP_HINT] or a `mochi:`
     * URI names it; otherwise the class's own app. After an in-place upgrade
     * the installer's Open button relaunches through the default launcher
     * entry whatever was active, so when the running versionName differs from
     * the last cold start's, a launch at that entry prefers the app saved by
     * [onPause]. Only that entry, and only without [Intent.getSourceBounds]:
     * a launcher sets the tapped icon's bounds, `getLaunchIntentForPackage`
     * never does, so a real tap on any icon, the default app's included, opens
     * its own app. A launch naming no app goes to the last active one, then to
     * the default.
     */
    private fun resolveStartTargetApp(intent: Intent?, savedInstanceState: Bundle?, hosted: String?): String {
        // Configuration changes / process death restores: this class is
        // already the right one, and Compose rehydrates.
        if (savedInstanceState != null && hosted != null) return hosted
        val hinted = intent?.getStringExtra(EXTRA_APP_HINT) ?: appForUri(intent)
        val prefs = lastActiveAppPrefs()
        if (hinted == null && hosted != null) {
            val current = try {
                packageManager.getPackageInfo(packageName, 0).versionName
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            val lastSeen = prefs.getString(KEY_LAST_SEEN_VERSION, null)
            // Record what we're running now for the next cold start to compare against.
            if (current != null) prefs.edit().putString(KEY_LAST_SEEN_VERSION, current).apply()
            val upgraded = lastSeen != null && current != null && lastSeen != current
            val saved = prefs.getString(KEY_PENDING_DEEP_LINK, null)?.let(::appForLink)
                ?: prefs.getString(KEY_LAST_ACTIVE_APP, null)
            val installerOpen = hosted == DEFAULT_APP && intent?.sourceBounds == null
            if (upgraded && saved != null && installerOpen) {
                Log.i(TAG, "Upgrade relaunch ($lastSeen -> $current); restoring $saved over $hosted")
                return saved
            }
            return hosted
        }
        return hinted ?: hosted ?: prefs.getString(KEY_LAST_ACTIVE_APP, null) ?: DEFAULT_APP
    }

    /**
     * The app a `mochi:` URI belongs to, when the URI says: a notification's
     * link starts with its app, and the market checkout return is the
     * market's. OAuth returns and bare entity URIs name none. Only an app with
     * a launcher class counts.
     */
    private fun appForUri(intent: Intent?): String? {
        val uri = intent?.data ?: return null
        if (uri.scheme != "mochi") return null
        val link = when {
            !uri.isHierarchical -> {
                val ssp = uri.encodedSchemeSpecificPart ?: return null
                val q = ssp.indexOf('?')
                if ((if (q >= 0) ssp.substring(0, q) else ssp) != "notification") return null
                parseOpaqueQuery(if (q >= 0) ssp.substring(q + 1) else "")["link"]
            }
            uri.authority == "notification" -> uri.getQueryParameter("link")
            uri.authority == "market" -> return "market"
            else -> null
        } ?: return null
        return appForLink(link)
    }

    /** The app a deep link path such as `/feeds/<id>` belongs to, when it has a launcher class. */
    private fun appForLink(link: String): String? {
        val app = link.trimStart('/').substringBefore('/').substringBefore('?').lowercase()
        return app.takeIf { it.isNotEmpty() && launcherComponentFor(this, it) != null }
    }

    /**
     * Hand this launch to [app]'s own class, so it lands in that app's task.
     * The data and flags go across, and the receiver handles its URI once; of
     * the extras only the app hint the receiver routes by, since this
     * activity is exported and any app's extras arrive with it
     * ([forwardedIntent]). Flags that would give the receiver a throwaway
     * task or history entry are dropped; a caller's launcher-style flags
     * (clear top, clear task) are kept, as they were meant for the app. An
     * app whose class cannot be started - none at all, or Staff's switched
     * off until its access check passes - is handed to home instead, named as
     * the one meant so that home does not hand a link of that app straight
     * back.
     */
    private fun forward(app: String) {
        val open = if (launcherEnabled(this, app)) app else DEFAULT_APP
        val component = launcherComponentFor(this, open) ?: return
        val received = intent ?: Intent(Intent.ACTION_MAIN)
        val forwarded = forwardedIntent(received, component)
        val hint = if (open != app) open else received.getStringExtra(EXTRA_APP_HINT)
        if (hint != null) forwarded.putExtra(EXTRA_APP_HINT, hint)
        val dropped = Intent.FLAG_ACTIVITY_NO_HISTORY or
            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_FORWARD_RESULT
        forwarded.flags = (forwarded.flags and dropped.inv()) or Intent.FLAG_ACTIVITY_NEW_TASK
        // The URI's name only: its query carries codes, nonces and ids.
        Log.i(TAG, "Forwarding ${intent?.data?.let(::uriName) ?: intent?.action} to $open")
        try {
            startActivity(forwarded)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Could not forward to $open: ${e.message}")
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not forward to $open: ${e.message}")
        }
    }

    override fun onPause() {
        super.onPause()
        // Remember the active app so the post-install relaunch, and a URI
        // that names no app, can land the user back here. Saved on every
        // pause so a notification deep link / OAuth return / install prompt
        // that follows still preserves the right app.
        app?.let {
            lastActiveAppPrefs().edit().putString(KEY_LAST_ACTIVE_APP, it).apply()
        }
    }

    private fun lastActiveAppPrefs() =
        getSharedPreferences("mochi_main_activity", MODE_PRIVATE)

    private fun clearPersistedDeepLink() {
        lastActiveAppPrefs().edit().remove(KEY_PENDING_DEEP_LINK).apply()
    }

    override fun onResume() {
        super.onResume()
        // When the daily worker has staged a newer APK in cacheDir/updates/,
        // offer it; the dialog in setContent hands it to the system installer
        // only on the user's say-so.
        pendingUpdate.value = UpdateInstaller.pending(this)

        // A socket dropped in the background otherwise waits out its backoff
        // timer.
        webSocket.reconnectNow()

        // The LaunchedEffect in setContent only fires as the session or the
        // account bound changes, so a registration row deleted out-of-band
        // would never be re-landed. configure() is idempotent.
        lifecycleScope.launch {
            if (sessionManager.isAuthenticated.first()) {
                PushTransport.configure(applicationContext, sessionManager, okHttpClient)
                // Contacts and events edited on the web since the phone was
                // last open land before the user gets as far as the phone's
                // own Contacts or Calendar app.
                val bound = sessionManager.getBoundIdentity()
                ContactsSync.foreground(applicationContext, bound)
                CalendarsSync.foreground(applicationContext, bound)
            }
        }
    }

    /**
     * Dispatcher for the three [mochi: URI scheme][claude/plans/mochi-uri-scheme.md] shapes:
     *
     *  - `mochi:<intent>?<query>`                — 0 slashes, system intent
     *  - `mochi:/<entity>[/<sub>...]`            — 1 slash, entity in current session
     *  - `mochi://<peer>/<entity>[/<sub>...]`    — 2 slashes, entity on a libp2p peer
     *
     * Also tolerates the legacy hierarchical-with-authority shape for system
     * intents (`mochi://notification?...` / `mochi://oauth-return?...`) that
     * older OAuth-return server builds + older shortcut intents may still emit.
     */
    private fun handleMochiUri(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "mochi") return
        when {
            !uri.isHierarchical -> handleSystemIntent(uri)
            uri.authority.isNullOrEmpty() -> handleEntityIntent(intent, uri)
            uri.authority in LEGACY_SYSTEM_INTENT_AUTHORITIES -> handleLegacySystemIntent(uri)
            uri.authority == "market" && uri.pathSegments.firstOrNull() == "checkout" ->
                handleMarketCheckoutDeepLink(uri)
            uri.authority == "market" && uri.pathSegments == listOf("stripe", "oauth") ->
                handleMarketStripeOauthDeepLink(uri)
            else -> handleCrossPeerEntityIntent(intent, uri)
        }
    }

    /**
     * Stripe Checkout return (`mochi://market/checkout/success|cancel`, minted
     * by the Comptroller for `client_platform=android`). Nothing in it is taken
     * as proof of a payment: a success carries the Checkout `session`, which
     * the purchases or subscriptions screen asks the Comptroller about, and
     * the Comptroller answers only for the caller's own sessions, so unlike
     * the OAuth returns it is deliberately not nonce-gated.
     */
    private fun handleMarketCheckoutDeepLink(uri: Uri) {
        val outcome = uri.pathSegments.getOrNull(1) ?: return
        // A subscription returns to the subscriptions (`kind=subscription`),
        // an order to the purchases; MarketApp checks the listing's and the
        // session's shapes.
        val link = MarketApp.checkoutReturn(
            outcome = outcome,
            kind = uri.getQueryParameter("kind"),
            listing = uri.getQueryParameter("listing"),
            session = uri.getQueryParameter("session"),
        )
        if (link == null) {
            Log.w(TAG, "Unknown market checkout outcome: ${uriName(uri)}")
            return
        }
        pendingLink.value = link
    }

    /**
     * Stripe Connect return (`mochi://market/stripe/oauth?state&error&
     * error_description`): the Comptroller keeps Stripe's code and hands an
     * app-platform state here, and the seller settings screen completes the
     * exchange from it as the signed-in seller. The state is opaque to the
     * app, so it is only bounded, never interpreted.
     */
    private fun handleMarketStripeOauthDeepLink(uri: Uri) {
        val state = uri.getQueryParameter("state")?.takeIf { it.length in 1..200 } ?: return
        val route = MarketApp.sellerSettings(
            state = state,
            error = uri.getQueryParameter("error"),
            errorDescription = uri.getQueryParameter("error_description"),
        )
        pendingLink.value = "/market/account/seller?" + route.substringAfter('?', "")
    }

    /**
     * mochi:<intent>?<query> is opaque and Uri.getQueryParameter throws on
     * opaque URIs, so split the encoded SSP by hand and decode each value once
     * after splitting.
     */
    private fun handleSystemIntent(uri: Uri) {
        val ssp = uri.encodedSchemeSpecificPart ?: return
        val qIndex = ssp.indexOf('?')
        val name = if (qIndex >= 0) ssp.substring(0, qIndex) else ssp
        val query = if (qIndex >= 0) ssp.substring(qIndex + 1) else ""
        val params = parseOpaqueQuery(query)
        when (name) {
            "notification" -> setNotificationDeepLink(params["link"], params["id"], params["nonce"])
            "reauth" -> applyReauth(params["account"], params["nonce"])
            else -> when (oauthReturnKind(name)) {
                OAuthReturnKind.LOGIN -> applyOAuthReturn(params["code"], params["error"], params["nonce"])
                OAuthReturnKind.LINK -> applyOAuthLinkReturn(params["code"], params["error"], params["nonce"])
                OAuthReturnKind.GRANT -> applyOAuthGrantReturn(params["code"], params["error"], params["nonce"])
                OAuthReturnKind.VERIFY -> applyOAuthVerifyReturn(params["code"], params["error"], params["nonce"])
                null -> Log.w(TAG, "Unknown system intent: ${uriName(uri)}")
            }
        }
    }

    private fun parseOpaqueQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val key = if (eq < 0) pair else pair.substring(0, eq)
            val value = if (eq < 0) "" else pair.substring(eq + 1)
            if (key.isEmpty()) continue
            out[Uri.decode(key)] = Uri.decode(value)
        }
        return out
    }

    /**
     * Legacy `mochi://notification?...` / `mochi://oauth-return?...` shapes,
     * still emitted by older servers and shortcuts.
     */
    private fun handleLegacySystemIntent(uri: Uri) {
        when (uri.authority) {
            "notification" -> setNotificationDeepLink(
                uri.getQueryParameter("link"),
                uri.getQueryParameter("id"),
                uri.getQueryParameter("nonce"),
            )
            else -> when (oauthReturnKind(uri.authority.orEmpty())) {
                OAuthReturnKind.LOGIN -> applyOAuthReturn(
                    uri.getQueryParameter("code"),
                    uri.getQueryParameter("error"),
                    uri.getQueryParameter("nonce"),
                )
                OAuthReturnKind.LINK -> applyOAuthLinkReturn(
                    uri.getQueryParameter("code"),
                    uri.getQueryParameter("error"),
                    uri.getQueryParameter("nonce"),
                )
                OAuthReturnKind.GRANT -> applyOAuthGrantReturn(
                    uri.getQueryParameter("code"),
                    uri.getQueryParameter("error"),
                    uri.getQueryParameter("nonce"),
                )
                // The step-up's return was never sent in this older shape.
                OAuthReturnKind.VERIFY, null -> Unit
            }
        }
    }

    /**
     * mochi:/<entity>[/<sub>...] - entity in the current session. Routing needs
     * the owning app, which only the [EXTRA_APP_HINT] extra supplies; without
     * it the URI is a no-op.
     */
    private fun handleEntityIntent(intent: Intent, uri: Uri) {
        // The activity is exported, so the app hint and every path segment ride
        // in an intent any installed app can send; entityDeepLink refuses an
        // unknown app and any segment that could smuggle a path or query of its
        // own into the route.
        val link = entityDeepLink(
            intent.getStringExtra(EXTRA_APP_HINT), uri.pathSegments, MOCHI_APPS,
        )
        if (link == null) {
            Log.w(TAG, "Entity URI refused")
            return
        }
        pendingLink.value = link
    }

    /**
     * mochi://<peer>/<entity>[/<sub>...] - entity on another peer; not yet
     * routed.
     */
    private fun handleCrossPeerEntityIntent(intent: Intent, uri: Uri) {
        Log.w(TAG, "Cross-peer URI not yet supported")
    }

    /**
     * Tapped system notification. The activity is exported, so any app can send
     * `mochi:notification?link=...&id=...`; both the mark-read and the pending
     * link are gated on consuming the nonce issued when the notification was
     * posted.
     */
    private fun setNotificationDeepLink(link: String?, id: String?, nonce: String?) {
        link ?: return
        if (!NonceStore(this).consume(nonce)) {
            Log.w(TAG, "Ignoring mochi:notification with no outstanding nonce")
            return
        }
        pendingLink.value = link
        // Mirror to disk so the update-installer relaunch (or any other
        // process-death window between tap and consume) can restore it.
        // Cleared by the Compose LaunchedEffect after navigateToLink fires.
        lastActiveAppPrefs().edit().putString(KEY_PENDING_DEEP_LINK, link).apply()
        // Tapping the system notification dismisses it on the device but
        // leaves the matching unread row on the server, so the web bell
        // keeps showing it. Hit -/read so the row is marked read and
        // disappears from the web bell / drops the unread count.
        if (!id.isNullOrEmpty()) {
            lifecycleScope.launch {
                try {
                    notificationsRepository.markRead(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Failures.log(TAG, "markRead", e)
                }
            }
        }
    }

    private fun applyOAuthReturn(code: String?, error: String?, nonce: String?) {
        // Both halves read and write DataStore, so they run off the main thread.
        // Nothing here is consumed synchronously - the sign-in screen observes
        // the ceremony state as a flow - so the launch is not raced.
        lifecycleScope.launch {
            // Exported and BROWSABLE, so an unsolicited mochi:oauth-return must not
            // burn the ceremony (see shouldAcceptOAuthReturn). One snapshot:
            // verifier and nonce must describe the same ceremony.
            val ceremony = sessionManager.oauthCeremony()
            if (!shouldAcceptOAuthReturn(ceremony.hasVerifier, ceremony.nonce, nonce, code, error)) {
                Log.w(TAG, "Ignoring mochi:oauth-return that matches no outstanding ceremony")
                return@launch
            }
            sessionManager.setOAuthReturn(code, error)
        }
    }

    /**
     * LINK ceremony return, gated against the link ceremony: handed to the
     * sign-in handler it would be exchanged as a login.
     */
    private fun applyOAuthLinkReturn(code: String?, error: String?, nonce: String?) {
        lifecycleScope.launch {
            val ceremony = sessionManager.oauthLinkCeremony()
            if (!shouldAcceptOAuthReturn(ceremony.hasVerifier, ceremony.nonce, nonce, code, error)) {
                Log.w(TAG, "Ignoring mochi:oauth-link-return that matches no outstanding ceremony")
                return@launch
            }
            sessionManager.setOAuthLinkReturn(code, error)
        }
    }

    /**
     * GRANT ceremony return, a capability granted to a connected account,
     * gated against the grant ceremony the same way.
     */
    private fun applyOAuthGrantReturn(code: String?, error: String?, nonce: String?) {
        lifecycleScope.launch {
            val ceremony = sessionManager.oauthGrantCeremony()
            if (!shouldAcceptOAuthReturn(ceremony.hasVerifier, ceremony.nonce, nonce, code, error)) {
                Log.w(TAG, "Ignoring mochi:oauth-grant-return that matches no outstanding ceremony")
                return@launch
            }
            sessionManager.setOAuthGrantReturn(code, error)
        }
    }

    /**
     * VERIFY ceremony return: a step-up's consent, handed to the step-up
     * waiting in this process, which redeems its code from this session.
     */
    private fun applyOAuthVerifyReturn(code: String?, error: String?, nonce: String?) {
        if (!oauthVerifyReturn.deliver(code, error, nonce)) {
            Log.w(TAG, "Ignoring mochi:oauth-verify-return that matches no outstanding step-up")
        }
    }

    /**
     * Make [home] the parent of the destination a deep link is about to open:
     * return to the copy already on the stack, dropping whatever sits above it,
     * or push it when the app has not been opened yet. Stacking a second copy
     * instead would leave the first one alive - its ViewModel, its websocket
     * subscription and the refresh it runs on every event all still going.
     */
    private fun NavController.openAppHome(home: String) {
        if (holds(home)) {
            popBackStack(home, inclusive = false)
        } else {
            navigate(home) { launchSingleTop = true }
        }
    }

    private fun navigateToLink(navController: NavController, link: String) =
        followLink(this, link) { path -> route(navController, path) }

    /**
     * Open a [link] tapped in a notification list. One for another app opens in
     * that app's own task, as a tapped system notification does; routed here,
     * its screens would stack inside this app, so Back would walk through them
     * and the drawer's home row would bring forward whichever task held them.
     */
    private fun openNotificationLink(navController: NavController, link: String) {
        if (!openInApp(this, link, app)) navigateToLink(navController, link)
    }

    private fun route(navController: NavController, link: String, asked: Boolean = false) {
        // A wiki page editor on the stack asks before a link drops its unsaved
        // edits, as its Back does: wikis' own links pop it with everything
        // above the list, and another app's pop it when it was opened over
        // that app's screens.
        if (!asked) {
            navController.leaveEditors { route(navController, link, asked = true) }
            return
        }
        // Split off an optional query string before path tokenisation so links
        // like "chat/new?friend=<id>" survive intact for the matcher below.
        val pathAndQuery = link.trimStart('/').split('?', limit = 2)
        val path = pathAndQuery[0]
        val query = pathAndQuery.getOrNull(1).orEmpty()
        // Each part decoded once here; the modules' builders escape what they
        // put in a route, and Navigation decodes it once more as it reads it.
        val parts = linkParts(path)
        val firstSegment = parts.firstOrNull()?.lowercase() ?: return
        val id = parts.getOrNull(1)
        when (firstSegment) {
            "feeds" -> {
                val route = FeedsApp.linkRoute(
                    id, parts.getOrNull(2), parseQueryParam(query, "link"), parseQueryParam(query, "comment"),
                ) { key -> parseQueryParam(query, key) }
                if (route == null || id == null) {
                    navController.navigate(FeedsApp.HOME) { launchSingleTop = true }
                    return
                }
                if (navController.isAt(route)) return
                // Discovery, and a new post another app shares, open over the
                // screen that sent them, so Back returns there.
                if (id == "find" || id == "share") {
                    navController.navigate(route) { launchSingleTop = true }
                    return
                }
                // The feed replaces the router; a post opens over its feed, so
                // Back returns there.
                navController.openInPlace(FeedsApp.ROUTER, FeedsApp.FEED, FeedsApp.feed(id))
                if (route != FeedsApp.feed(id)) {
                    navController.navigate(route) { launchSingleTop = true }
                }
            }
            "chat" -> {
                if (id == "new") {
                    val friendId = parseQueryParam(query, "friend")
                    val account = parseQueryParam(query, "account").orEmpty()
                    val address = parseQueryParam(query, "address").orEmpty()
                    navController.returnToRouter(ChatApp.ROUTER)
                    // A contact's messaging address on another network goes to
                    // the account named; a friend to their Mochi chat.
                    val route = if (account.isNotEmpty() && address.isNotEmpty()) {
                        ChatApp.newChat(account, address, parseQueryParam(query, "name").orEmpty())
                    } else {
                        ChatApp.newChat(friendId.orEmpty())
                    }
                    navController.navigate(route) {
                        launchSingleTop = true
                    }
                    return
                }
                // What another app shares, for the user to choose the chat
                // whose message box it fills.
                if (id == "share") {
                    navController.returnToRouter(ChatApp.ROUTER)
                    val route = ChatApp.share(
                        parseQueryParam(query, "text").orEmpty(),
                        parseQueryParam(query, "url").orEmpty(),
                        parseQueryParam(query, "share").orEmpty(),
                    )
                    if (!navController.isAt(route)) navController.navigate(route) { launchSingleTop = true }
                    return
                }
                if (id == null) {
                    navController.openAppHome(ChatApp.HOME)
                } else {
                    navController.openInPlace(ChatApp.ROUTER, ChatApp.CHAT, ChatApp.chat(id))
                }
            }
            "forums" -> {
                val server = parseQueryParam(query, "server")
                val route = ForumsApp.linkRoute(id, parts.getOrNull(2), server, parseQueryParam(query, "comment"))
                if (route != null && navController.isAt(route)) return
                if (route == null || id == null) {
                    navController.openAppHome(ForumsApp.HOME)
                    return
                }
                // Discovery, for a forum not held here.
                if (!server.isNullOrEmpty()) {
                    navController.returnToRouter(ForumsApp.ROUTER)
                    navController.navigate(route) { launchSingleTop = true }
                    return
                }
                // The forum replaces the router; a post opens over its forum, so
                // Back returns there.
                navController.openInPlace(ForumsApp.ROUTER, ForumsApp.FORUM, ForumsApp.forum(id))
                if (route != ForumsApp.forum(id)) {
                    navController.navigate(route) { launchSingleTop = true }
                }
            }
            "projects" -> {
                if (id == null) {
                    navController.openAppHome(ProjectsApp.HOME)
                    return
                }
                val route = parts.getOrNull(2)?.let { ProjectsApp.projectObject(id, it) } ?: ProjectsApp.project(id)
                if (navController.isAt(route)) return
                // The project replaces the router; an object opens over its
                // board, so Back returns there.
                navController.openInPlace(ProjectsApp.ROUTER, ProjectsApp.PROJECT, ProjectsApp.project(id))
                if (route != ProjectsApp.project(id)) navController.navigate(route) { launchSingleTop = true }
            }
            "crm" -> {
                if (id == null) {
                    navController.openAppHome(CrmsApp.HOME)
                    return
                }
                val route = parts.getOrNull(2)?.let { CrmsApp.crmObject(id, it) } ?: CrmsApp.crm(id)
                if (navController.isAt(route)) return
                // The CRM replaces the router; an object opens over its
                // board, so Back returns there.
                navController.openInPlace(CrmsApp.ROUTER, CrmsApp.CRM, CrmsApp.crm(id))
                if (route != CrmsApp.crm(id)) navController.navigate(route) { launchSingleTop = true }
            }
            "market" -> {
                navController.openAppHome(MarketApp.HOME)
                // Its builders put what they are given into a route as it
                // stands, so only plain parts reach them.
                val plainParts = parts.drop(1).map { part -> plain(part).orEmpty() }
                for (route in MarketApp.linkRoutes(plainParts) { key -> parseQueryParam(query, key) }) {
                    navController.navigate(route) { launchSingleTop = true }
                }
            }
            "wikis" -> {
                // The wiki list, in place of the router when the app started there.
                navController.openWikis()
                // Its builders refuse a part that cannot be one segment.
                val wiki = id?.takeIf { part -> segment(part) != null }
                if (wiki != null) {
                    navController.navigate(WikisApp.wikiHome(wiki)) { launchSingleTop = true }
                    val page = parts.getOrNull(2)?.takeIf { part -> segment(part) != null }
                    if (page != null) {
                        if (parts.getOrNull(3) == "comments") {
                            navController.navigate(WikisApp.comments(wiki, page)) { launchSingleTop = true }
                        } else {
                            navController.navigate(WikisApp.pageView(wiki, page)) { launchSingleTop = true }
                        }
                    }
                }
            }
            "people" -> {
                // "people?action=add" carries no id, so without this the link
                // landed on the people home and stopped. Chess emits it to
                // send a player with no opponents to the add-contact screen.
                val action = parseQueryParam(query, "action")
                // A section the router opens replaces it.
                if (id == "invitations") {
                    navController.openInPlace(PeopleApp.ROUTER, PeopleApp.INVITATIONS, PeopleApp.INVITATIONS)
                    return
                }
                if (id == null && !action.isNullOrBlank()) {
                    navController.openInPlace(PeopleApp.ROUTER, PeopleApp.CONTACTS, PeopleApp.contacts(action))
                    return
                }
                val screen = when {
                    id == "contacts" -> parts.getOrNull(2)?.let { contact -> PeopleApp.contactEdit(contact) }
                    // Anything else with an id is a person entity: the profile
                    // link the directory and other apps hand out, which used to
                    // be swallowed here.
                    id != null -> PeopleApp.personView(id)
                    else -> null
                }
                if (screen == null) {
                    navController.openAppHome(PeopleApp.HOME)
                } else {
                    navController.returnToRouter(PeopleApp.ROUTER)
                    navController.navigate(screen) { launchSingleTop = true }
                }
            }
            "chess" -> {
                val game = id?.let(::plain)
                if (game == null) {
                    navController.openAppHome(ChessApp.HOME)
                } else {
                    navController.openInPlace(ChessApp.HOME, ChessApp.GAME, ChessApp.gameDetail(game))
                }
            }
            "go" -> {
                val game = id?.let(::plain)
                if (game == null) {
                    navController.openAppHome(GoApp.HOME)
                } else {
                    navController.openInPlace(GoApp.HOME, GoApp.GAME, GoApp.gameDetail(game))
                }
            }
            "words" -> {
                val game = id?.let(::plain)
                if (game == null) {
                    navController.openAppHome(WordsApp.HOME)
                } else {
                    navController.openInPlace(WordsApp.HOME, WordsApp.GAME, WordsApp.gameDetail(game))
                }
            }
            "staff" -> {
                // The queue a notification names, over the dashboard so Back
                // lands there; a link to the console itself stops at it.
                navController.openAppHome(StaffApp.HOME)
                StaffApp.linkRoute(id)?.let { route ->
                    navController.navigate(route) { launchSingleTop = true }
                }
            }
            "settings" -> {
                // The system settings another app sends an administrator to,
                // such as Calendars for enabling Google accounts, open over
                // the screen that sent them, so Back returns there.
                if (path == SettingsApp.SYSTEM_SETTINGS) {
                    if (!navController.isAt(path)) navController.navigate(path) { launchSingleTop = true }
                } else if (path == "settings/user/networks") {
                    // The web's Settings › Networks, which People's profile
                    // editor opens to change which accounts the profile shows,
                    // and an app opens at a network to set up an account there.
                    val route = SettingsApp.networks(parseQueryParam(query, "network"))
                    if (!navController.isAt(route)) navController.navigate(route) { launchSingleTop = true }
                } else if (path == "settings/user/account") {
                    // The web's Settings › Account, which the notification
                    // that a data export is ready opens to download it.
                    if (!navController.isAt(SettingsApp.ACCOUNT)) {
                        navController.navigate(SettingsApp.ACCOUNT) { launchSingleTop = true }
                    }
                } else {
                    navController.openAppHome(SettingsApp.HOME)
                }
            }
            "calendars" -> {
                navController.openAppHome(CalendarsApp.HOME)
                // A shortcut to one calendar shows it on its own. A reminder
                // opens the calendar at its event's day, as the web's does,
                // rather than going straight to an editor.
                val sole = CalendarsApp.sole(path)
                if (sole != null) {
                    CalendarsApp.alone(navController, sole)
                } else {
                    CalendarsApp.linked(path, query)?.let { CalendarsApp.remind(navController, it) }
                }
            }
        }
    }

    /**
     * Pull a single key out of an URL-style query string ("a=1&b=2"). Returns
     * null when the key isn't present. Values are URL-decoded.
     */
    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx)
            if (k != key) continue
            val raw = pair.substring(idx + 1)
            return try {
                java.net.URLDecoder.decode(raw, Charsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                raw
            }
        }
        return null
    }

    private fun startDestinationFor(targetApp: String?): String = when (targetApp) {
        "home" -> HomeApp.HOME
        "chat" -> ChatApp.HOME
        "forums" -> ForumsApp.HOME
        "projects" -> ProjectsApp.HOME
        "crm" -> CrmsApp.HOME
        "people" -> PeopleApp.HOME
        "settings" -> SettingsApp.HOME
        "wikis" -> WikisApp.ROUTER
        "chess" -> ChessApp.HOME
        "go" -> GoApp.HOME
        "words" -> WordsApp.HOME
        "market" -> MarketApp.HOME
        "staff" -> StaffApp.HOME
        "calendars" -> CalendarsApp.HOME
        else -> FeedsApp.HOME
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val META_TARGET_APP = "org.mochios.targetApp"

        /**
         * The app a launch lands in when nothing names one: the home grid,
         * whose launcher entry is the manifest's first and so the package's
         * default.
         */
        private const val DEFAULT_APP = "home"

        /** Intent extra a per-app `XxxListScreen.kt` shortcut sets to skip directory lookup. */
        const val EXTRA_APP_HINT = "app"

        /** SharedPreferences key holding the app active at last onPause. */
        private const val KEY_LAST_ACTIVE_APP = "last_active_app"

        /**
         * Deep link not yet consumed by the nav, persisted so it survives the
         * update installer's process death.
         */
        private const val KEY_PENDING_DEEP_LINK = "pending_deep_link"

        /**
         * versionName seen on the previous cold start; a change means an
         * in-place upgrade (see [resolveStartTargetApp]).
         */
        private const val KEY_LAST_SEEN_VERSION = "last_seen_version"

        // Notifications / Settings / Profile routes moved into the Settings
        // app module (`apps/settings`). The bell in each feature's TopAppBar
        // navigates to SettingsApp.NOTIFICATIONS; the Mochi Settings launcher
        // class hosts SettingsApp.HOME.

        private val LEGACY_SYSTEM_INTENT_AUTHORITIES = setOf("notification", "oauth-return", "oauth-link-return", "oauth-grant-return")

        /**
         * Every bundled app; the bootstrap mints a JWT for each so
         * cross-feature navigation never hits "app token required".
         */
        private val MOCHI_APPS = listOf("home", "feeds", "chat", "forums", "projects", "crm", "people", "settings", "wikis", "chess", "go", "words", "market", "staff", "calendars", "menu")
    }
}
