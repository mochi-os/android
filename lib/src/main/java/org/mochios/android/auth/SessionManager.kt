// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.content.Context
import coil3.SingletonImageLoader
import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mochios.android.account.MochiAccount
import org.mochios.android.files.Staging
import org.mochios.android.push.MochiPushClient
import org.mochios.android.sync.CalendarsSync
import org.mochios.android.sync.ContactsSync
import org.mochios.android.ui.auth.NetworkStore
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.util.AttachmentOpener
import org.mochios.android.util.isServerOrigin
import org.mochios.android.util.originOf
import org.mochios.android.util.serverOrigin
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "mochi_session")

@Singleton
class SessionManager internal constructor(
    private val context: Context,
    vault: Vault = Keystore(KEYSTORE_ALIAS),
    private val removed: (String) -> Unit,
) {

    /**
     * [removed] hears each account taken off the phone, once the change that
     * takes it is done, whichever sign-out it is: the UnifiedPush registration
     * made for it is retired ([MochiPushClient.unregister]). Kept, the
     * distributor would keep the account's instance and keys, and go on
     * decrypting and showing what a server still pushes to it after it has
     * gone. A test hears which, and may hand in the vault values are sealed
     * with.
     */
    @Inject constructor(@ApplicationContext context: Context) :
        this(context, removed = { identity -> MochiPushClient.unregister(context, identity) })

    companion object {
        private val KEY_SERVER_URL = stringPreferencesKey("server_url")
        private val KEY_SESSION_COOKIE = stringPreferencesKey("session_cookie")
        // The identity the session signs in, once known: see bindSession.
        private val KEY_SESSION_IDENTITY = stringPreferencesKey("session_identity")
        private val KEY_TOKEN_NAMES = stringSetPreferencesKey("token_names")
        private val KEY_THEME_HUE = stringPreferencesKey("theme_hue")
        private val KEY_THEME_CHROMA = stringPreferencesKey("theme_chroma")
        private val KEY_THEME_HUE_BG = stringPreferencesKey("theme_hue_bg")
        private val KEY_OAUTH_VERIFIER = stringPreferencesKey("oauth_verifier")
        private val KEY_OAUTH_NONCE = stringPreferencesKey("oauth_nonce")
        private val KEY_OAUTH_RETURN_CODE = stringPreferencesKey("oauth_return_code")
        private val KEY_OAUTH_RETURN_ERROR = stringPreferencesKey("oauth_return_error")
        // A LINK ceremony keeps its own slots: shared ones would let the login
        // collector consume a link return, or either overwrite the other.
        private val KEY_OAUTH_LINK_VERIFIER = stringPreferencesKey("oauth_link_verifier")
        private val KEY_OAUTH_LINK_NONCE = stringPreferencesKey("oauth_link_nonce")
        private val KEY_OAUTH_LINK_RETURN_CODE = stringPreferencesKey("oauth_link_return_code")
        private val KEY_OAUTH_LINK_RETURN_ERROR = stringPreferencesKey("oauth_link_return_error")
        private val KEY_OAUTH_GRANT_VERIFIER = stringPreferencesKey("oauth_grant_verifier")
        private val KEY_OAUTH_GRANT_NONCE = stringPreferencesKey("oauth_grant_nonce")
        private val KEY_OAUTH_GRANT_RETURN_CODE = stringPreferencesKey("oauth_grant_return_code")
        private val KEY_OAUTH_GRANT_RETURN_ERROR = stringPreferencesKey("oauth_grant_return_error")
        private val KEY_BOUND_IDENTITY = stringPreferencesKey("bound_identity")
        // The accounts signed out while a session not yet known to be theirs
        // was held: see dropAccount.
        private val KEY_LEAVING = stringSetPreferencesKey("leaving")
        // Written by releases before this one and read by none: dropped on the
        // next binding.
        private val KEY_BOUND_SERVER = stringPreferencesKey("bound_server")
        private const val TOKEN_PREFIX = "token_"
        /** The server's session cookie. */
        private const val SESSION = "session"
        /** The session cookie as core names it for a browser over HTTPS, which it reads first. */
        private const val HOSTED_SESSION = "__Host-session"
        // How each cached token was asked for: Token.form.
        private const val FORM_PREFIX = "form_"
        private const val DEFAULT_SERVER_URL = "https://mochi-os.org"
        private const val KEYSTORE_ALIAS = "mochi.credentials"

        /** How long, in ms, a session kept waits on [vacant]'s work before it is kept anyway. */
        internal const val PATIENCE = 5_000L

        /**
         * What signing out keeps: where the app points and the theme that
         * server gave, which are the server's and not the session's. Emptied,
         * the next sign-in would go to mochi-os.org, with nothing on screen
         * saying so when the server step is already behind the user.
         */
        private val KEPT = setOf(KEY_SERVER_URL, KEY_THEME_HUE, KEY_THEME_CHROMA, KEY_THEME_HUE_BG)
    }

    data class ThemeAnchors(val hue: Float, val chroma: Float, val hueBg: Float)

    private val dataStore = context.dataStore

    // The bearer credentials below are wrapped with an AndroidKeyStore key, so
    // a copy of this DataStore file is not a usable session. The layout is
    // unchanged: only the values are wrapped, and a value written before this
    // existed still reads (see Sealed.open). A test hands in its own vault.
    private val sealed = Sealed(vault)

    val themeAnchors: Flow<ThemeAnchors?> = dataStore.data.map { prefs ->
        val hue = prefs[KEY_THEME_HUE]?.toFloatOrNull() ?: return@map null
        val chroma = prefs[KEY_THEME_CHROMA]?.toFloatOrNull() ?: return@map null
        val hueBg = prefs[KEY_THEME_HUE_BG]?.toFloatOrNull() ?: return@map null
        ThemeAnchors(hue, chroma, hueBg)
    }

    suspend fun saveTheme(hue: Float, chroma: Float, hueBg: Float) {
        dataStore.edit { prefs ->
            prefs[KEY_THEME_HUE] = hue.toString()
            prefs[KEY_THEME_CHROMA] = chroma.toString()
            prefs[KEY_THEME_HUE_BG] = hueBg.toString()
        }
    }

    val serverUrl: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL
    }

    private val held = MutableStateFlow(runBlocking { dataStore.data.first()[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL })

    /**
     * The server address, held in memory: read once as this is made, and set
     * as [setServerUrl], the address's one writer, stores it. Not followed
     * from the store as well: an emission of the store arriving after
     * [setServerUrl] had set it put the server before back, and the cookie
     * jar sent the session held there. For the image pipeline and the
     * players, which ask on the main thread for every request, and for
     * anything else that needs it without a suspension.
     */
    val server: StateFlow<String> = held.asStateFlow()

    // The identity the session held signs in, once known.
    private val signed = MutableStateFlow(runBlocking { dataStore.data.first()[KEY_SESSION_IDENTITY] })

    private val named = MutableStateFlow(name(signed.value, held.value))

    /**
     * The account the session held signs in, once known, held in memory: its
     * identity and the server's origin, as one opaque name, so an identity
     * one server claims is never taken for the same identity on another. It
     * is unnamed before the session is replaced, and names an account only
     * once that account's session is in place, so a request made for one
     * account, which the image loader files under its name, is never sent
     * with another's credential ([org.mochios.android.api.OWNED]).
     */
    val account: StateFlow<String?> = named.asStateFlow()

    // Guards [held], [signed] and [named], so the name always describes the other two.
    private val naming = Any()

    /**
     * The server held and the account named on it ([server], [account]),
     * read together: read apart, a change of server between the two would
     * pair one server with another's account.
     */
    fun holding(): Pair<String, String?> = synchronized(naming) { held.value to named.value }

    /**
     * Held through the whole of each change to the session, the server and
     * the account named ([saveSession], [bindSession], [setServerUrl],
     * [signOut], [clearIfHeld], [clearIfBound], [dropSession], [dropAccount]),
     * so none interleaves another.
     * Not reentrant: none of them calls another.
     */
    private val changing = Mutex()

    /**
     * Held through each session kept ([saveSession]), taken before
     * [changing], and through [vacant]'s work, for up to [PATIENCE], so a
     * sign-in waits for what is undone while no session is held. Not
     * [changing] itself: that work may wait on a request answered 401, whose
     * sign-out ([clearIfHeld]) waits on [changing].
     */
    private val entering = Mutex()

    /**
     * Moves on each time the session held is replaced or dropped
     * ([saveSession], [setServerUrl] to another server, [signOut],
     * [clearIfHeld], [clearIfBound], [dropSession]), once the edit of the store that does it
     * has landed, under [changing]. Held in memory only. What was asked for
     * under one session is kept only while it has not moved and the session
     * is still the one it was asked under ([moment], [current], [keepToken],
     * [saveSession]'s `expected`): comparing the sessions alone takes an
     * account switched away from and back to, whose session reads the same
     * again, for one that never left.
     *
     * Never moved inside the edit: the store goes on handing out the session
     * before until its write lands, and a request sent with that session in
     * between, under the generation after, would be kept as the next
     * session's.
     */
    @Volatile
    var generation = 0L
        private set

    /**
     * The [generation] and the session held, as one reader saw them: see
     * [moment]. The session is held as its [digest] alone, null for none: a
     * moment is kept with what was asked for under it (the asset tokens and
     * the identity read), which signing out does not empty, and the session
     * is a credential.
     */
    data class Moment(val generation: Long, val digest: String?)

    /**
     * The [generation], then the session held, read in that order: a session
     * replaced after the generation was read is told by [current], which
     * reads them the other way round. What is asked for under the moment is
     * kept only while [current] says it stands.
     */
    suspend fun moment(): Moment {
        val generation = generation
        return Moment(generation, digest(stored()))
    }

    /**
     * Whether [moment] still stands: the session it read is the one held, and
     * the generation has not moved. The session is read first: a request sent
     * after [moment] with another session, which was then replaced by the
     * one [moment] read, moved the generation before that second change could
     * begin, so the two are never both found as they were.
     */
    suspend fun current(moment: Moment): Boolean {
        val digest = digest(stored())
        return digest == moment.digest && generation == moment.generation
    }

    /** [session]'s SHA-256 digest, by which a [Moment] tells it; null for none. */
    private fun digest(session: String?): String? = session?.let { value ->
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    /** Hold [address] as the server and [identity] as the session's, and name the account they make. */
    private fun hold(address: String, identity: String?) {
        synchronized(naming) {
            held.value = address
            signed.value = identity
            named.value = name(identity, address)
        }
    }

    /** Hold [address] as the server, for the identity held. */
    private fun point(address: String) {
        synchronized(naming) { hold(address, signed.value) }
    }

    /** Name [identity] as the session's, on the server held. */
    private fun sign(identity: String?) {
        synchronized(naming) { hold(held.value, identity) }
    }

    /** [account] for [identity] on [address]: null for no identity. */
    private fun name(identity: String?, address: String): String? =
        identity?.let { known -> "$known ${serverOrigin(address) ?: address}" }

    val isAuthenticated: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_SESSION_COOKIE] != null
    }

    val currentToken: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_SESSION_COOKIE]?.let { sealed.open(it) }
    }

    /**
     * Point the client at [url], stored as its origin ([serverOrigin]): a
     * path, query or fragment typed or pasted with it is dropped. A different
     * origin invalidates the session cookie and every per-app token, dropped
     * in the same transaction. "Different" is an origin comparison, so a
     * trailing slash or explicit :443 is not a sign-out.
     *
     * Not cancellable once the address is accepted, as [signOut] is not: the
     * store can take the edit and still hand a caller cancelled as it waited
     * the cancellation, and the [generation] would then not move, nor the new
     * server be held, with the session already gone from the store.
     *
     * @throws IllegalArgumentException for an address that does not parse or
     *   carries a user name or password.
     */
    suspend fun setServerUrl(url: String) {
        val server = requireNotNull(serverOrigin(url)) { "not a server address" }
        withContext(NonCancellable) {
            var gone: Set<String> = emptySet()
            changing.withLock {
                var changed = false
                dataStore.edit { prefs ->
                    val previous = prefs[KEY_SERVER_URL]
                    prefs[KEY_SERVER_URL] = server
                    if (previous == null) return@edit
                    val parsed = server.toHttpUrlOrNull()
                    if (parsed != null && isServerOrigin(parsed, previous)) return@edit
                    changed = true
                    dropTokens(prefs)
                    prefs.remove(KEY_SESSION_COOKIE)
                    prefs.remove(KEY_SESSION_IDENTITY)
                    // The binding names an identity on the old server. Left in place, a
                    // surviving AccountManager row is adopted and points us back at it.
                    prefs.remove(KEY_BOUND_IDENTITY)
                    // The accounts signed out while the session dropped here was
                    // held, not yet known to be theirs ([dropAccount]), go as they
                    // do when it is dropped ([dropSession]).
                    gone = prefs[KEY_LEAVING].orEmpty()
                    prefs.remove(KEY_LEAVING)
                }
                if (!changed) {
                    point(server)
                    return@withLock
                }
                generation++
                hold(server, null)
                cookieStore.clear()
                sealed.forget()
                forgetAccount()
                for (identity in gone) remove(identity)
            }
            announce(gone)
        }
    }

    /**
     * Keep [cookie] as the session, minted by [origin] for [identity] when
     * that is known: an account switched to names its own, and a sign-in
     * learns it from the identity read that follows ([bindSession]). This is
     * the only way a session is kept: one a response sets is not taken
     * ([cookieJar]).
     *
     * False, and nothing kept, unless [origin] is the server held when it is
     * stored: another server chosen since would otherwise be sent the
     * session. False too when [expected], the [generation] a sign-in read as
     * it asked, has moved since: another account taken up on the same server
     * meanwhile would otherwise be replaced by an answer that came late.
     *
     * The account held is unnamed ([account]) before the session is replaced,
     * so no request made for it is sent with the next one's credential. The
     * apps' tokens go unless the session is the same account's: core refuses
     * a token naming another user than the session. Other hosts' cookies go
     * too, so a host whose images both accounts load cannot tell it is one
     * phone. So does a sign-in ceremony still waiting on the browser: its
     * return, however late, would sign in over the session kept here.
     *
     * Not cancellable, from waiting for [changing] on, as [signOut] is not:
     * the store can take the edit and still hand a caller cancelled as it
     * waited the cancellation, and the [generation] would then not move, nor
     * the account be named, with the session already replaced in the store.
     *
     * Waits while [vacant] undoes what no session needs, for up to [PATIENCE].
     */
    suspend fun saveSession(cookie: String, identity: String? = null, origin: String, expected: Long? = null): Boolean = withContext(NonCancellable) {
        entering.withLock { keep(cookie, identity, origin, expected) }
    }

    /** [saveSession]'s body, run under [entering]. */
    private suspend fun keep(cookie: String, identity: String?, origin: String, expected: Long?): Boolean =
        changing.withLock {
            if (expected != null && expected != generation) return@withLock false
            // The identity the session held signs in, named again on any way
            // out that did not replace the session: an edit that throws (a
            // full disk, a key that will not seal) leaves the store as it was.
            val before = signed.value
            sign(null)
            var kept = false
            try {
                dataStore.edit { prefs ->
                    val previous = prefs[KEY_SESSION_IDENTITY]
                    val minted = origin.toHttpUrlOrNull() ?: return@edit
                    if (!isServerOrigin(minted, prefs[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL)) return@edit
                    if (identity == null || previous != identity) dropTokens(prefs)
                    prefs[KEY_SESSION_COOKIE] = sealed.seal(cookie)
                    if (identity != null) prefs[KEY_SESSION_IDENTITY] = identity else prefs.remove(KEY_SESSION_IDENTITY)
                    // An account taken up again is no longer leaving ([dropAccount]):
                    // left listed, the next binding of another account, or a
                    // sign-out of a session it never held, would take it off the
                    // phone while it is the one signed in.
                    val leaving = prefs[KEY_LEAVING].orEmpty()
                    if (identity != null && identity in leaving) {
                        if (leaving.size == 1) prefs.remove(KEY_LEAVING) else prefs[KEY_LEAVING] = leaving - identity
                    }
                    prefs.remove(KEY_OAUTH_VERIFIER)
                    prefs.remove(KEY_OAUTH_NONCE)
                    kept = true
                }
            } catch (e: Throwable) {
                sign(before)
                throw e
            }
            if (!kept) {
                // The session held is unchanged, and so is its account.
                sign(before)
                return@withLock false
            }
            generation++
            cookieStore.keys.removeIf { stored -> stored.toHttpUrlOrNull()?.let { url -> isServerOrigin(url) } != true }
            sign(identity)
            true
        }

    /** Drops every app's token, and the form each was asked for in. */
    private fun dropTokens(prefs: MutablePreferences) {
        for (app in prefs[KEY_TOKEN_NAMES].orEmpty()) {
            prefs.remove(stringPreferencesKey("$TOKEN_PREFIX$app"))
            prefs.remove(stringPreferencesKey("$FORM_PREFIX$app"))
        }
        prefs.remove(KEY_TOKEN_NAMES)
    }

    /**
     * Bind the session held, [session] as it was read, to [identity], the
     * account the server says it signs in. False when it was kept for another
     * account, or has been replaced since it was read.
     *
     * An account signed out while the session's account was not yet known
     * ([dropAccount]) goes now, unless it is [identity], signed in again:
     * its row, its sealed session and its synced contacts and calendars, and
     * the binding while it names it. [removed] hears each.
     *
     * Not cancellable, from waiting for [changing] on, as [saveSession] is
     * not: a caller cancelled as the binding is written would leave the
     * account unnamed, and the accounts signed out still on the phone.
     */
    suspend fun bindSession(session: String, identity: String): Boolean = withContext(NonCancellable) {
        var leaving: Set<String> = emptySet()
        val bound = changing.withLock {
            var bound = false
            dataStore.edit { prefs ->
                val held = prefs[KEY_SESSION_COOKIE]?.let { sealed.open(it) }
                if (held != session) return@edit
                val owner = prefs[KEY_SESSION_IDENTITY]
                if (owner != null && owner != identity) return@edit
                prefs[KEY_SESSION_IDENTITY] = identity
                leaving = prefs[KEY_LEAVING].orEmpty() - identity
                prefs.remove(KEY_LEAVING)
                if (prefs[KEY_BOUND_IDENTITY] in leaving) prefs.remove(KEY_BOUND_IDENTITY)
                bound = true
            }
            if (bound) sign(identity)
            for (account in leaving) remove(account)
            bound
        }
        announce(leaving)
        bound
    }

    /** Identity (network-unique entity ID) this app is currently bound to. */
    val boundIdentity: Flow<String?> = dataStore.data.map { it[KEY_BOUND_IDENTITY] }

    /**
     * Bind the app to [identity]'s account. Not cancellable, as [saveSession]
     * is not: a caller cancelled as the binding is written would leave what
     * the device held for the account before in place for this one.
     */
    suspend fun setBoundAccount(identity: String) = withContext(NonCancellable) {
        var previous: String? = null
        dataStore.edit { prefs ->
            previous = prefs[KEY_BOUND_IDENTITY]
            prefs[KEY_BOUND_IDENTITY] = identity
            prefs.remove(KEY_BOUND_SERVER)
        }
        // An account adopted from a sibling install arrives without a sign-out
        // here, so what was held for the one before it goes now, though that
        // one was never bound.
        if (previous != identity) forgetAccount()
    }

    /**
     * Forget what the device holds for the account before: the item each app
     * last had open, which the next account would be sent to and not find;
     * the image cache, which serves a held image by its address without
     * asking the server, so the next account would be shown the previous
     * one's avatars and attachments without the server deciding whether it
     * may see them; the documents downloaded to open or share, which the
     * opener hands to a viewer again without asking; and what a save or an
     * upload staged and a process that ended left behind ([Staging]).
     */
    private suspend fun forgetAccount() {
        LastViewedStore.forget(context)
        // What the image loader notes of each copy, before its caches: a
        // refusal given to the account before would fail the next account's
        // loads of an image it may see, and a load in flight answered as the
        // caches are emptied would store its answer in them.
        org.mochios.android.ui.components.RevalidatingCacheStrategy.reset()
        // A cache that cannot be cleared must not stop the sign-out around it.
        runCatching {
            val loader = SingletonImageLoader.get(context)
            loader.memoryCache?.clear()
            withContext(Dispatchers.IO) { loader.diskCache?.clear() }
        }
        runCatching { withContext(Dispatchers.IO) { AttachmentOpener.forget(context) } }
        runCatching { withContext(Dispatchers.IO) { Staging.forget(context) } }
    }

    suspend fun getBoundIdentity(): String? = dataStore.data.first()[KEY_BOUND_IDENTITY]

    /**
     * [app]'s cached token, or null when none is held or the one held was
     * asked for otherwise than [Token.form] says it is now: every reader then
     * goes without it, and the next mint replaces it.
     */
    suspend fun getToken(app: String): String? {
        val prefs = dataStore.data.first()
        val form = prefs[stringPreferencesKey("$FORM_PREFIX$app")] ?: Token.legacy(app)
        if (form != Token.form(app)) return null
        return prefs[stringPreferencesKey("$TOKEN_PREFIX$app")]?.let { sealed.open(it) }
    }

    fun getTokenBlocking(app: String): String? {
        return runBlocking { getToken(app) }
    }

    /**
     * Forget the cached JWT for [app] so the next caller mints a fresh one.
     * Used when the server rejects the token as expired.
     */
    suspend fun clearToken(app: String) {
        sealed.forget()
        dataStore.edit { prefs ->
            prefs.remove(stringPreferencesKey("$TOKEN_PREFIX$app"))
            prefs.remove(stringPreferencesKey("$FORM_PREFIX$app"))
            val names = prefs[KEY_TOKEN_NAMES]?.toMutableSet() ?: mutableSetOf()
            names.remove(app)
            prefs[KEY_TOKEN_NAMES] = names
        }
    }

    /**
     * A token for [app] as a release before forms were recorded cached it,
     * with no form, for lib's tests of that kind of token alone: every token
     * the client keeps goes through [keepToken], which checks the session it
     * was minted under.
     */
    @VisibleForTesting
    internal suspend fun keepFormless(app: String, jwt: String) {
        dataStore.edit { prefs -> store(prefs, app, jwt, null) }
    }

    /**
     * Cache [jwt], minted for [app] under [moment], as [app]'s token, asked
     * for as [Token.form] says, if [moment] still stands: false, and nothing
     * kept, when the session has
     * been replaced since, as the token may then be either account's, even
     * where the session now held reads the same as the one it was asked
     * under. Asked in the same edit that stores it, and the session is
     * replaced in an edit of its own, so no replacement falls between; the
     * session is compared as well as the generation, which moves only once
     * the replacing edit has landed.
     */
    suspend fun keepToken(app: String, jwt: String, moment: Moment): Boolean {
        var kept = false
        dataStore.edit { prefs ->
            if (digest(prefs[KEY_SESSION_COOKIE]?.let { sealed.open(it) }) != moment.digest) return@edit
            if (moment.generation != generation) return@edit
            store(prefs, app, jwt, Token.form(app))
            kept = true
        }
        return kept
    }

    private fun store(prefs: MutablePreferences, app: String, jwt: String, form: String?) {
        prefs[stringPreferencesKey("$TOKEN_PREFIX$app")] = sealed.seal(jwt)
        if (form != null) prefs[stringPreferencesKey("$FORM_PREFIX$app")] = form
        else prefs.remove(stringPreferencesKey("$FORM_PREFIX$app"))
        val names = prefs[KEY_TOKEN_NAMES]?.toMutableSet() ?: mutableSetOf()
        names.add(app)
        prefs[KEY_TOKEN_NAMES] = names
    }

    /**
     * A sign-out the user asked for, if [session] is still the session held,
     * compared under the same lock as the sign-out itself: the session, every
     * app token, the binding, any ceremony in flight and the server or handle
     * a network sign-in began with ([NetworkStore]) go, with the account the
     * session signs in, when that is known ([owner]), and its synced contacts
     * and calendars; the server address and its theme stay ([KEPT]). The
     * account bound is not taken for the session's: a session whose identity
     * read failed is still held beside the binding of the account before it,
     * which is not the one signing out. [removed] hears each account taken
     * off the phone. Answers those accounts: the session's own, when known,
     * and any whose sign-out waited on it ([dropAccount]). Null, and nothing
     * cleared, when another session has been put in its place since it was
     * judged: that one is another account's, and the sign-out would take that
     * account's row and its synced contacts and calendars with it.
     *
     * Not cancellable, from waiting for [changing] on: a caller cancelled
     * part way, as a screen left is, would otherwise leave the store emptied
     * and the account's row and sealed session behind, which the next start
     * signs in with again.
     */
    suspend fun signOut(session: String?): Set<String>? = end(session, forget = true)

    /**
     * A session the server ended (it answered 401), cleared as [signOut]
     * clears one, if it is still the session held. The server or handle a
     * network sign-in began with ([NetworkStore]) stays: the user did not
     * sign out, and the next sign-in on their phone is offered it again, as
     * the web keeps it through a logout the session forced. False, and
     * nothing cleared, when another session has been put in its place.
     */
    suspend fun clearIfHeld(session: String?): Boolean = end(session, forget = false) != null

    /**
     * [signOut] and [clearIfHeld]: [forget] says whether [NetworkStore] goes
     * with the session. A sign-out the user asked for whose session is
     * already gone, with none in its place, still forgets it: a 401 to
     * another request while the sign-out waited clears the session as the
     * server's ending ([clearIfHeld]), which keeps it, and the next person
     * at the phone would be offered the signed-out user's server or handle.
     */
    private suspend fun end(session: String?, forget: Boolean): Set<String>? = withContext(NonCancellable) {
        changing.withLock {
            if (stored() != session) {
                if (forget && stored() == null) NetworkStore.forget(context)
                return@withLock null
            }
            clear(forget)
        }?.also(::announce)
    }

    /**
     * [signOut], for [identity]'s account removed elsewhere (the phone's
     * settings), if the app is still bound to it and the session held is not
     * known to sign in another, compared under the same lock as the sign-out
     * itself. False, and nothing cleared, when another account has been taken
     * up since: its session names it as it is kept, before the binding moves.
     * [removed] hears [identity] too, whose row has gone whether or not the
     * session held is known to be its.
     */
    suspend fun clearIfBound(identity: String): Boolean = withContext(NonCancellable) {
        val gone = changing.withLock {
            val prefs = dataStore.data.first()
            if (prefs[KEY_BOUND_IDENTITY] != identity) return@withLock null
            val owner = prefs[KEY_SESSION_IDENTITY]
            if (prefs[KEY_SESSION_COOKIE] != null && owner != null && owner != identity) return@withLock null
            clear(forget = true) + identity
        }
        gone?.let(::announce)
        gone != null
    }

    /**
     * The session held and the identity it signs in, once known ([owner]),
     * read together. Not a data class: the session is a credential, and a
     * printed occupant would show it.
     */
    class Occupant(val session: String?, val identity: String?)

    suspend fun occupant(): Occupant {
        val prefs = dataStore.data.first()
        val session = prefs[KEY_SESSION_COOKIE]?.let { sealed.open(it) }
        return Occupant(session, owner(prefs, session))
    }

    /**
     * The identity [session], the session [prefs] hold, signs in, once known:
     * the one recorded with it, or, for a session kept by a release that did
     * not record one, the account bound, when that account's row on the phone
     * holds this very session. Null otherwise.
     *
     * No session kept since is taken for such a one: each records its
     * identity once it is known ([saveSession], [bindSession]), and a row is
     * written with a session only after that ([org.mochios.android.ui.AppBootstrapViewModel]'s
     * publishing) or for an account taken up with its identity, so a session
     * without one, kept since, is in no row. Nor is the binding taken alone:
     * it names the account before a session whose identity read failed.
     */
    private fun owner(prefs: Preferences, session: String?): String? {
        prefs[KEY_SESSION_IDENTITY]?.let { known -> return known }
        if (session == null) return null
        val bound = prefs[KEY_BOUND_IDENTITY] ?: return null
        return bound.takeIf { MochiAccount.byIdentity(context, bound)?.session == session }
    }

    // Runs [vacant]'s work, which may go on after the sign-ins it held off
    // have been let through. Not on IO: the work starts on the caller's
    // thread, often the main one, and its own move to IO would be taken as
    // already made and run its file and Firebase calls there.
    private val vacating = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Run [block] if no session is held, with every session kept
     * ([saveSession]) held off until it returns, or for [patience] ms if it
     * takes longer: for what is undone only while no session needs it, such
     * as push torn down at sign-out, which a sign-in landing as it ran would
     * lose. False, and [block] not run, when a session is held. Not
     * cancellable, and nor is [block], which goes on to its end after the
     * wait: push's teardown waits on a configure in flight, whose requests
     * and Firebase calls can take minutes, and a sign-in held off for all of
     * it can neither be cancelled nor move the screen on.
     *
     * [block] starts on the caller's thread and runs there until it first
     * suspends, before the wait begins: whatever it queues for there is
     * queued for before any session can be kept. Push's teardown queues for
     * the lock every configure takes ([org.mochios.android.push.PushTransport.tearDown]),
     * which grants it in turn, so a sign-in let through as it waits, whose
     * configure starts only once its session is kept, has its push set up
     * after the teardown, not taken by it.
     */
    suspend fun vacant(patience: Long = PATIENCE, block: suspend () -> Unit): Boolean = withContext(NonCancellable) {
        entering.withLock {
            if (stored() != null) return@withLock false
            val work = vacating.launch(start = CoroutineStart.UNDISPATCHED) { block() }
            // Timed by the clock, not by the caller's dispatcher.
            withContext(Dispatchers.IO) { withTimeoutOrNull(patience) { work.join() } }
            true
        }
    }

    /**
     * Drop [session], if it is still the session held, with every app token,
     * the other cookies its answers set and the account it names, and nothing
     * else of its own: the binding, the phone's accounts, their sealed
     * sessions and their synced contacts and calendars stay. For a sign-in
     * refused before it was bound, which [signOut] would take the account
     * bound before it with. The accounts signed out while it was held, not
     * yet known to be theirs ([dropAccount]), go as they do with a sign-out
     * ([clear]): it can no longer turn out to be theirs, and left, they would
     * stay on the phone with their sealed sessions, to be offered and signed
     * in with again. [removed] hears each. False, and nothing dropped, when
     * another session has been put in its place since.
     */
    suspend fun dropSession(session: String): Boolean = withContext(NonCancellable) {
        var gone: Set<String> = emptySet()
        val dropped = changing.withLock {
            var dropped = false
            dataStore.edit { prefs ->
                if (prefs[KEY_SESSION_COOKIE]?.let { sealed.open(it) } != session) return@edit
                dropTokens(prefs)
                prefs.remove(KEY_SESSION_COOKIE)
                prefs.remove(KEY_SESSION_IDENTITY)
                gone = prefs[KEY_LEAVING].orEmpty()
                prefs.remove(KEY_LEAVING)
                dropped = true
            }
            if (dropped) {
                generation++
                cookieStore.clear()
                sealed.forget()
                sign(null)
            }
            for (identity in gone) remove(identity)
            dropped
        }
        announce(gone)
        dropped
    }

    /** The session held, as the store has it now. */
    private suspend fun stored(): String? = dataStore.data.first()[KEY_SESSION_COOKIE]?.let { sealed.open(it) }

    /**
     * A sign-out's body ([signOut]), run under [changing]: the accounts taken
     * off the phone, the session's own when known ([owner]) and those signed
     * out while it was not ([dropAccount]). The caller tells [removed] of
     * them, once [changing] is let go. [forget] takes the remembered network
     * sign-in with it ([NetworkStore]), on a sign-out the user made.
     */
    private suspend fun clear(forget: Boolean): Set<String> {
        // Read before the edit: the session and its identity change only
        // under [changing], which is held.
        val before = dataStore.data.first()
        val owner = owner(before, before[KEY_SESSION_COOKIE]?.let { sealed.open(it) })
        var gone: Set<String> = emptySet()
        dataStore.edit { prefs ->
            gone = prefs[KEY_LEAVING].orEmpty() + listOfNotNull(owner)
            for (key in prefs.asMap().keys - KEPT) prefs.remove(key)
        }
        generation++
        // The other cookies the account's responses set go with it.
        cookieStore.clear()
        sealed.forget()
        sign(null)
        forgetAccount()
        // The Mastodon server or Bluesky handle its sign-in began with, which
        // the sign-in screen would offer whoever signs in next: forgotten on a
        // sign-out the user made, kept through a session the server ended, as
        // the web keeps it. Kept across a change of server too, which is no
        // sign-out, so not with forgetAccount.
        if (forget) NetworkStore.forget(context)
        // Only the accounts signed out: another app's, or the one bound
        // before a session whose identity was never read, stay.
        for (identity in gone) remove(identity)
        return gone
    }

    /**
     * Take [identity]'s account off the phone: its synced contacts and
     * calendars first, while the account still names them, then its row and
     * sealed session.
     */
    private suspend fun remove(identity: String) {
        withContext(Dispatchers.IO) {
            ContactsSync.account(context, identity)?.let { ContactsSync.disable(context, it, logout = true) }
            CalendarsSync.account(context, identity)?.let { CalendarsSync.disable(context, it, logout = true) }
        }
        MochiAccount.remove(context, identity)
    }

    /** Tell [removed] of each account in [gone], taken off the phone. */
    private fun announce(gone: Set<String>) {
        for (identity in gone) removed(identity)
    }

    /**
     * Sign [identity]'s account out without touching the session held: its
     * row, its sealed session and its synced contacts and calendars go, and
     * the binding while it still names it. For a sign-out whose session has
     * been replaced since it began ([clearIfHeld] false): the session put in
     * its place, by a sign-in or an account taken up while the sign-out
     * waited on the server, stays with its tokens and everything held for it.
     * Nothing goes while the session held signs [identity] in. Nor while it
     * signs in an account not yet known, which may be [identity] signed in
     * again: [identity] is remembered, and goes once the session is bound to
     * another ([bindSession]), or is signed out or dropped before it is
     * ([signOut], [clearIfHeld], [dropSession]). The binding goes at once all the same:
     * left naming [identity], a start finding no session, once that one has
     * been dropped, would take the account up again with its sealed session.
     * Signed in again, it is bound again as its session is. [removed] hears
     * of the account once it goes.
     *
     * @return whether the account was signed out now.
     */
    suspend fun dropAccount(identity: String): Boolean = withContext(NonCancellable) {
        val dropped = changing.withLock {
            var dropped = false
            dataStore.edit { prefs ->
                if (prefs[KEY_SESSION_COOKIE] != null) {
                    val owner = prefs[KEY_SESSION_IDENTITY]
                    if (owner == identity) return@edit
                    if (owner == null) {
                        prefs[KEY_LEAVING] = prefs[KEY_LEAVING].orEmpty() + identity
                        if (prefs[KEY_BOUND_IDENTITY] == identity) prefs.remove(KEY_BOUND_IDENTITY)
                        return@edit
                    }
                }
                if (prefs[KEY_BOUND_IDENTITY] == identity) prefs.remove(KEY_BOUND_IDENTITY)
                dropped = true
            }
            if (dropped) remove(identity)
            dropped
        }
        if (dropped) announce(setOf(identity))
        dropped
    }

    /**
     * Put [previous] back as the identity bound, if [identity] still is: a
     * binding undone, for a sign-in refused once [identity] had been bound.
     * What the device held while [identity] was bound goes, as it does when
     * [setBoundAccount] moves the binding to another account; not
     * cancellable, as that is not.
     */
    suspend fun unbind(identity: String, previous: String?) = withContext(NonCancellable) {
        var undone = false
        dataStore.edit { prefs ->
            if (prefs[KEY_BOUND_IDENTITY] != identity) return@edit
            if (previous != null) prefs[KEY_BOUND_IDENTITY] = previous else prefs.remove(KEY_BOUND_IDENTITY)
            undone = true
        }
        if (undone && previous != identity) forgetAccount()
    }
    /** Records an outstanding sign-in ceremony. The nonce is written in the same edit
     *  as the verifier, so a return can never see one without the other. */
    suspend fun saveOAuthVerifier(verifier: String, nonce: String? = null) {
        dataStore.edit { prefs ->
            prefs[KEY_OAUTH_VERIFIER] = sealed.seal(verifier)
            if (nonce != null) prefs[KEY_OAUTH_NONCE] = nonce else prefs.remove(KEY_OAUTH_NONCE)
        }
    }

    /**
     * The outstanding ceremony's verifier presence and nonce, from one snapshot
     * so they always describe the same ceremony. Reading does not consume: a
     * consuming check would let an injected return drop the genuine callback
     * behind it.
     */
    data class OAuthCeremony(val hasVerifier: Boolean, val nonce: String?)

    suspend fun oauthCeremony(): OAuthCeremony {
        val prefs = dataStore.data.first()
        return OAuthCeremony(
            hasVerifier = !prefs[KEY_OAUTH_VERIFIER].isNullOrBlank(),
            nonce = prefs[KEY_OAUTH_NONCE],
        )
    }

    suspend fun consumeOAuthVerifier(): String? {
        val prefs = dataStore.data.first()
        val verifier = prefs[KEY_OAUTH_VERIFIER]?.let { sealed.open(it) }
        if (verifier != null) {
            // The nonce goes with it: it authenticates the return for THIS
            // ceremony, and one left behind would be checked against the next.
            dataStore.edit { p ->
                p.remove(KEY_OAUTH_VERIFIER)
                p.remove(KEY_OAUTH_NONCE)
            }
        }
        return verifier
    }

    val oauthReturn: Flow<Pair<String?, String?>> = dataStore.data.map { prefs ->
        prefs[KEY_OAUTH_RETURN_CODE] to prefs[KEY_OAUTH_RETURN_ERROR]
    }

    suspend fun setOAuthReturn(code: String?, error: String?) {
        dataStore.edit { prefs ->
            if (code != null) prefs[KEY_OAUTH_RETURN_CODE] = code else prefs.remove(KEY_OAUTH_RETURN_CODE)
            if (error != null) prefs[KEY_OAUTH_RETURN_ERROR] = error else prefs.remove(KEY_OAUTH_RETURN_ERROR)
        }
    }

    suspend fun clearOAuthReturn() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_OAUTH_RETURN_CODE)
            prefs.remove(KEY_OAUTH_RETURN_ERROR)
        }
    }

    // OAuth LINK ceremony: same shape as the sign-in one above. The server
    // writes the identity link only at the exchange, against this verifier plus
    // our Bearer, so a browser holding the callback cannot write it.

    suspend fun saveOAuthLinkVerifier(verifier: String, nonce: String? = null) {
        dataStore.edit { prefs ->
            prefs[KEY_OAUTH_LINK_VERIFIER] = sealed.seal(verifier)
            if (nonce != null) prefs[KEY_OAUTH_LINK_NONCE] = nonce else prefs.remove(KEY_OAUTH_LINK_NONCE)
        }
    }

    suspend fun oauthLinkCeremony(): OAuthCeremony {
        val prefs = dataStore.data.first()
        return OAuthCeremony(
            hasVerifier = !prefs[KEY_OAUTH_LINK_VERIFIER].isNullOrBlank(),
            nonce = prefs[KEY_OAUTH_LINK_NONCE],
        )
    }

    suspend fun consumeOAuthLinkVerifier(): String? {
        val prefs = dataStore.data.first()
        val verifier = prefs[KEY_OAUTH_LINK_VERIFIER]?.let { sealed.open(it) }
        if (verifier != null) {
            dataStore.edit { p ->
                p.remove(KEY_OAUTH_LINK_VERIFIER)
                p.remove(KEY_OAUTH_LINK_NONCE)
            }
        }
        return verifier
    }

    val oauthLinkReturn: Flow<Pair<String?, String?>> = dataStore.data.map { prefs ->
        prefs[KEY_OAUTH_LINK_RETURN_CODE] to prefs[KEY_OAUTH_LINK_RETURN_ERROR]
    }

    suspend fun setOAuthLinkReturn(code: String?, error: String?) {
        dataStore.edit { prefs ->
            if (code != null) prefs[KEY_OAUTH_LINK_RETURN_CODE] = code else prefs.remove(KEY_OAUTH_LINK_RETURN_CODE)
            if (error != null) prefs[KEY_OAUTH_LINK_RETURN_ERROR] = error else prefs.remove(KEY_OAUTH_LINK_RETURN_ERROR)
        }
    }

    suspend fun clearOAuthLinkReturn() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_OAUTH_LINK_RETURN_CODE)
            prefs.remove(KEY_OAUTH_LINK_RETURN_ERROR)
        }
    }

    // OAuth GRANT ceremony: a capability granted to a connected account, such
    // as calendar access on a Google account. The same shape as the link: the
    // server lands the grant only at the exchange, against this verifier plus
    // the app's Bearer.

    suspend fun saveOAuthGrantVerifier(verifier: String, nonce: String? = null) {
        dataStore.edit { prefs ->
            prefs[KEY_OAUTH_GRANT_VERIFIER] = sealed.seal(verifier)
            if (nonce != null) prefs[KEY_OAUTH_GRANT_NONCE] = nonce else prefs.remove(KEY_OAUTH_GRANT_NONCE)
        }
    }

    suspend fun oauthGrantCeremony(): OAuthCeremony {
        val prefs = dataStore.data.first()
        return OAuthCeremony(
            hasVerifier = !prefs[KEY_OAUTH_GRANT_VERIFIER].isNullOrBlank(),
            nonce = prefs[KEY_OAUTH_GRANT_NONCE],
        )
    }

    suspend fun consumeOAuthGrantVerifier(): String? {
        val prefs = dataStore.data.first()
        val verifier = prefs[KEY_OAUTH_GRANT_VERIFIER]?.let { sealed.open(it) }
        if (verifier != null) {
            dataStore.edit { p ->
                p.remove(KEY_OAUTH_GRANT_VERIFIER)
                p.remove(KEY_OAUTH_GRANT_NONCE)
            }
        }
        return verifier
    }

    val oauthGrantReturn: Flow<Pair<String?, String?>> = dataStore.data.map { prefs ->
        prefs[KEY_OAUTH_GRANT_RETURN_CODE] to prefs[KEY_OAUTH_GRANT_RETURN_ERROR]
    }

    suspend fun setOAuthGrantReturn(code: String?, error: String?) {
        dataStore.edit { prefs ->
            if (code != null) prefs[KEY_OAUTH_GRANT_RETURN_CODE] = code else prefs.remove(KEY_OAUTH_GRANT_RETURN_CODE)
            if (error != null) prefs[KEY_OAUTH_GRANT_RETURN_ERROR] = error else prefs.remove(KEY_OAUTH_GRANT_RETURN_ERROR)
        }
    }

    suspend fun clearOAuthGrantReturn() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_OAUTH_GRANT_RETURN_CODE)
            prefs.remove(KEY_OAUTH_GRANT_RETURN_ERROR)
        }
    }

    /**
     * The identity this device is signed in as, or null when unbound. Blocking
     * for the framework-instantiated callers (broadcast receivers) that have no
     * coroutine to read the flow from.
     */
    fun getBoundIdentityBlocking(): String? {
        return runBlocking {
            dataStore.data.first()[KEY_BOUND_IDENTITY]
        }
    }

    /**
     * The server address. It no longer blocks: it reads [server], and is kept
     * for the callers not yet moved to that.
     */
    fun getServerUrlBlocking(): String = server.value

    private fun getSessionCookieBlocking(): String? {
        return runBlocking {
            dataStore.data.first()[KEY_SESSION_COOKIE]?.let { sealed.open(it) }
        }
    }

    /**
     * In-memory per-origin cookie cache, cleared on a sign-out ([signOut]). Keyed by whole
     * origin:
     * by host alone, a `session` set by `http://host` or `host:8443` reached
     * `https://host`.
     */
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    /** True when [url] is the user's own Mochi server. See [isServerOrigin]. */
    private fun isServerOrigin(url: HttpUrl): Boolean =
        isServerOrigin(url, server.value)

    /**
     * Carries the Mochi session cookie to the user's own server and nowhere
     * else - this jar is shared with the asset client, which fetches arbitrary
     * publisher hosts. Ungated, a hostile image both received the session and
     * could replace it.
     *
     * A `session` cookie is never taken from a response, from any host: the
     * session sent is always the one held ([saveSession]). Core sets it only
     * at sign-in, which keeps it so, and older cores sent it again on each
     * answer; taken from those, an answer to a request sent before an account
     * switch put the last account's session back over the next one's, and a
     * sign-in answered by a server since given up on would be sent to it with
     * every image a peer named there. Nor is a `__Host-session` one, which
     * core reads before the one held.
     */
    val cookieJar: CookieJar = object : CookieJar {

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            // Safe to cache before the origin check now that the bucket is the
            // origin: a foreign origin's cookies can only ever be replayed to
            // that same origin.
            cookieStore[originOf(url)] = cookies.filterNot { cookie -> cookie.name == SESSION || cookie.name == HOSTED_SESSION }.toMutableList()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val stored = cookieStore[originOf(url)]?.toMutableList() ?: mutableListOf()
            if (!isServerOrigin(url)) return stored
            val session = getSessionCookieBlocking() ?: return stored
            val builder = Cookie.Builder()
                .domain(url.host)
                .path("/")
                .name(SESSION)
                .value(session)
            if (url.isHttps) builder.secure()
            stored.add(builder.build())
            return stored
        }
    }
}
