// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.text.BidiFormatter
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mochios.android.R
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.ApiException
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.Identity
import org.mochios.android.auth.IdentityInfo
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.LanguageStore
import org.mochios.android.i18n.LocaleHelper
import org.mochios.android.i18n.PreferencesManager
import org.mochios.android.notifications.NotificationsUnreadStore
import org.mochios.android.push.Departure
import org.mochios.android.push.PushService
import org.mochios.android.push.PushTransport
import org.mochios.android.push.RegistrationStore
import org.mochios.android.ui.auth.NetworkStore
import org.mochios.android.util.Failures
import org.mochios.android.util.catching
import org.mochios.android.util.serverOrigin
import org.mochios.android.websocket.MochiWebSocket
import javax.inject.Inject

/**
 * Booting -> (NeedsAccountChoice | NeedsLogin) -> Bootstrapping -> Ready, with
 * NeedsIdentity or NeedsReactivation between the last two when the account
 * needs either first. The JWT is minted only from Bootstrapping, except after
 * a transport-level failure: Ready is then entered on the cached JWT and the
 * mint retries, since an unreachable server is not a dead session.
 */
sealed class AuthStage {
    /** Initial; ViewModel is evaluating account state. */
    data object Booting : AuthStage()

    /** A session exists in AccountManager; user must choose / confirm it. */
    data class NeedsAccountChoice(val accounts: List<MochiAccount.Snapshot>) : AuthStage()

    /**
     * No usable session anywhere; user must run the AuthNavigation flow.
     * [failure] is why the sign-in just made was refused once it was made.
     * [entry] counts the flow's entries: a new one each time the stage comes
     * from where the flow was not on screen, the same while it stays on
     * screen (through a start-up a sign-in it finished begins), so the host
     * composes the flow afresh for each entry and the flow starts again once
     * for it, whatever the activity saved and restored meanwhile.
     */
    data class NeedsLogin(val failure: MochiError? = null, val entry: Long = 0) : AuthStage()

    /** Session in hand; fetching app JWT + theme + preferences + language. */
    data object Bootstrapping : AuthStage()

    /**
     * Signed in to an account with no identity yet: core refuses it every
     * private app action until it has one, so the identity is created first.
     * A sign-up left before its identity, by the app being closed or its
     * process ending, resumes here.
     */
    data object NeedsIdentity : AuthStage()

    /**
     * Account pending self-service closure: the session is valid but every app
     * action is refused. [purge] is the unix-seconds deletion deadline, 0 if
     * unknown; [failure] is why the last attempt to reactivate it did not.
     */
    data class NeedsReactivation(val purge: Long, val failure: MochiError? = null) : AuthStage()

    /**
     * [recreateForLocale] is set when bootstrap fetched a different language
     * and the activity should `recreate()` once. [epoch] increments on each
     * fresh Ready so the host can `key()` the ready scope and clear saved nav
     * state.
     */
    data class Ready(val epoch: Long, val recreateForLocale: Boolean = false) : AuthStage()
}

