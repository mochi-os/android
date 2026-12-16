// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.api

import org.mochios.android.api.ApiResponse
import org.mochios.staff.model.AccountSummary
import org.mochios.staff.model.AccountsListResponse
import org.mochios.staff.model.ActivityData
import org.mochios.staff.model.AppealsListResponse
import org.mochios.staff.model.AuditListResponse
import org.mochios.staff.model.Category
import org.mochios.staff.model.ConfigEntry
import org.mochios.staff.model.DirectorySearchResponse
import org.mochios.staff.model.Dispute
import org.mochios.staff.model.DisputesListResponse
import org.mochios.staff.model.ListingView
import org.mochios.staff.model.Me
import org.mochios.staff.model.MetricsOverview
import org.mochios.staff.model.ModerationLogResponse
import org.mochios.staff.model.OkResponse
import org.mochios.staff.model.OrphanedPaymentsResponse
import org.mochios.staff.model.PaymentRefund
import org.mochios.staff.model.PendingListing
import org.mochios.staff.model.PendingListingsResponse
import org.mochios.staff.model.ConversationResponse
import org.mochios.staff.model.Report
import org.mochios.staff.model.ReportsListResponse
import org.mochios.staff.model.Review
import org.mochios.staff.model.ReviewsListResponse
import org.mochios.staff.model.StaffMember
import org.mochios.staff.model.Thresholds
import retrofit2.Response
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

/**
 * Retrofit interface for the staff app, which proxies every action verbatim to
 * the Comptroller. Paths mirror the `-/...` actions in `apps/staff/app.json`,
 * relative to the per-app `<server>/staff/` base URL; mutations are
 * form-encoded POSTs. Static asset routes are fetched as plain URLs, not
 * modelled here.
 */
interface StaffApi {

    // ---- Me ----

    /**
     * Caller's staff record; `role` is "" for a non-staff identity.
     */
    @GET("-/me")
    suspend fun getMe(): Response<ApiResponse<Me>>

    // ---- Team ----

    /** List staff team members (resolved names + addedby_name included). */
    @GET("-/team/list")
    suspend fun listTeam(): Response<ApiResponse<List<StaffMember>>>

    /** Add a staff team member. */
    @FormUrlEncoded
    @POST("-/team/add")
    suspend fun addTeamMember(
        @Field("id") id: String,
        @Field("role") role: String,
    ): Response<ApiResponse<StaffMember>>

    /** Remove a staff team member. */
    @FormUrlEncoded
    @POST("-/team/remove")
    suspend fun removeTeamMember(
        @Field("id") id: String,
    ): Response<ApiResponse<OkResponse>>

    /** Update a staff team member's role. Answers the member as a `team/list` row. */
    @FormUrlEncoded
    @POST("-/team/role")
    suspend fun setTeamRole(
        @Field("id") id: String,
        @Field("role") role: String,
    ): Response<ApiResponse<StaffMember>>

    // ---- Directory ----

    /**
     * Search the directory for people (proxied by `action_directory_search` in
     * staff.star).
     */
    @GET("-/directory/search")
    suspend fun searchDirectory(
        @Query("search") search: String,
    ): Response<ApiResponse<DirectorySearchResponse>>

    // ---- Accounts ----

