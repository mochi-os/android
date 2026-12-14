// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.api

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.mochios.android.api.Pinned
import org.mochios.settings.api.SettingsRetrofit
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Field
import retrofit2.http.FieldMap
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Tag
import javax.inject.Singleton

// Mirrors apps/settings/web/src/features/user/connected-accounts.tsx. The web app
// calls the settings app's `-/accounts/*` endpoints (which proxy to mochi.account.*).

data class ConnectedAccount(
    val id: String = "",
    val type: String = "",
    val label: String = "",
    val identifier: String = "",
    val created: Long = 0,
    val verified: Int = 0,
    val enabled: Int = 0,
    val default: String = "",
    // The device a push account was registered from, or "" for none.
    val device: String = "",
    // What the account may be used for now: `login`, `calendar`, `notify`,
    // `ai`, `mcp`. An account linked for sign-in alone holds `login` until
    // something else is granted.
    val granted: List<String> = emptyList(),
    // An account on another network: true for one hosted here, false for one
    // linked, null for every other kind. Removing a hosted one removes it from
    // its network with everything it published.
    val hosted: Boolean? = null,
    // The server a network account is on.
    val server: String = "",
)

// A phone or tablet the user runs Mochi on; its push account hangs off it.
data class Device(
    val id: String = "",
    val label: String = "",
    val created: Long = 0,
    val seen: Long = 0,
)

data class ProviderField(
    val name: String = "",
    val label: String = "",
    val type: String = "text",
    val required: Boolean = false,
    val placeholder: String = "",
)

data class Provider(
    val type: String = "",
    val capabilities: List<String> = emptyList(),
    val flow: String = "form",
    val fields: List<ProviderField> = emptyList(),
    val verify: Boolean = false,
)

data class AccountTestResult(
    val success: Boolean = false,
    val message: String = "",
)

interface ConnectedAccountsApi {
    @GET("settings/-/accounts/providers")
    suspend fun providers(): Response<List<Provider>>

    @GET("settings/-/accounts/list")
    suspend fun list(): Response<List<ConnectedAccount>>

    @GET("settings/-/notifications/devices")
    suspend fun devices(): Response<List<Device>>

    @FormUrlEncoded
    @POST("settings/-/notifications/devices/remove")
    suspend fun forgetDevice(@Field("id") id: String): Response<Unit>

    @FormUrlEncoded
    @POST("settings/-/accounts/add")
    suspend fun add(@FieldMap fields: Map<String, String>): Response<ConnectedAccount>

    @FormUrlEncoded
    @POST("settings/-/accounts/update")
    suspend fun update(@FieldMap fields: Map<String, String>): Response<Unit>

    /**
     * [token] is a step-up proof, spent by a hosted network account's
     * removal and held to the server that issued it by [pinned]; any other
     * account's removal takes neither.
     */
    @FormUrlEncoded
    @POST("settings/-/accounts/remove")
    suspend fun remove(
        @Field("id") id: String,
        @Field("token") token: String? = null,
        @Tag pinned: Pinned? = null,
    ): Response<Unit>

    @FormUrlEncoded
    @POST("settings/-/accounts/verify")
    suspend fun verify(
        @Field("id") id: String,
        @Field("code") code: String? = null,
    ): Response<Boolean>

    @FormUrlEncoded
    @POST("settings/-/accounts/test")
    suspend fun test(@Field("id") id: String): Response<AccountTestResult>

    @FormUrlEncoded
    @POST("settings/-/accounts/default")
    suspend fun setDefault(
        @Field("account") account: String,
        @Field("type") type: String,
    ): Response<Unit>
}

@Module
@InstallIn(SingletonComponent::class)
object ConnectedAccountsApiModule {
    @Provides
    @Singleton
    fun provideConnectedAccountsApi(@SettingsRetrofit retrofit: Retrofit): ConnectedAccountsApi =
        retrofit.create(ConnectedAccountsApi::class.java)
}
