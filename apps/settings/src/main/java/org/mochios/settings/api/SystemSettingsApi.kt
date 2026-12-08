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
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Tag
import javax.inject.Singleton

// Mirrors lib/web's use-system-settings.ts. The web app calls
// `/settings/-/system/settings/{list,set}` via apiClient; Android hits the same
// endpoints through SettingsApi's settings-app retrofit. Admin-only.

data class SystemSetting(
    val name: String = "",
    val value: String = "",
    val default: String = "",
    val description: String = "",
    val pattern: String = "",
    /**
     * True for a write-only credential. The server blanks [value] for these, so
     * a secret setting always arrives empty however it is configured.
     */
    val secret: Boolean = false,
    /**
     * True when a value is stored server-side - the only way to tell a
     * configured secret from an unset one.
     */
    val set: Boolean = false,
    @SerializedName("user_readable") val userReadable: Boolean = false,
    @SerializedName("read_only") val readOnly: Boolean = false,
    val public: Boolean = false,
)

data class SystemSettingsServer(
    val id: String = "",
    val fingerprint: String = "",
)

/** A theme the default_theme setting may name. */
data class SystemTheme(
    val id: String = "",
    val label: String = "",
)

data class SystemSettingsData(
    val settings: List<SystemSetting> = emptyList(),
    val server: SystemSettingsServer = SystemSettingsServer(),
    /** The themes default_theme may name, so it is picked by label. */
    val themes: List<SystemTheme> = emptyList(),
)

interface SystemSettingsApi {
    @GET("settings/-/system/settings/list")
    suspend fun list(): Response<SystemSettingsData>

    /** [token] is a step-up proof, held to the server that issued it by [pinned]. */
    @FormUrlEncoded
    @POST("settings/-/system/settings/set")
    suspend fun set(
        @Field("name") name: String,
        @Field("value") value: String,
        @Field("token") token: String,
        @Tag pinned: Pinned,
    ): Response<Unit>
}

@Module
@InstallIn(SingletonComponent::class)
object SystemSettingsApiModule {
    @Provides
    @Singleton
    fun provideSystemSettingsApi(@SettingsRetrofit retrofit: Retrofit): SystemSettingsApi =
        retrofit.create(SystemSettingsApi::class.java)
}