    /**
     * `status` is `active`/`suspended`/`banned`; `seller` is `yes` or `no`, by
     * the account's seller flag; `query` is a name, a fingerprint (dashes
     * optional) or an entity id, resolved by the staff app against the
     * directory, a fingerprint also matched against every account's. `after`
     * is the `next` the previous page answered.
     */
    @GET("-/accounts/list")
    suspend fun listAccounts(
        @Query("status") status: String? = null,
        @Query("seller") seller: String? = null,
        @Query("query") query: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<AccountsListResponse>>

    /** Suspend an account (temporary; reversible via [unsuspendAccount]). */
    @FormUrlEncoded
    @POST("-/accounts/suspend")
    suspend fun suspendAccount(
        @Field("id") id: String,
        @Field("reason") reason: String? = null,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<AccountSummary>>

    /** Lift a suspension. */
    @FormUrlEncoded
    @POST("-/accounts/unsuspend")
    suspend fun unsuspendAccount(
        @Field("id") id: String,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<AccountSummary>>

    /** Ban an account (permanent until an admin lifts via [unbanAccount]). */
    @FormUrlEncoded
    @POST("-/accounts/ban")
    suspend fun banAccount(
        @Field("id") id: String,
        @Field("reason") reason: String? = null,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<AccountSummary>>

    /** Lift a ban. */
    @FormUrlEncoded
    @POST("-/accounts/unban")
    suspend fun unbanAccount(
        @Field("id") id: String,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<AccountSummary>>

    // ---- Categories ----

    /**
     * All marketplace categories (staff sees inactive ones too, unlike
     * the public `/market/-/categories/list`).
     */
    @GET("-/categories/list")
    suspend fun listCategories(): Response<ApiResponse<List<Category>>>

    /**
     * `digital` and `physical` are 0/1 on the wire; omit `parent` for a
     * top-level category.
     */
    @FormUrlEncoded
    @POST("-/categories/create")
    suspend fun createCategory(
        @Field("name") name: String,
        @Field("slug") slug: String,
        @Field("parent") parent: String? = null,
        @Field("icon") icon: String? = null,
        @Field("position") position: Int? = null,
        @Field("digital") digital: Int? = null,
        @Field("physical") physical: Int? = null,
    ): Response<ApiResponse<Category>>

    /**
     * `digital`, `physical`, `active` are 0/1 on the wire; only the fields sent
     * are changed.
     */
    @FormUrlEncoded
    @POST("-/categories/update")
    suspend fun updateCategory(
        @Field("id") id: String,
        @Field("name") name: String? = null,
        @Field("slug") slug: String? = null,
        @Field("parent") parent: String? = null,
        @Field("icon") icon: String? = null,
        @Field("position") position: Int? = null,
        @Field("digital") digital: Int? = null,
        @Field("physical") physical: Int? = null,
        @Field("active") active: Int? = null,
    ): Response<ApiResponse<Category>>

    /** Delete a category by id. */
    @FormUrlEncoded
    @POST("-/categories/delete")
    suspend fun deleteCategory(
        @Field("id") id: String,
    ): Response<ApiResponse<OkResponse>>

    // ---- Listings moderation ----

    /**
     * Listings awaiting moderation; `status` and `moderation` take the wire
     * strings, `query` substring-matches the title.
     */
    @GET("-/listings/pending")
    suspend fun listPendingListings(
        @Query("status") status: String? = null,
        @Query("moderation") moderation: String? = null,
        @Query("query") query: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<PendingListingsResponse>>

    /** One listing, whatever its status, with its seller, photos and moderation history. */
    @GET("-/listings/get")
    suspend fun getListing(
        @Query("id") id: String,
    ): Response<ApiResponse<ListingView>>

    /** Approve a pending listing. Answers the listing row as it now stands. */
    @FormUrlEncoded
    @POST("-/listings/approve")
    suspend fun approveListing(
        @Field("id") id: String,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<PendingListing>>

    /** Reject a pending listing. Answers the listing row as it now stands. */
    @FormUrlEncoded
    @POST("-/listings/reject")
    suspend fun rejectListing(
        @Field("id") id: String,
        @Field("reason") reason: String? = null,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<PendingListing>>

    /** Take down an already-published listing. Answers the listing row as it now stands. */
    @FormUrlEncoded
    @POST("-/listings/remove")
    suspend fun removeListing(
        @Field("id") id: String,
        @Field("reason") reason: String? = null,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<PendingListing>>

    // ---- Moderation ----

    /**
     * Moderation log, optionally narrowed to one listing by its id and to
     * listings whose title matches `query`.
     */
    @GET("-/moderation/log")
    suspend fun getModerationLog(
        @Query("listing") listing: String? = null,
        @Query("query") query: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<ModerationLogResponse>>

    @GET("-/moderation/thresholds")
    suspend fun getModerationThresholds(): Response<ApiResponse<Thresholds>>

    @FormUrlEncoded
    @POST("-/moderation/thresholds/set")
    suspend fun setModerationThresholds(
        @Field("low") low: Int? = null,
        @Field("high") high: Int? = null,
    ): Response<ApiResponse<Thresholds>>

    // ---- Reports ----

    /** List user reports (listings / accounts / messages). */
    @GET("-/reports/list")
    suspend fun listReports(
        @Query("type") type: String? = null,
        @Query("status") status: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<ReportsListResponse>>

    /**
     * `action` is a report action wire value; the Comptroller validates it.
     */
    @FormUrlEncoded
    @POST("-/reports/action")
    suspend fun actionReport(
        @Field("id") id: String,
        @Field("action") action: String,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<Report>>

    /**
     * The conversation a report was filed from. The Comptroller audits each
     * read, so it is asked by POST: a link cannot make a browser read it.
     */
    @FormUrlEncoded
    @POST("-/threads/get")
    suspend fun getConversation(
        @Field("id") id: String,
    ): Response<ApiResponse<ConversationResponse>>

    // ---- Disputes ----

    /** List buyer-seller order disputes. */
    @GET("-/disputes/list")
    suspend fun listDisputes(
        @Query("status") status: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<DisputesListResponse>>

    @FormUrlEncoded
    @POST("-/disputes/review")
    suspend fun reviewDispute(
        // staff.star forwards ["id", "status", "resolution", "amount"].
        @Field("id") id: String,
        // status is the OUTCOME — "resolved_buyer" or "resolved_seller" (required).
        @Field("status") status: String,
        // resolution is the free-text writeup (optional, <=5000 chars).
        @Field("resolution") resolution: String? = null,
        // amount is the optional partial refund (minor units) for resolved_buyer.
        @Field("amount") refundAmount: String? = null,
    ): Response<ApiResponse<Dispute>>

    // ---- Payments ----

    /** Payments that settled with no order or subscription, newest first. */
    @GET("-/payments/orphaned")
    suspend fun listOrphanedPayments(
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<OrphanedPaymentsResponse>>

    /** Refunds an orphaned payment in full; the Comptroller admits admins only. */
    @FormUrlEncoded
    @POST("-/payments/refund")
    suspend fun refundPayment(
        @Field("id") id: String,
    ): Response<ApiResponse<PaymentRefund>>

    // ---- Metrics ----

    /** Marketplace overview metrics (totals, GMV, fees, active sellers). */
    @GET("-/metrics/overview")
    suspend fun getMetricsOverview(): Response<ApiResponse<MetricsOverview>>

    /** `page` is 1-based; each tab pages on its own `after` cursor. */
    @GET("-/metrics/activity")
    suspend fun getMetricsActivity(
        @Query("tab") tab: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<ActivityData>>

    // ---- Audit ----

    /**
     * `since`/`until` are unix seconds; `dedupe=1` collapses identical
     * consecutive rows.
     */
    @GET("-/audit/list")
    suspend fun listAudit(
        @Query("app") app: String? = null,
        @Query("kind") kind: String? = null,
        @Query("action") action: String? = null,
        @Query("actor") actor: String? = null,
        @Query("since") since: Long? = null,
        @Query("until") until: Long? = null,
        @Query("dedupe") dedupe: Int? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<AuditListResponse>>

    /** One object's audit history, newest first, a page at a time on `after`. */
    @GET("-/audit/object")
    suspend fun getObjectAudit(
        @Query("kind") kind: String,
        @Query("object") `object`: String,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<AuditListResponse>>

    // ---- Config ----

    /** Get marketplace configuration (list of key/value entries). */
    @GET("-/config/get")
    suspend fun getConfig(): Response<ApiResponse<List<ConfigEntry>>>

    /** Set a marketplace configuration value. */
    @FormUrlEncoded
    @POST("-/config/set")
    suspend fun setConfig(
        @Field("key") key: String,
        @Field("value") value: String,
    ): Response<ApiResponse<OkResponse>>

    // ---- Appeals ----

    /** List pending listing appeals; `page` is 1-based. */
    @GET("-/appeals/list")
    suspend fun listAppeals(
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<AppealsListResponse>>

    /**
     * `decision` is `upheld` or `denied`. The listing uid is sent as `id` -
     * staff.star forwards only `id`, `decision`, `notes`.
     */
    @FormUrlEncoded
    @POST("-/appeals/decide")
    suspend fun decideAppeal(
        @Field("id") listingId: String,
        @Field("decision") decision: String,
        @Field("notes") notes: String? = null,
    ): Response<ApiResponse<OkResponse>>

    // ---- Reviews ----

    /** List user-submitted reviews, optionally by status. */
    @GET("-/reviews/list")
    suspend fun listReviews(
        @Query("status") status: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("after") after: String? = null,
    ): Response<ApiResponse<ReviewsListResponse>>

    /**
     * Take action on a review (`remove` / `restore`; the Comptroller validates
     * it). Answers the review as a `reviews/list` row.
     */
    @FormUrlEncoded
    @POST("-/reviews/action")
    suspend fun actionReview(
        @Field("id") id: String,
        @Field("action") action: String,
    ): Response<ApiResponse<Review>>
}
