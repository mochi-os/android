// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import android.accounts.AccountManager
import android.os.Looper
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.userMessage
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * A sign-in through a provider that core refuses comes back to the app with
 * the refusal's code, and the sign-in screen says why, as the web's login page
 * does: each code its own message, naming the provider the sign-in began with
 * where the message names one and saying it without a provider where the app
 * no longer knows it, and a code it does not know the general one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowCleartextPolicy::class])
class OAuthRefusalTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var model: AuthViewModel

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
        val repository = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        model = AuthViewModel(repository, session, PasskeyManager(context, SessionManager(context)))
        server.enqueue(MockResponse().setBody("""{"email": true, "oauth": {"mastodon": true, "google": true}}"""))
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

    /** Begin a sign-in with Google, the server answering, and take the consent's address as the screen does. */
    private fun beginGoogle() {
        server.enqueue(MockResponse().setBody("""{"url": "https://accounts.example/authorize", "nonce": "n1"}"""))
        model.startOAuth("google", "mochi")
        take()
        until { model.uiState.value.oauthLaunchUrl != null && !model.uiState.value.isLoading }
        model.consumeOAuthLaunchUrl()
    }

    /** Return to the app refused with [code]; the line the sign-in screen shows. */
    private fun refused(code: String): String {
        model.updateEmail("")
        assertEquals(null, model.uiState.value.error)
        runBlocking { session.setOAuthReturn(null, code) }
        until { model.uiState.value.error != null }
        assertFalse(model.uiState.value.isLoading)
        return model.uiState.value.error!!.userMessage()
    }

    @Test
    fun `each refusal says its own reason, naming the provider the sign-in began with`() {
        beginGoogle()
        val said = mapOf(
            "access_denied" to "Sign-in cancelled",
            "signup_disabled" to "New accounts are disabled on this server",
            "email_exists" to "An account with that email already exists. Sign in first, then link Google from your auth settings.",
            "email_unverified" to "Your Google email is not verified",
            "oauth_disallowed" to "Your account requires a passkey to sign in",
            "already_linked" to "That Google account is already linked to another user",
            "state_invalid" to "Login session expired, please try again",
            "suspended" to "Your account has been suspended",
            "unknown_provider" to "That sign-in provider is not available",
            "provider_error" to "Sign-in failed, please try again",
        )
        for ((code, message) in said) {
            assertEquals("THE POINT: $code says why", message, refused(code))
        }
    }

    @Test
    fun `a code with no message of its own says the sign-in failed`() {
        beginGoogle()
        assertEquals("THE POINT: core's server_error", "Sign-in failed, please try again", refused("server_error"))
        assertEquals("THE POINT: a code a later core adds", "Sign-in failed, please try again", refused("something_new"))
    }

    @Test
    fun `a network sign-in's refusal names the network`() {
        model.startOAuth("mastodon", "mochi")
        model.updateNetworkValue("mastodon.example")
        server.enqueue(MockResponse().setBody("""{"url": "https://mastodon.example/oauth/authorize", "nonce": "n1"}"""))
        model.confirmNetworkPrompt()
        take()
        until { model.uiState.value.oauthLaunchUrl != null && !model.uiState.value.isLoading }
        model.consumeOAuthLaunchUrl()
        assertEquals("THE POINT: the network named", "Your Mastodon email is not verified", refused("email_unverified"))
    }

    @Test
    fun `a begin the server refuses leaves the refusal naming the ceremony still open`() {
        beginGoogle()
        // A Mastodon sign-in the server does not begin: the Google ceremony,
        // its verifier and nonce, are the ones still waiting for a return.
        model.startOAuth("mastodon", "mochi")
        model.updateNetworkValue("mastodon.example")
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error": "server_error"}"""))
        model.confirmNetworkPrompt()
        take()
        until { !model.uiState.value.isLoading }
        assertEquals("THE POINT: the provider of the ceremony returned from", "Your Google email is not verified", refused("email_unverified"))
    }

    @Test
    fun `a refusal for a sign-in this screen did not begin says it without naming a provider`() {
        // As after the app's process ended while the consent was open: the
        // ceremony is kept, but not which provider it was with.
        val said = mapOf(
            "email_exists" to "An account with that email already exists. Sign in first, then link the account you used from your auth settings.",
            "email_unverified" to "The email on that account is not verified",
            "already_linked" to "That account is already linked to another user",
        )
        for ((code, message) in said) {
            assertEquals("THE POINT: $code in a sentence of its own", message, refused(code))
        }
    }

    @Test
    fun `a refusal names the provider it is given and stands nothing in for one it is not`() {
        val named = mapOf(
            "email_exists" to "An account with that email already exists. Sign in first, then link GitHub from your auth settings.",
            "email_unverified" to "Your GitHub email is not verified",
            "already_linked" to "That GitHub account is already linked to another user",
        )
        for ((code, message) in named) {
            assertEquals("THE POINT: $code names GitHub", message, oauthRefusal(code, "github").userMessage())
        }
        val codes = listOf(
            "access_denied", "signup_disabled", "email_exists", "email_unverified", "oauth_disallowed",
            "already_linked", "state_invalid", "suspended", "unknown_provider", "provider_error", "server_error",
        )
        for (code in codes) {
            val message = oauthRefusal(code, null).userMessage()
            assertFalse("THE POINT: $code says \"$message\"", message.contains("the provider", ignoreCase = true))
            assertFalse("THE POINT: $code says \"$message\"", message.contains("%1"))
        }
    }
}
