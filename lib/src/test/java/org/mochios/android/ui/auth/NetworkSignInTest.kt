// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import android.accounts.AccountManager
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.account.MochiAccount
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.AuthResult
import org.mochios.android.auth.OAuthPkce
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * Signing in with a Mastodon or Bluesky account: the provider asks for the
 * account's server or handle before anything is begun; the begin carries it
 * with the mobile mode, the app's scheme and its PKCE challenge; and an
 * account nobody holds yet leads to the email step, whose login carries the
 * pending identity's token so it joins the user the login proves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowCleartextPolicy::class])
class NetworkSignInTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var model: AuthViewModel
    private lateinit var repository: AuthRepository
    private val saved = SavedStateHandle()

    @Before
    fun begin() {
        AppContext.set(context)
        FakeKeystore.install()
        server = MockWebServer()
        server.start()
        ShadowCleartextPolicy.hosts = setOf(server.hostName)
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        session = SessionManager(context)
        runBlocking { session.signOut(session.occupant().session) }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        repository = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        model = AuthViewModel(repository, session, PasskeyManager(context, SessionManager(context)), saved)
        server.enqueue(MockResponse().setBody("""{"email": true, "oauth": {"mastodon": true, "bluesky": true, "google": true}}"""))
        model.updateServerUrl(server.url("/").toString().trimEnd('/'))
        model.validateServer()
        until { model.uiState.value.serverValidated }
        server.takeRequest(5, TimeUnit.SECONDS)
    }

    @After
    fun end() {
        // Left running, the model would follow the session store the next test
        // shares, and take that test's sign-in return and verifier.
        model.viewModelScope.cancel()
        ShadowCleartextPolicy.hosts = emptySet()
        server.shutdown()
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out at ${model.uiState.value}" }
            Thread.sleep(10)
        }
    }

    /** The next request the app makes, letting the main thread run meanwhile. */
    private fun take(): RecordedRequest {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            server.takeRequest(10, TimeUnit.MILLISECONDS)?.let { return it }
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "no request was made, at ${model.uiState.value}" }
        }
    }

    private fun body(request: RecordedRequest): JsonObject = JsonParser.parseString(request.body.readUtf8()).asJsonObject

    /** Wait for the begin to answer the consent's address, and take it as the screen does. */
    private fun launched() {
        until { model.uiState.value.oauthLaunchUrl != null && !model.uiState.value.isLoading }
        model.consumeOAuthLaunchUrl()
    }

    /** Ask [provider] for [value] and begin, answering the begin; the begin's request. */
    private fun beginNetwork(provider: String, value: String): RecordedRequest {
        model.startOAuth(provider, "mochi")
        model.updateNetworkValue(value)
        server.enqueue(MockResponse().setBody("""{"url": "https://consent.example/authorize", "nonce": "n1"}"""))
        model.confirmNetworkPrompt()
        val request = take()
        launched()
        return request
    }

    /** Begin a Mastodon sign-in and return to the app with an exchange answering [answer]. */
    private fun returnFrom(answer: String): RecordedRequest {
        beginNetwork("mastodon", "mastodon.example")
        server.enqueue(MockResponse().setBody(answer))
        runBlocking { session.setOAuthReturn("exchange-1", null) }
        return take()
    }

    /** Verify an emailed code, the server answering a signed-in account with [answer]; the request. */
    private fun verify(answer: String = """{"has_identity": true}"""): RecordedRequest {
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody(answer))
        model.consumeAuthComplete()
        model.updateCode("123456")
        model.verifyCode()
        val request = take()
        until { model.uiState.value.authComplete || model.uiState.value.error != null }
        return request
    }

    @Test
    fun `a network provider asks for its server or handle before it begins`() {
        model.startOAuth("mastodon", "mochi")
        assertEquals("THE POINT: Mastodon asks", "mastodon", model.uiState.value.networkPrompt)
        assertEquals(NetworkAsks.SERVER, networkAsks("mastodon"))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("THE POINT: nothing is begun before it is answered", server.takeRequest(200, TimeUnit.MILLISECONDS))
        model.dismissNetworkPrompt()
        assertNull(model.uiState.value.networkPrompt)

        model.startOAuth("bluesky", "mochi")
        assertEquals("THE POINT: Bluesky asks", "bluesky", model.uiState.value.networkPrompt)
        assertEquals(NetworkAsks.HANDLE, networkAsks("bluesky"))
        // Nothing typed begins nothing.
        model.confirmNetworkPrompt()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        model.dismissNetworkPrompt()

        // CONTROL: another provider asks nothing and begins at once.
        server.enqueue(MockResponse().setBody("""{"url": "https://accounts.example/authorize", "nonce": "n1"}"""))
        model.startOAuth("google", "mochi")
        assertNull(model.uiState.value.networkPrompt)
        val request = take()
        assertEquals("/_/auth/oauth/google/begin", request.path)
        val sent = body(request)
        assertFalse(sent.has("server") || sent.has("handle"))
    }

    @Test
    fun `the begin carries the server or handle with the mode, scheme and challenge`() {
        val mastodon = beginNetwork("mastodon", " mastodon.example ")
        assertEquals("/_/auth/oauth/mastodon/begin", mastodon.path)
        val sent = body(mastodon)
        assertEquals("THE POINT: the server, trimmed", "mastodon.example", sent.get("server")?.asString)
        assertFalse("a Mastodon sign-in names no handle", sent.has("handle"))
        assertEquals("THE POINT: the mobile mode", "mobile", sent.get("mode")?.asString)
        assertEquals("THE POINT: the app's scheme", "mochi", sent.get("scheme")?.asString)
        val verifier = runBlocking { session.consumeOAuthVerifier() }
        assertEquals("THE POINT: the challenge of the verifier held", OAuthPkce.challengeFor(checkNotNull(verifier)), sent.get("challenge")?.asString)
        assertNull("the prompt closes", model.uiState.value.networkPrompt)

        val bluesky = body(beginNetwork("bluesky", "alice.bsky.social"))
        assertEquals("THE POINT: the handle", "alice.bsky.social", bluesky.get("handle")?.asString)
        assertFalse("a Bluesky sign-in names no server", bluesky.has("server"))
        assertEquals("mobile", bluesky.get("mode")?.asString)
    }

    @Test
    fun `an account nobody holds leads to the email step, whose login carries its token`() {
        val exchange = body(returnFrom("""{"pending": true, "network": "mastodon", "token": "pending-token"}"""))
        assertEquals("exchange-1", exchange.get("code")?.asString)
        assertFalse("CONTROL: no token is held before the return", exchange.has("network"))
        until { model.uiState.value.networkPending != null }
        assertEquals("THE POINT: the email step, for the Mastodon account", "mastodon", model.uiState.value.networkPending)
        assertFalse("nobody is signed in", model.uiState.value.authComplete)
        assertFalse(model.uiState.value.isLoading)
        assertNull("no session is kept", runBlocking { session.currentToken.first() })
        model.consumeNetworkPending()
        assertNull(model.uiState.value.networkPending)
        assertEquals("THE POINT: the email step names the network while its token is held", "mastodon", model.uiState.value.networkHeld)

        val login = body(verify())
        assertEquals("THE POINT: the login carries the pending identity's token", "pending-token", login.get("network")?.asString)
        assertTrue(model.uiState.value.authComplete)
        assertNull("THE POINT: a spent token is named no more", model.uiState.value.networkHeld)

        // Spent by the login: the next carries none.
        assertFalse("THE POINT: a spent token is not sent again", body(verify()).has("network"))
    }

    @Test
    fun `the token rides on another provider's exchange, and a restart drops it`() {
        returnFrom("""{"pending": true, "network": "mastodon", "token": "pending-token"}""")
        until { model.uiState.value.networkPending != null }

        // Signing in with another provider instead carries it on the exchange.
        server.enqueue(MockResponse().setBody("""{"url": "https://accounts.example/authorize", "nonce": "n2"}"""))
        model.startOAuth("google", "mochi")
        take()
        launched()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": "exchange_verifier_mismatch"}"""))
        runBlocking { session.setOAuthReturn("exchange-2", null) }
        assertEquals("THE POINT: the exchange carries the token", "pending-token", body(take()).get("network")?.asString)
        until { model.uiState.value.error != null }

        // The flow starting again drops it.
        assertEquals("CONTROL: held until the restart", "mastodon", model.uiState.value.networkHeld)
        model.resetForLogin()
        assertNull("THE POINT: a restarted flow names no network", model.uiState.value.networkHeld)
        assertFalse("THE POINT: a restarted flow carries no token", body(verify()).has("network"))
    }

    @Test
    fun `the token is bound to its exchange's verifier, which every login carrying the token carries`() {
        val exchange = body(returnFrom("""{"pending": true, "network": "mastodon", "token": "pending-token"}"""))
        val verifier = checkNotNull(exchange.get("verifier")?.asString)
        assertEquals("the exchange names its code and verifier alone", setOf("code", "verifier"), exchange.keySet())
        until { model.uiState.value.networkPending != null }
        model.consumeNetworkPending()

        // Another provider's exchange carries both.
        server.enqueue(MockResponse().setBody("""{"url": "https://accounts.example/authorize", "nonce": "n2"}"""))
        model.startOAuth("google", "mochi")
        take()
        launched()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": "exchange_verifier_mismatch"}"""))
        runBlocking { session.setOAuthReturn("exchange-2", null) }
        val other = body(take())
        assertEquals("pending-token", other.get("network")?.asString)
        assertEquals("THE POINT: another provider's exchange carries the token's verifier", verifier, other.get("proof")?.asString)
        assertTrue("and its own", other.get("verifier")?.asString != verifier)
        until { model.uiState.value.error != null }

        // The emailed code's login carries both.
        val login = body(verify())
        assertEquals("pending-token", login.get("network")?.asString)
        assertEquals("THE POINT: the login carries the token's verifier", verifier, login.get("proof")?.asString)
        // Spent by the login: the next carries neither.
        assertFalse("THE POINT: a spent token's verifier is not sent again", body(verify()).has("proof"))
    }

    @Test
    fun `the authenticator, a recovery code and a partial login carry the token's verifier`() {
        val verifier = checkNotNull(body(returnFrom("""{"pending": true, "network": "mastodon", "token": "pending-token"}""")).get("verifier")?.asString)
        until { model.uiState.value.networkPending != null }
        model.consumeNetworkPending()
        model.updateEmail("alice@example.com")

        /** The next login's request, refused so the token stays held. */
        fun refused(login: () -> Unit): JsonObject {
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": "invalid_credentials"}"""))
            login()
            val sent = body(take())
            until { model.uiState.value.error != null && !model.uiState.value.isLoading }
            return sent
        }
        val totp = refused { model.updateTotpCode("123456"); model.verifyTotp() }
        assertEquals("pending-token", totp.get("network")?.asString)
        assertEquals("THE POINT: the authenticator", verifier, totp.get("proof")?.asString)
        val recovery = refused { model.updateRecoveryCode("RECOVERY1"); model.verifyRecoveryCode() }
        assertEquals("pending-token", recovery.get("network")?.asString)
        assertEquals("THE POINT: a recovery code", verifier, recovery.get("proof")?.asString)

        // A login that asks for another factor keeps the token for the one that completes it.
        server.enqueue(MockResponse().setBody("""{"mfa": true, "partial": "partial-1", "remaining": ["totp"]}"""))
        model.updateCode("123456")
        model.verifyCode()
        take()
        until { model.uiState.value.mfaPartial != null }
        val partial = refused { model.updateMfaTotpCode("654321"); model.completeMfa() }
        assertEquals("partial-1", partial.get("partial")?.asString)
        assertEquals("pending-token", partial.get("network")?.asString)
        assertEquals("THE POINT: a partial login", verifier, partial.get("proof")?.asString)
    }

    @Test
    fun `a login that leads to the identity step spends the token`() {
        returnFrom("""{"pending": true, "network": "bluesky", "token": "pending-token"}""")
        until { model.uiState.value.networkPending != null }
        model.consumeNetworkPending()
        assertEquals("bluesky", model.uiState.value.networkHeld)

        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody("""{"has_identity": false}"""))
        model.updateCode("123456")
        model.verifyCode()
        assertEquals("the login carries the token", "pending-token", body(take()).get("network")?.asString)
        until { model.uiState.value.needsIdentity }
        assertNull("THE POINT: the identity step names no network", model.uiState.value.networkHeld)
    }

    /** Hold a pending Mastodon identity, as a sign-in with an account nobody holds leaves it. */
    private fun hold() {
        returnFrom("""{"pending": true, "network": "mastodon", "token": "pending-token"}""")
        until { model.uiState.value.networkPending != null }
        model.consumeNetworkPending()
        assertEquals("CONTROL: the account is held", "mastodon", model.uiState.value.networkHeld)
    }

    // The user leaves for their mail app to fetch the emailed code, and the
    // system ends the process meanwhile: the view model comes back from the
    // activity's saved state, still holding the account, and the login that
    // follows carries its token and proof, and says if it was not added.
    @Test
    fun `a held account outlives the process, and the login after carries it`() {
        hold()
        val restoring = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        val restored = AuthViewModel(repository, session, PasskeyManager(context, SessionManager(context)), restoring)
        model.viewModelScope.cancel()
        model = restored
        assertEquals("THE POINT: the account is held still", "mastodon", model.uiState.value.networkHeld)
        ShadowToast.reset()
        val sent = body(verify("""{"has_identity": true, "joined": false}"""))
        assertEquals("THE POINT: the login carries the held token", "pending-token", sent.get("network")?.asString)
        assertTrue("THE POINT: and the proof it is bound to", sent.get("proof")?.asString?.isNotEmpty() == true)
        assertEquals(
            "THE POINT: and the user is told it was not added",
            "Your Mastodon account was not added. Sign in with it again to add it.",
            ShadowToast.getTextOfLatestToast()
        )
        assertNull("THE POINT: nothing is held once the login spent it", restoring.get<String>("network.held"))
        assertNull("THE POINT: nor its token", restoring.get<String>("network.token"))
        assertNull("THE POINT: nor the proof it is bound to", restoring.get<String>("network.proof"))
    }

    @Test
    fun `a login that did not add the account held says so once signed in`() {
        hold()
        ShadowToast.reset()
        assertEquals("pending-token", body(verify("""{"has_identity": true, "joined": false}""")).get("network")?.asString)
        assertTrue("THE POINT: the login is made all the same", model.uiState.value.authComplete)
        assertEquals(
            "THE POINT: the user is told, in a toast that outlasts the sign-in screen",
            "Your Mastodon account was not added. Sign in with it again to add it.",
            ShadowToast.getTextOfLatestToast()
        )
        assertEquals("once", 1, ShadowToast.shownToastCount())
        assertNull("the account is named no more", model.uiState.value.networkHeld)
    }

    @Test
    fun `a login that did not add the account held says so before the identity step`() {
        hold()
        ShadowToast.reset()
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=signed; Path=/").setBody("""{"has_identity": false, "joined": false}"""))
        model.updateCode("123456")
        model.verifyCode()
        take()
        until { model.uiState.value.needsIdentity }
        assertEquals(
            "THE POINT: an account with no identity yet is told too",
            "Your Mastodon account was not added. Sign in with it again to add it.",
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `a login that added the account held says nothing`() {
        hold()
        ShadowToast.reset()
        assertEquals("pending-token", body(verify("""{"has_identity": true, "joined": true}""")).get("network")?.asString)
        assertTrue(model.uiState.value.authComplete)
        assertNull("THE POINT: an account added is not reported", ShadowToast.getLatestToast())
    }

    @Test
    fun `a login answering nothing of the account held says nothing`() {
        hold()
        ShadowToast.reset()
        assertEquals("pending-token", body(verify("""{"has_identity": true}""")).get("network")?.asString)
        assertTrue(model.uiState.value.authComplete)
        assertNull("THE POINT: a login answering no joined is not reported", ShadowToast.getLatestToast())
    }

    @Test
    fun `a login holding no account says nothing, whatever it answers`() {
        ShadowToast.reset()
        assertFalse("CONTROL: no token is carried", body(verify("""{"has_identity": true, "joined": false}""")).has("network"))
        assertTrue(model.uiState.value.authComplete)
        assertNull("THE POINT: a login holding no account is not reported", ShadowToast.getLatestToast())
    }

    @Test
    fun `the server or handle a sign-in began with is offered the next time, on this server`() {
        model.startOAuth("mastodon", "mochi")
        assertEquals("CONTROL: nothing is offered before a sign-in began", "", model.uiState.value.networkValue)
        model.dismissNetworkPrompt()

        beginNetwork("mastodon", " mastodon.example ")
        beginNetwork("bluesky", "alice.bsky.social")

        model.startOAuth("mastodon", "mochi")
        assertEquals("THE POINT: the server Mastodon began with, trimmed", "mastodon.example", model.uiState.value.networkValue)
        model.dismissNetworkPrompt()
        model.startOAuth("bluesky", "mochi")
        assertEquals("THE POINT: the handle Bluesky began with, kept apart", "alice.bsky.social", model.uiState.value.networkValue)
        model.dismissNetworkPrompt()

        // A begin the server refuses is not kept.
        model.startOAuth("mastodon", "mochi")
        model.updateNetworkValue("refused.example")
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error": "invalid_server", "message": "No such server"}"""))
        model.confirmNetworkPrompt()
        take()
        until { model.uiState.value.error != null && !model.uiState.value.isLoading }
        model.startOAuth("mastodon", "mochi")
        assertEquals("THE POINT: a refused begin keeps the one before", "mastodon.example", model.uiState.value.networkValue)
        model.dismissNetworkPrompt()

        // Another Mochi server offers what was begun there, and this one's comes back with it.
        val here = session.server.value
        runBlocking { session.setServerUrl("https://other.example") }
        model.startOAuth("mastodon", "mochi")
        assertEquals("THE POINT: another Mochi server's prompt is its own", "", model.uiState.value.networkValue)
        model.dismissNetworkPrompt()
        runBlocking { session.setServerUrl(here) }
        model.startOAuth("mastodon", "mochi")
        assertEquals("mastodon.example", model.uiState.value.networkValue)
    }

    /** The next login's request, refused so whatever it carried stays held. */
    private fun refused(login: () -> Unit): JsonObject {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": "invalid_credentials"}"""))
        login()
        val sent = body(take())
        until { model.uiState.value.error != null && !model.uiState.value.isLoading }
        return sent
    }

    /** A passkey login's finish carrying [network], refused; its request. */
    private fun passkey(network: String?): JsonObject {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": "invalid_credentials"}"""))
        runCatching {
            runBlocking {
                repository.finishPasskey(
                    server.url("/").toString().trimEnd('/'), "ceremony", "id", "raw", "public-key", "client", "authenticator", "signature",
                    network = network,
                    proof = network?.let { "verifier" },
                )
            }
        }
        return body(take())
    }

    // The server joins the pending identity a browser holds only to a login
    // that asks for it, so the account the user's own sign-in with Mastodon
    // or Bluesky left is joined only where each login asks.
    @Test
    fun `a login adding the account held asks to join it, and one holding none does not`() {
        model.updateEmail("alice@example.com")
        val bare = refused { model.updateCode("123456"); model.verifyCode() }
        assertNull("CONTROL: a login holding no account asks nothing", bare.get("join"))
        assertNull("CONTROL: nor does a passkey's", passkey(null).get("join"))
        val begin = body(beginNetwork("mastodon", "mastodon.example"))
        assertNull("CONTROL: nor a begin", begin.get("join"))

        server.enqueue(MockResponse().setBody("""{"pending": true, "network": "mastodon", "token": "pending-token"}"""))
        runBlocking { session.setOAuthReturn("exchange-1", null) }
        val exchange = body(take())
        assertNull("the exchange never asks", exchange.get("join"))
        until { model.uiState.value.networkPending != null }
        model.consumeNetworkPending()
        model.updateEmail("alice@example.com")

        val code = refused { model.updateCode("123456"); model.verifyCode() }
        assertEquals("pending-token", code.get("network")?.asString)
        assertEquals("THE POINT: an emailed code", true, code.get("join")?.asBoolean)
        val totp = refused { model.updateTotpCode("123456"); model.verifyTotp() }
        assertEquals("THE POINT: the authenticator", true, totp.get("join")?.asBoolean)
        val recovery = refused { model.updateRecoveryCode("RECOVERY1"); model.verifyRecoveryCode() }
        assertEquals("THE POINT: a recovery code", true, recovery.get("join")?.asBoolean)
        assertEquals("THE POINT: a passkey", true, passkey("pending-token").get("join")?.asBoolean)

        server.enqueue(MockResponse().setBody("""{"mfa": true, "partial": "partial-1", "remaining": ["totp"]}"""))
        model.updateCode("123456")
        model.verifyCode()
        take()
        until { model.uiState.value.mfaPartial != null }
        val partial = refused { model.updateMfaTotpCode("654321"); model.completeMfa() }
        assertEquals("THE POINT: a partial login", true, partial.get("join")?.asBoolean)

        // Another provider's sign-in, begun holding the account.
        model.startOAuth("google", "mochi")
        server.enqueue(MockResponse().setBody("""{"url": "https://consent.example/authorize", "nonce": "n2"}"""))
        val google = body(take())
        assertEquals("THE POINT: a provider's begin", true, google.get("join")?.asBoolean)
    }

    // A first factor the server followed with an emailed code it did not
    // send left the screen asking for a code that never came.
    @Test
    fun `a partial login says why the server sent no emailed code, where one remains`() {
        /** The partial login [answer] makes of an authenticator code: why no code was sent. */
        fun after(answer: String): String? {
            model.resetForLogin()
            model.updateEmail("alice@example.com")
            server.enqueue(MockResponse().setBody(answer))
            model.updateTotpCode("123456")
            model.verifyTotp()
            take()
            until { model.uiState.value.mfaPartial != null && !model.uiState.value.isLoading }
            return model.uiState.value.mfaUnsent
        }
        assertNull(
            "CONTROL: a server that does not say leaves it unsaid",
            after("""{"mfa": true, "partial": "p1", "remaining": ["email"]}"""),
        )
        assertEquals(
            "THE POINT: the reason the server gives",
            "too_many_codes",
            after("""{"mfa": true, "partial": "p2", "remaining": ["email"], "code": "too_many_codes"}"""),
        )
        assertNull(
            "where no emailed code remains, there is none to say",
            after("""{"mfa": true, "partial": "p3", "remaining": ["totp"], "code": "too_many_codes"}"""),
        )

        // The native exchange of a provider's sign-in says it too.
        model.resetForLogin()
        returnFrom("""{"mfa": true, "partial": "p4", "remaining": ["email"], "code": "unable_to_send"}""")
        until { model.uiState.value.mfaPartial != null && !model.uiState.value.isLoading }
        assertEquals("THE POINT: from the exchange", "unable_to_send", model.uiState.value.mfaUnsent)

        // As does a passkey's finish.
        server.enqueue(MockResponse().setBody("""{"mfa": true, "partial": "p5", "remaining": ["email"], "code": "email_disabled"}"""))
        val finished = runBlocking {
            repository.finishPasskey(server.url("/").toString().trimEnd('/'), "ceremony", "id", "raw", "public-key", "client", "authenticator", "signature")
        }
        take()
        assertEquals("THE POINT: from a passkey", AuthResult.NeedsMfa("p5", listOf("email"), "email_disabled"), finished)

        model.resetForLogin()
        assertNull("gone as the flow starts again", model.uiState.value.mfaUnsent)
    }
}
