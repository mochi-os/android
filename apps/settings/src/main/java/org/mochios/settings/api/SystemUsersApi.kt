// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.api

import com.google.gson.annotations.SerializedName
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.mochios.android.api.Pinned
import org.mochios.settings.api.SettingsRetrofit
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.POST
import retrofit2.http.Tag
import javax.inject.Singleton

// Mirrors apps/settings/web/src/api/system-users.ts. Action handlers live in
// apps/settings/system/users.star and read fields with a.input(), so every
// request is x-www-form-urlencoded.

data class SystemUser(
    @SerializedName("uid") val uid: String = "",
    @SerializedName("username") val username: String = "",
    @SerializedName("role") val role: String = "user",
    @SerializedName("status") val status: String = "active",
    @SerializedName("methods") val methods: String = "",
    @SerializedName("last") val last: Long = 0,
)

data class SystemUsersList(
    @SerializedName("users") val users: List<SystemUser> = emptyList(),
    @SerializedName("count") val count: Int = 0,
    /** Whether the server's core can lift a user's sign-in lock. */
    @SerializedName("unlock") val unlock: Boolean = false,
)

data class SystemUserSession(
    @SerializedName("id") val id: String = "",
    @SerializedName("expires") val expires: Long = 0,
    @SerializedName("created") val created: Long = 0,
    @SerializedName("accessed") val accessed: Long = 0,
    @SerializedName("address") val address: String = "",
    @SerializedName("agent") val agent: String = "",
)

data class SystemUserSessions(
    @SerializedName("sessions") val sessions: List<SystemUserSession> = emptyList(),
)

data class RevokeSessionsResponse(
    @SerializedName("ok") val ok: Boolean = false,
    @SerializedName("revoked") val revoked: Int = 0,
)

interface SystemUsersApi {
    @FormUrlEncoded
    @POST("settings/-/system/users/list")
    suspend fun list(
        @Field("limit") limit: Int,
        @Field("offset") offset: Int,
        @Field("search") search: String,
        @Field("sort") sort: String,
        @Field("order") order: String,
    ): Response<SystemUsersList>

    @FormUrlEncoded
    @POST("settings/-/system/users/create")
    suspend fun create(
        @Field("username") username: String,
        @Field("role") role: String,
        // The step-up proof, which creating an administrator takes, held to
        // the server that issued it; both omitted for an ordinary user.
        @Field("token") token: String?,
        @Tag pinned: Pinned?,
    ): Response<SystemUser>

    // Each [token] below is a step-up proof, held to the server that issued
    // it by [pinned].

    @FormUrlEncoded
    @POST("settings/-/system/users/update")
    suspend fun update(
        @Field("uid") uid: String,
        @Field("username") username: String?,
        @Field("role") role: String?,
        @Field("token") token: String,
        @Tag pinned: Pinned,
    ): Response<Map<String, Any>>

    @FormUrlEncoded
    @POST("settings/-/system/users/delete")
    suspend fun delete(@Field("uid") uid: String, @Field("token") token: String, @Tag pinned: Pinned): Response<Map<String, Any>>

    @FormUrlEncoded
    @POST("settings/-/system/users/suspend")
    suspend fun suspendUser(@Field("uid") uid: String, @Field("token") token: String, @Tag pinned: Pinned): Response<Map<String, Any>>

    @FormUrlEncoded
    @POST("settings/-/system/users/activate")
    suspend fun activate(@Field("uid") uid: String, @Field("token") token: String, @Tag pinned: Pinned): Response<Map<String, Any>>

    /** Forget a user's run of wrong sign-in codes and lift their
     *  authenticator's lock. Gated on step-up re-authentication. */
    @FormUrlEncoded
    @POST("settings/-/system/users/unlock")
    suspend fun unlock(@Field("uid") uid: String, @Field("token") token: String, @Tag pinned: Pinned): Response<Map<String, Any>>

    @FormUrlEncoded
    @POST("settings/-/system/users/sessions")
    suspend fun sessions(@Field("uid") uid: String): Response<SystemUserSessions>

    @FormUrlEncoded
    @POST("settings/-/system/users/sessions/revoke")
    suspend fun revokeSessions(
        @Field("uid") uid: String,
        @Field("session") session: String?,
    ): Response<RevokeSessionsResponse>
}

@Module
@InstallIn(SingletonComponent::class)
object SystemUsersApiModule {
    @Provides
    @Singleton
    fun provideSystemUsersApi(@SettingsRetrofit retrofit: Retrofit): SystemUsersApi =
        retrofit.create(SystemUsersApi::class.java)
}