@HiltViewModel
class AppBootstrapViewModel internal constructor(
    private val sessionManager: SessionManager,
    private val authRepository: AuthRepository,
    private val preferencesManager: PreferencesManager,
    private val webSocket: MochiWebSocket,
    private val unreadStore: NotificationsUnreadStore,
    private val context: Context,
    private val teardown: suspend (Context) -> Unit = { app -> PushTransport.tearDown(app) },
    private val retire: suspend (Departure) -> Unit,
) : ViewModel() {

    /**
     * [retire] drops the push accounts of the account signing out from its
     * server ([PushService.removeAccount]); a test holds it, to leave the app
     * while a sign-out waits on the server, or hears which account, session
     * and server it was handed. [teardown] stops the device's push once
     * no session is held ([PushTransport.tearDown]); a test hears whether it
     * ran. The UnifiedPush registration of each account taken off the phone
     * is retired by [SessionManager], whichever sign-out takes it.
     */
    @Inject constructor(
        sessionManager: SessionManager,
        authRepository: AuthRepository,
        preferencesManager: PreferencesManager,
        webSocket: MochiWebSocket,
        unreadStore: NotificationsUnreadStore,
        @ApplicationContext context: Context,
    ) : this(
        sessionManager, authRepository, preferencesManager, webSocket, unreadStore, context,
        retire = { departure -> PushService.removeAccount(context, departure) },
    )

    private val _stage = MutableStateFlow<AuthStage>(AuthStage.Booting)
    val stage: StateFlow<AuthStage> = _stage.asStateFlow()

    private var appName: String = ""
    private var prefetchApps: List<String> = emptyList()
    private var justAuthenticated: Boolean = false
    private var readyEpoch: Long = 0L
    private var remint: Job? = null

    // The sign-in flow's entries ([AuthStage.NeedsLogin.entry]): the last
    // given, the one whose flow handed on the sign-in the next start-up is
    // for ([onAuthSuccess]), and the one whose flow stays on screen through
    // the start-up under way, if its sign-in is what began it.
    private var loginEpoch: Long = 0L
    @Volatile
    private var handing: Long? = null
    @Volatile
    private var handed: Long? = null

    /**
     * The sign-in stage, saying [failure]: the flow's entry on screen, while
     * it is (the sign-in stage, or a start-up its sign-in began), a new entry
     * otherwise.
     */
    @Synchronized
    private fun login(failure: MochiError? = null): AuthStage.NeedsLogin {
        val entry = when (val current = _stage.value) {
            is AuthStage.NeedsLogin -> current.entry
            AuthStage.Bootstrapping -> handed ?: ++loginEpoch
            else -> ++loginEpoch
        }
        return AuthStage.NeedsLogin(failure, entry)
    }

    /** The sign-in flow's entry [stage] shows the flow for: see [AuthStage.NeedsLogin.entry]. */
    fun entry(stage: AuthStage): Long = (stage as? AuthStage.NeedsLogin)?.entry ?: handed ?: 0L

    // The account a tapped sign-in prompt named, until the app's start takes
    // it up; see [reauthenticate].
    private var hinted: String? = null

    // Set on the main thread while a picked account is taken up; see [pickAccount].
    private var picking = false

    // The session a sign-out is taking, from the tap until it has gone, once
    // read; see [logout].
    private var leaving: CompletableDeferred<String?>? = null

    // The session the identity stage was last entered for; see
    // [abandonIdentity]. Set from the remint's thread too.
    @Volatile
    private var identifying: String? = null

    init {
        // The ViewModel survives Activity.recreate(), so logout's sign-out
        // would leave _stage at Ready. Re-evaluate when the session goes null:
        // signed out, or an identity never made abandoned.
        viewModelScope.launch {
            sessionManager.currentToken.collect { session ->
                if (session == null) {
                    val s = _stage.value
                    if (s is AuthStage.Ready || s is AuthStage.Bootstrapping || s is AuthStage.NeedsIdentity) {
                        evaluate()
                    }
                }
            }
        }
        // React to cross-app account changes only from steady-state stages:
        // bootstrap's own publishAccount emits here, and re-entering evaluate()
        // would loop.
        viewModelScope.launch {
            MochiAccount.accountsFlow(context).collect { accounts ->
                when (val s = _stage.value) {
                    is AuthStage.Ready -> {
                        // Cross-app logout: our bound identity vanished. One
                        // listed whose session cannot be read is still there.
                        // Only that account is signed out: another taken up
                        // since the list was read keeps its session.
                        val boundId = sessionManager.getBoundIdentity()
                        if (boundId != null && accounts.none { it.identity == boundId } && sessionManager.clearIfBound(boundId)) {
                            unreadStore.stop()
                            webSocket.disconnectAll()
                            _stage.value = login()
                        }
                    }

                    is AuthStage.NeedsLogin, is AuthStage.NeedsAccountChoice -> {
                        // Sibling login surfaced a new account — re-evaluate so
                        // we offer adoption.
                        if (accounts.isNotEmpty()) evaluate()
                    }

                    else -> Unit  // Booting / Bootstrapping — ignore.
                }
            }
        }
    }

    /** Host activity calls this once per onCreate with its own app name. */
    fun start(appName: String, prefetchApps: List<String> = emptyList()) {
        val same = this.appName == appName && this.prefetchApps == prefetchApps
        if (same && _stage.value !is AuthStage.Booting) return

        // Pure alias switch inside a bootstrapped session: every prefetched
        // app's token is already minted, so just update appName. Flipping
        // through Bootstrapping would leave the previous feature on screen
        // during a pointless re-mint.
        if (_stage.value is AuthStage.Ready &&
            this.prefetchApps == prefetchApps &&
            prefetchApps.contains(appName)
        ) {
            this.appName = appName
            return
        }

        this.appName = appName
        this.prefetchApps = prefetchApps
        viewModelScope.launch { evaluate() }
    }

    /**
     * A sign-in prompt for [identity]'s dead session was tapped: lead to
     * signing that account in. Another account than the signed-in one is
     * switched to; either way the session is tried again, found dead, and the
     * sign-in screen opens on the account's server. Tapped before the app has
     * started, the start takes it up.
     */
    fun reauthenticate(identity: String) {
        if (_stage.value is AuthStage.Booting) {
            hinted = identity
            return
        }
        viewModelScope.launch { resign(identity) }
    }

    /**
     * Start [identity]'s account afresh, switching to it if it is not the
     * signed-in one. Its session found dead, the sign-in screen opens on its
     * server, which signing out keeps.
     *
     * @return whether it is an account on the device.
     */
    private suspend fun resign(identity: String): Boolean {
        val snap = MochiAccount.all(context).firstOrNull { account -> account.identity == identity } ?: return false
        if (sessionManager.getBoundIdentity() != identity && !adopt(snap)) return true
        bootstrap()
        return true
    }

    /**
     * User picked an account from the picker. A pick while another is still
     * being taken up is ignored: two at once would interleave their server
     * and session writes.
     */
    fun pickAccount(snap: MochiAccount.Snapshot) {
        if (picking) return
        picking = true
        viewModelScope.launch {
            try {
                if (adopt(snap)) bootstrap()
            } finally {
                picking = false
            }
        }
    }

    /** The host is about to rebuild the Activity for a new locale (see [ReadyStage]). */
    fun localeApplied() {
        _stage.update { stage -> stage.localeApplied() }
    }

    /**
     * "Use a different account" on the identity stage: the session the stage
     * was entered for is signed out, and the stage follows the session
     * ([init]). Only that session: another put in its place since is another
     * account's, which keeps it, its row and its synced contacts and
     * calendars, and whatever put it there takes it up and moves the stage on.
     */
    fun abandonIdentity() {
        val session = identifying ?: return
        // A sign-out the user made: the network sign-in it began goes at the
        // tap, before the sign-out waits on anything, so a sign-in begun on
        // the screen it leaves up is offered none of it.
        NetworkStore.forget(context)
        viewModelScope.launch { sessionManager.signOut(session) }
    }

    /** User declined every offered account; show the login flow. */
    fun useDifferentServer() {
        _stage.value = login()
    }

    /**
     * AuthNavigation reports successful login; so does the identity stage,
     * once the identity is made. The flow's sign-in keeps the flow on screen
     * through the start-up, as the same entry ([login]).
     */
    fun onAuthSuccess() {
        justAuthenticated = true
        handing = (_stage.value as? AuthStage.NeedsLogin)?.entry
        viewModelScope.launch { bootstrap() }
    }

    /**
     * User-initiated logout. The stage flips to NeedsLogin synchronously,
     * before the sign-out and MochiAccount.remove emit, so the observers above
     * cannot bounce it back through Ready and restore the previous session's
     * back stack.
     *
     * Not cancellable once begun: leaving the app clears this view model, and
     * a sign-out cancelled as it waits on the server would stop before the
     * session goes, leaving the account's row and sealed session for the next
     * start to sign in with again.
     *
     * Signs out the session and the account held as it begins, and no other:
     * the sign-in screen is up while it waits on the server, and an account
     * signed in or taken up meanwhile keeps its session, its row, its synced
     * contacts and calendars and its push. The account is the one the session
     * signs in, not the one bound, which after an identity read that failed
     * is still the account before it. The session is not taken up again
     * ([evaluate]) while it waits. The Mastodon server or Bluesky handle a
     * network sign-in began with ([NetworkStore]) is forgotten at once, before
     * the sign-in screen is up: forgotten after the wait, a tap on Mastodon
     * or Bluesky meanwhile would be offered the signed-out user's, and what
     * the next person typed meanwhile would be wiped.
     */
    fun logout() {
        NetworkStore.forget(context)
        _stage.value = login()
        remint?.cancel()
        // Marked before the session is read, so an accounts change heard in
        // between does not take it up either.
        val captured = CompletableDeferred<String?>()
        leaving = captured
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    depart(captured)
                } finally {
                    captured.complete(null)
                    if (leaving === captured) leaving = null
                }
            }
        }
    }

    /** [logout]'s work, once the stage has moved; [captured] hears the session it takes. */
    private suspend fun depart(captured: CompletableDeferred<String?>) {
        val occupant = sessionManager.occupant()
        captured.complete(occupant.session)
        val identity = occupant.identity?.takeIf { it.isNotBlank() }
        // The server the session is for, read between two reads of the
        // session: another server chosen drops the session before it is
        // held, so the same session found again was held on the server read.
        // Otherwise none is known, and nothing is sent.
        val server = sessionManager.server.value.takeIf { sessionManager.occupant().session == occupant.session }
        // Stop the notifications poller + websocket first: otherwise the
        // socket keeps reconnect-looping and the unread-count call 401s
        // once the session cookie is dropped.
        unreadStore.stop()
        webSocket.disconnectAll()
        // Drop the account's push accounts server-side while its session can
        // still mint a notifications token — once the session is cleared
        // the call would 401 and the server would keep pushing to this device.
        // The account is the session's, as is its server, not the one bound.
        retire(Departure(identity, occupant.session, server))
        // Another session put in place while the sign-out waited is
        // another account's: that one stays, with the push it set up,
        // and only the account signed out goes, unless it is the one
        // signed in again. One whose account is not yet known leaves the
        // account signed out to go once it is ([SessionManager.dropAccount]).
        // Each account that goes has its UnifiedPush instance retired as it
        // does ([SessionManager]): removeAccount drops the server-side push
        // account, but without that the distributor keeps the local
        // registration and its endpoint, and the next sign-in registers a
        // second one.
        if (sessionManager.signOut(occupant.session) == null) {
            identity?.let { sessionManager.dropAccount(it) }
        }
        // The device's push goes whenever no session is left, whoever
        // cleared it: a 401 to retire's request clears it before the
        // clearing above can, and so does another server chosen while
        // retire waited. Left, FCM and its keys, the push service and the
        // registration memo would stay, and the server could go on pushing
        // to an account signed out. The session is cleared before teardown:
        // Firebase re-registers after unregister() and fires onRegistered,
        // which only skips re-registering while no session is active. A
        // sign-in waits for the teardown, which would otherwise take the
        // push it sets up, for a few seconds at most: one let through
        // while the teardown still waits on a configure in flight has its
        // own configure queued behind the teardown ([SessionManager.vacant]).
        if (!sessionManager.vacant { teardown(context) }) {
            // A session put in place while the sign-out waited keeps
            // its push, but not the memo of the registration posted:
            // retire has removed the push account it records, and when
            // the session is the signed-out account's own, signed in
            // again, the memo still names it, so it would be judged
            // registered and its registration never posted.
            RegistrationStore(context).clear()
        }
    }

    /**
     * Cancel a pending account closure from the reactivation interstitial,
     * then re-run bootstrap so the now-active session lands in the app. A
     * cancel that fails leaves the interstitial up with the reason: the
     * account is still closing, and a bootstrap would only show it again
     * with nothing said.
     */
    fun reactivate() {
        val purge = (_stage.value as? AuthStage.NeedsReactivation)?.purge ?: 0L
        handed = null
        _stage.value = AuthStage.Bootstrapping
        viewModelScope.launch {
            try {
                authRepository.cancelClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _stage.value = AuthStage.NeedsReactivation(purge, e.toMochiError())
                return@launch
            }
            bootstrap()
        }
    }

    private suspend fun evaluate() {
        hinted?.let { identity ->
            hinted = null
            if (resign(identity)) return
        }
        val session = sessionManager.currentToken.first()
        if (session != null) {
            // A session a sign-out is taking stays where the sign-out put it,
            // on the sign-in screen, while it waits on the server.
            if (session == leaving?.await()) return
            bootstrap()
            return
        }

        val accounts = MochiAccount.all(context)
        val boundIdentity = sessionManager.getBoundIdentity()
        val rebind = boundIdentity?.let { id -> accounts.firstOrNull { it.identity == id } }
        if (rebind != null) {
            if (adopt(rebind)) bootstrap()
            return
        }

        _stage.value = choice(accounts)
    }

    /** The stage offering [accounts] to sign in as: the sign-in screen when there are none. */
    private fun choice(accounts: List<MochiAccount.Snapshot>): AuthStage =
        if (accounts.isEmpty()) login() else AuthStage.NeedsAccountChoice(accounts)

    /**
     * Make [snap] the signed-in account, its session kept as the one minted
     * for it. False for an account whose session cannot be read: the sign-in
     * screen opens on its server instead, and the account stays on the device.
     * False too when another server was chosen while it was taken up: its
     * session is not kept, as that server would be sent it.
     */
    private suspend fun adopt(snap: MochiAccount.Snapshot): Boolean {
        val session = snap.session
        if (session == null) {
            // The stage first: a server change drops the session held, and
            // the observer above re-evaluates only from the signed-in stages.
            _stage.value = login()
            sessionManager.setServerUrl(snap.server)
            return false
        }
        sessionManager.setServerUrl(snap.server)
        if (!sessionManager.saveSession(session, snap.identity, snap.server)) {
            // Whatever chose the other server moves the stage on; a start
            // nothing has moved on yet offers the accounts.
            _stage.compareAndSet(AuthStage.Booting, choice(MochiAccount.all(context)))
            return false
        }
        sessionManager.setBoundAccount(snap.identity)
        return true
    }

    private suspend fun bootstrap() {
        // Whether the flow handed on the sign-in this start-up is for, and
        // so stays on screen through it.
        handed = handing
        handing = null
        _stage.value = AuthStage.Bootstrapping
        remint?.cancel()

        // The session this start is for. What it decides - a sign-out, a
        // refusal, the account it publishes - is for this session alone, never
        // for one put in its place since, which is another account's.
        val session = sessionManager.currentToken.first()

        // Read the language before the warm-up starts: preferencesManager.refresh()
        // stores and applies the server's tag itself, so a comparison made
        // after it always sees the new tag and can never detect a change.
        val previousTag = LanguageStore.get(context)
        val fresh = justAuthenticated

        // Only an authoritative 401 means the session is dead. Transport
        // failures say nothing, so keep the session, run on the cached JWT and
        // re-mint in the background - clearing on any failure logs the user out
        // on every offline launch.
        val outcome = startup(
            mint = { authRepository.fetchToken(appName, fresh = true) },
            // One `_/identity` fetch, shared with publishAccount below.
            identity = {
                // Abandoned after a 401 or an unreachable mint, the read is
                // cancelled, which is no failure: it is thrown on, not logged.
                catching { authRepository.getIdentityInfo() }
                    .onFailure { e -> Failures.log(TAG, "Reading the identity at bootstrap", e) }
                    .getOrNull()
            },
            // The preferences, the theme among them, are a best-effort warm-up.
            preferences = { preferencesManager.refresh() },
        )
        val going = when (outcome) {
            Startup.SignedOut -> {
                // A session put in place since the mint was refused is another
                // account's, which its own start takes up.
                if (sessionManager.clearIfHeld(session)) _stage.value = login()
                return
            }
            is Startup.Closing -> {
                _stage.value = AuthStage.NeedsReactivation(outcome.purge)
                return
            }
            Startup.NeedsIdentity -> {
                identifying = session
                _stage.value = AuthStage.NeedsIdentity
                return
            }
            // The session was replaced as the token was minted: whatever
            // replaced it moves the stage on, and a start for the session in
            // its place may already be under way, with its own remint.
            Startup.Stale -> return
            is Startup.Continue -> outcome
        }
        // A mint that could not reach the server read nothing: the rest of the
        // start waits on the remint ([remintWhenReachable]).
        val unreachable = going.unreachable
        if (!unreachable && !settle(appName, session, going.identity)) return
        if (unreachable) {
            Log.w(TAG, "Token mint unreachable; continuing with cached credentials: ${going.failure?.let { failure -> Failures.kind(failure) }}")
            remintWhenReachable(appName, session)
        }

        // The locale matters only after a fresh authentication; returning users
        // keep whatever they last set. refresh() has already stored and applied
        // the tag, so there is nothing left to fetch - only to decide whether
        // the running Activity must be rebuilt to pick up the new resources.
        // On API 33+ LocaleManager triggers that recreate itself; below it
        // LocaleHelper only sets the default Locale, so we ask for it here.
        var recreate = false
        if (fresh) {
            justAuthenticated = false
            val newTag = LanguageStore.get(context)
            if (newTag != null && newTag != previousTag &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
            ) {
                recreate = true
            }
        }

        // A start cancelled, as leaving the app cancels it, does not go on to Ready.
        currentCoroutineContext().ensureActive()
        _stage.value = AuthStage.Ready(epoch = ++readyEpoch, recreateForLocale = recreate)
    }

    /**
     * The part of a start for [session] that follows a minted token, given
     * [identity], what was read with it: an identity the phone holds for
     * another server is refused, the other apps' tokens are fetched ahead,
     * and the account is published. False when the sign-in was refused.
     */
    private suspend fun settle(app: String, session: String?, identity: IdentityInfo?): Boolean {
        // An identity is one server's. One the phone holds for another server,
        // answered by this one, is not taken at its word: published, it would
        // take that account's row and session, which the sibling apps, push
        // and the contacts and calendar sync follow, to this server.
        val claimed = identity?.identity?.identity
        if (session != null && !claimed.isNullOrBlank()) {
            val holder = MochiAccount.elsewhere(context, claimed, sessionManager.serverUrl.first())
            if (holder != null) {
                refuse(session, holder)
                return false
            }
        }

        // Prefetch the other apps' tokens so a launchpad or notification jump
        // does not hit "app token required". Off the bootstrap path so Ready is
        // not delayed; per-app failures are ignored.
        prefetchApps
            .filter { other -> other != app }
            .forEach { other ->
                viewModelScope.launch(Dispatchers.IO) {
                    authRepository.fetchToken(other)
                }
            }

        // Republish every bootstrap so a missing account record self-heals.
        // The local session is canonical; the account's sealed copy is what
        // push and the account picker read. An identity found held for
        // another server only as it was written is refused as above. A start
        // cancelled does not go on to Ready.
        val holder = try {
            publishAccount(identity?.identity, session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failures.log(TAG, "Publishing the account", e)
            null
        }
        if (holder != null && session != null) {
            refuse(session, holder)
            return false
        }
        return true
    }

    /**
     * The rest of the start for [session] that a mint which could not reach
     * the server left undone, once the remint's mint for [app] works: what
     * [startup] reads beside a mint that works, then [settle]. Without it a
     * sign-in whose first mint failed stays bound to no account, with no row
     * on the phone, until the next launch. The stage moves only where what is
     * read says so; a session replaced meanwhile is left to its own start.
     */
    private suspend fun resume(app: String, session: String?) {
        if (session == null || sessionManager.currentToken.first() != session) return
        val identity = catching { authRepository.getIdentityInfo() }
            .onFailure { e -> Failures.log(TAG, "Reading the identity after the remint", e) }
            .getOrNull()
        catching { preferencesManager.refresh() }
        if (sessionManager.currentToken.first() != session) return
        when {
            identity?.status?.status == "closing" -> _stage.value = AuthStage.NeedsReactivation(identity.status.purge)
            identity != null && identity.identity.identity.isBlank() -> {
                identifying = session
                _stage.value = AuthStage.NeedsIdentity
            }
            else -> settle(app, session, identity)
        }
    }

    /**
     * Retry the app's token mint after a transport failure, backing off to once
     * a minute, and once it works finish the start ([resume]). A 401 clears
     * [session], the session the start was for, which flips the stage back to
     * login, unless another has been put in its place since; a session with no
     * identity yet goes to making one. A mint the session was replaced during
     * ([AuthRepository.Replaced]) ends the retries: each would then be for the
     * session in its place, whose own start mints.
     */
    private fun remintWhenReachable(app: String, session: String?) {
        remint?.cancel()
        remint = viewModelScope.launch(Dispatchers.IO) {
            var wait = 5_000L
            while (true) {
                delay(wait)
                val result = authRepository.fetchToken(app, fresh = true)
                if (result.isSuccess) {
                    resume(app, session)
                    return@launch
                }
                val failure = result.exceptionOrNull()
                if (failure is AuthRepository.Replaced) return@launch
                if (failure is ApiException && failure.code == 401) {
                    sessionManager.clearIfHeld(session)
                    return@launch
                }
                if (identityRequired(failure)) {
                    identifying = session
                    _stage.value = AuthStage.NeedsIdentity
                    return@launch
                }
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        }
    }

    /**
     * Refuse the sign-in whose session is [session]: the account it signs in
     * is the phone's for [holder], another server. The user is told which,
     * and the session goes. The stage goes first, as in logout, so the
     * observer above does not take the dropped session for a sign-out and
     * take up the account bound before.
     */
    private suspend fun refuse(session: String, holder: String) {
        Log.w(TAG, "The server answers with an identity held for another server; not signing in")
        _stage.value = login(MochiError.Local(R.string.auth_error_other_server, listOf(shown(holder))))
        // Not the remint refusing it ([resume]): cancelled, it would not
        // drop the session.
        val running = currentCoroutineContext()[Job]
        remint?.takeIf { job -> job !== running }?.cancel()
        sessionManager.dropSession(session)
    }

    /**
     * [server], as another app may have stored it, as the user is shown it:
     * its origin, or its host alone for one carrying a user name or password
     * or one that does not parse, so no credential reaches the screen. It is
     * isolated for its direction, so a right-to-left message keeps its own
     * order around it.
     */
    private fun shown(server: String): String {
        val safe = serverOrigin(server)
            ?: server.trim().toHttpUrlOrNull()?.host
            ?: MochiAccount.host(server.substringAfterLast('@'))
        return BidiFormatter.getInstance().unicodeWrap(safe)
    }

    /**
     * Write or refresh the phone's account for this identity, which the sync
     * adapters, the account picker and push read, with [session], the session
     * it was read for: one replaced since is not bound. Best-effort.
     *
     * @return the server the phone holds the identity for, when the account
     *   was refused as that server's ([MochiAccount.upsert]): held for it
     *   since the start checked, the binding made here is undone, and the
     *   caller refuses the sign-in, which would otherwise stay bound to that
     *   account with this server's session. Null otherwise.
     */
    private suspend fun publishAccount(identity: Identity?, session: String?): String? {
        if (session == null) return null
        val server = sessionManager.serverUrl.first()
        if (identity == null || identity.identity.isBlank()) return null

        // Not cancellable from the binding to its undoing: a start cancelled
        // between them, as leaving the app cancels it, would leave an account
        // refused as another server's bound, with this server's session.
        return withContext(NonCancellable) {
            // A session kept for one account and answering for another is
            // stored under neither: that would hand the second account the
            // first's.
            // An account signed out while this session's account was not yet
            // known goes as it is learnt, and its push with it.
            if (!sessionManager.bindSession(session, identity.identity)) {
                Log.w(TAG, "The session answers for another account than it was kept for; not publishing it")
                return@withContext null
            }

            // Write the local binding before the best-effort AccountManager
            // upsert: an addAccountExplicitly failure must not leave
            // boundIdentity empty.
            val previous = sessionManager.getBoundIdentity()
            sessionManager.setBoundAccount(identity.identity)

            val displayName = identity.name.takeIf { it.isNotBlank() }
                ?: identity.email.takeIf { it.isNotBlank() }
                ?: ""
            val written = runCatching {
                MochiAccount.upsert(
                    context,
                    identity = identity.identity,
                    name = displayName,
                    email = identity.email,
                    server = server,
                    fingerprint = identity.fingerprint.takeIf { it.isNotBlank() },
                    session = session
                )
            }.onFailure { e -> Log.e(TAG, "Account upsert failed", e) }.getOrNull()
            if (written != false) return@withContext null
            val holder = MochiAccount.elsewhere(context, identity.identity, server) ?: return@withContext null
            sessionManager.unbind(identity.identity, previous)
            holder
        }
    }

    private companion object {
        const val TAG = "AppBootstrap"
    }
}

/**
 * The stage once the Activity has been asked to rebuild for a new locale: the
 * same Ready, its epoch kept so the app's saved state survives, no longer
 * asking for the rebuild.
 */
internal fun AuthStage.localeApplied(): AuthStage =
    if (this is AuthStage.Ready && recreateForLocale) copy(recreateForLocale = false) else this

/** What the start-up requests decided. */
internal sealed class Startup {
    /** The session is dead: the mint answered 401. */
    object SignedOut : Startup()

    /** The account is being closed; the reactivation interstitial comes first. */
    data class Closing(val purge: Long) : Startup()

    /** The account has no identity yet; making one comes first. */
    object NeedsIdentity : Startup()

    /**
     * The session was replaced while the token was minted
     * ([AuthRepository.Replaced]): the start is for a session no longer
     * held, and decides nothing.
     */
    object Stale : Startup()

    /**
     * Go on to Ready, with the identity when it was read. [unreachable] when
     * the mint could not reach the server, [failure] saying why.
     */
    data class Continue(
        val identity: IdentityInfo?,
        val unreachable: Boolean = false,
        val failure: Throwable? = null,
    ) : Startup()
}

/**
 * Whether a token mint was refused because the session has no identity yet:
 * core answers 403 `identity_required` rather than mint a token that would
 * start working the moment one exists. An older core mints instead, and the
 * identity read finds none.
 */
internal fun identityRequired(failure: Throwable?): Boolean =
    failure is ApiException && failure.code == 403 && failure.apiError.error == "identity_required"

/**
 * The start-up requests, sent together rather than one after another: the
 * app token's mint, the identity read and the preferences warm-up. Each was a
 * round trip in series behind the spinner, four or five of them with the
 * warm-up's own, before a first screen that may have a cached copy to show.
 * The preferences are waited for as well: only the theme's colours and the
 * language are kept on the phone, so without them the first screen would
 * draw with the default appearance, font size and formats and switch a round
 * trip later - and sent alongside the rest they add no round trip of their
 * own. A 401 from the mint signs out, "closing" shows the reactivation
 * interstitial, an account that read as having no identity, or whose mint was
 * refused for want of one, goes to making one - a read that failed is not
 * taken for that - a mint the session was replaced during decides nothing,
 * and any other failure goes on with the cached credentials; each abandons
 * whatever is still in flight,
 * which after a transport failure would only spend its connect timeout on the
 * spinner.
 */
internal suspend fun startup(
    mint: suspend () -> Result<String>,
    identity: suspend () -> IdentityInfo?,
    preferences: suspend () -> Unit,
): Startup = coroutineScope {
    val warm = async { catching { preferences() } }
    val read = async { identity() }
    val result = mint()
    val failure = result.exceptionOrNull()
    if (failure is ApiException && failure.code == 401) {
        read.cancel()
        warm.cancel()
        return@coroutineScope Startup.SignedOut
    }
    if (identityRequired(failure)) {
        read.cancel()
        warm.cancel()
        return@coroutineScope Startup.NeedsIdentity
    }
    if (failure is AuthRepository.Replaced) {
        read.cancel()
        warm.cancel()
        return@coroutineScope Startup.Stale
    }
    if (failure != null) {
        read.cancel()
        warm.cancel()
        return@coroutineScope Startup.Continue(null, unreachable = true, failure = failure)
    }
    val info = read.await()
    if (info?.status?.status == "closing") {
        warm.cancel()
        return@coroutineScope Startup.Closing(info.status.purge)
    }
    if (info != null && info.identity.identity.isBlank()) {
        warm.cancel()
        return@coroutineScope Startup.NeedsIdentity
    }
    // The scope ends only once the preferences have answered too.
    Startup.Continue(info)
}
