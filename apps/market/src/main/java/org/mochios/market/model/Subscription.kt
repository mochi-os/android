// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.model

import com.google.gson.annotations.SerializedName

/**
 * Mirrors `Subscription` in web `types/subscriptions.ts`. `amount` in minor
 * units; `cancelled` is 0 while active.
 */
data class Subscription(
    val id: String = "",
    val listing: String = "",
    val buyer: String = "",
    val seller: String = "",
    val stripe: String = "",
    val interval: Interval? = null,
    val amount: Long = 0,
    val currency: Currency? = null,
    val status: SubscriptionStatus? = null,
    val starts: Long = 0,
    val ends: Long = 0,
    val created: Long = 0,
    val cancelled: Long = 0,
    val title: String? = null,
    @SerializedName("listing_type") val listingType: String? = null,
    @SerializedName("buyer_name") val buyerName: String? = null,
    /** On `subscriptions/subscribers` rows. */
    @SerializedName("buyer_fingerprint") val buyerFingerprint: String? = null,
    /** On `subscriptions/mine` rows. */
    @SerializedName("seller_fingerprint") val sellerFingerprint: String? = null,
    /**
     * The listing's own status (active, removed, ...), on rows from a
     * Comptroller that sends it; null from one before.
     */
    @SerializedName("listing_status") val listingStatus: String? = null,
) {
    /**
     * This row as an action answered it, keeping what the list joined onto
     * it - the listing's title, type and status and the counterparty's name
     * and fingerprint - where the answer lacks them: an older Comptroller
     * answers its actions with the bare subscriptions row.
     */
    fun answered(updated: Subscription): Subscription = updated.copy(
        title = updated.title ?: title,
        listingType = updated.listingType ?: listingType,
        buyerName = updated.buyerName ?: buyerName,
        buyerFingerprint = updated.buyerFingerprint ?: buyerFingerprint,
        sellerFingerprint = updated.sellerFingerprint ?: sellerFingerprint,
        listingStatus = updated.listingStatus ?: listingStatus,
    )
}

/**
 * A Stripe billing portal session for a subscription's customer, where the
 * buyer gives Stripe a new card after a renewal failed. [url] is Stripe's own
 * address, which the app opens in a browser tab.
 */
data class SubscriptionPortal(
    val url: String = "",
    val redirect: String? = null,
)

/**
 * Source: `SubscriptionStatus` in web `types/common.ts`. `pending` is the
 * window between Checkout and the first settled invoice; `past_due` means
 * Stripe is retrying a failed renewal.
 */
enum class SubscriptionStatus {
    @SerializedName("pending") PENDING,
    @SerializedName("active") ACTIVE,
    @SerializedName("paused") PAUSED,
    @SerializedName("past_due") PAST_DUE,
    @SerializedName("cancelled") CANCELLED,
}
