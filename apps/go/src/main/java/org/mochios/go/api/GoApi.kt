// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.api

import org.mochios.android.api.ApiResponse
import org.mochios.android.ui.components.GameResult
import org.mochios.go.model.CreateGameRequest
import org.mochios.go.model.CreateGameResponse
import org.mochios.go.model.DeleteResponse
import org.mochios.go.model.DrawOfferResponse
import org.mochios.go.model.Game
import org.mochios.go.model.GameViewResponse
import org.mochios.go.model.GetMessagesResponse
import org.mochios.go.model.GetNewGameResponse
import org.mochios.go.model.MoveRequest
import org.mochios.go.model.MoveResponse
import org.mochios.go.model.PassRequest
import org.mochios.go.model.ResignResponse
import org.mochios.go.model.ScoreResponse
import org.mochios.go.model.SendMessageRequest
import org.mochios.go.model.SendMessageResponse
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * Retrofit binding for every action in `apps/go/app.json`, mirroring web's
 * `gamesApi`. Mutations send JSON `@Body` like the web client; `a.input(...)`
 * is content-type agnostic.
 */
interface GoApi {

    @GET("-/list")
    suspend fun listGames(): Response<ApiResponse<List<Game>>>

    /** Every finished game the caller played, newest first, deleted ones included. */
    @GET("-/results")
    suspend fun results(): Response<ApiResponse<List<GameResult>>>

    @GET("-/new")
    suspend fun getNewGameFriends(): Response<ApiResponse<GetNewGameResponse>>

    @POST("-/create")
    suspend fun createGame(@Body body: CreateGameRequest): Response<ApiResponse<CreateGameResponse>>

    @GET("{gameId}/-/view")
    suspend fun viewGame(@Path("gameId") gameId: String): Response<ApiResponse<GameViewResponse>>

    @GET("{gameId}/-/messages")
    suspend fun getMessages(
        @Path("gameId") gameId: String,
        @Query("before") before: String? = null,
        @Query("limit") limit: Int? = null,
    ): Response<ApiResponse<GetMessagesResponse>>

    @POST("{gameId}/-/send")
    suspend fun sendMessage(
        @Path("gameId") gameId: String,
        @Body body: SendMessageRequest,
    ): Response<ApiResponse<SendMessageResponse>>

    @POST("{gameId}/-/move")
    suspend fun move(
        @Path("gameId") gameId: String,
        @Body body: MoveRequest,
    ): Response<ApiResponse<MoveResponse>>

    @POST("{gameId}/-/pass")
    suspend fun pass(
        @Path("gameId") gameId: String,
        @Body body: PassRequest,
    ): Response<ApiResponse<MoveResponse>>

    @POST("{gameId}/-/score/accept")
    suspend fun scoreAccept(@Path("gameId") gameId: String): Response<ApiResponse<ScoreResponse>>

    @POST("{gameId}/-/score/resume")
    suspend fun scoreResume(@Path("gameId") gameId: String): Response<ApiResponse<ScoreResponse>>

    @POST("{gameId}/-/resign")
    suspend fun resign(@Path("gameId") gameId: String): Response<ApiResponse<ResignResponse>>

    @POST("{gameId}/-/draw/offer")
    suspend fun drawOffer(@Path("gameId") gameId: String): Response<ApiResponse<DrawOfferResponse>>

    @POST("{gameId}/-/draw/accept")
    suspend fun drawAccept(@Path("gameId") gameId: String): Response<ApiResponse<DrawOfferResponse>>

    @POST("{gameId}/-/draw/decline")
    suspend fun drawDecline(@Path("gameId") gameId: String): Response<ApiResponse<DrawOfferResponse>>

    @POST("{gameId}/-/delete")
    suspend fun delete(@Path("gameId") gameId: String): Response<ApiResponse<DeleteResponse>>
}
