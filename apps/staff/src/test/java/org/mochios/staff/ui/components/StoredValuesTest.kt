// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.mochios.android.api.ApiClient
import org.mochios.staff.model.Account
import org.mochios.staff.model.ActivityOrder
import org.mochios.staff.model.Dispute
import org.mochios.staff.model.ModerationEntry
import org.mochios.staff.model.PendingListing
import org.mochios.staff.model.Report
import org.mochios.staff.model.Review
import org.mochios.staff.model.StaffMember

/**
 * The console's filters offer exactly the values the Comptroller stores, and a
 * row holding any of them, read as the app reads it, shows a label of its own.
 * The lists below are the Comptroller's (`VALID_*` and `MODERATION_ACTIONS` in
 * its comptroller.star, and the statuses its transitions write), copied, as
 * its repository is not the client's: a value it adds is added here with its
 * label.
 */
class StoredValuesTest {

    private val orderStatus = listOf("paid", "shipped", "completed", "disputed", "refunded")
    private val listingStatus = listOf("draft", "active", "sold", "expired", "removed")
    private val listingModeration = listOf("approved", "review", "hold", "manual", "rejected")
    private val moderationAction = listingModeration + listOf("removed", "appealed", "warning", "upheld", "denied")
    private val reportStatus = listOf("pending", "actioned", "dismissed")
    private val reportType = listOf("listing", "user")
    private val disputeStatus = listOf("open", "responded", "resolved_buyer", "resolved_seller")
    private val reviewStatus = listOf("published", "removed")
    private val accountStatus = listOf("active", "suspended", "banned")
    private val staffRole = listOf("admin", "moderator", "support")

    /** The client's own parser, which every staff answer goes through. */
    private val gson = ApiClient.provideGson()

    private inline fun <reified T> row(json: String): T = gson.fromJson(json, T::class.java)

    @Test
    fun `each filter offers exactly its column's values`() {
        assertEquals(listingStatus, listingStatusLabels.keys.toList())
        assertEquals(listingModeration, listingModerationLabels.keys.toList())
        assertEquals(reportStatus, reportStatusLabels.keys.toList())
        assertEquals(reportType, reportTypeLabels.keys.toList())
        assertEquals(disputeStatus, disputeStatusLabels.keys.toList())
        assertEquals(accountStatus, accountStatusLabels.keys.toList())
    }

    @Test
    fun `every value a row holds shows a badge label, read as the app reads the row`() {
        val shown = orderStatus.map { value -> row<ActivityOrder>("""{"status": "$value"}""").status } +
            listingStatus.map { value -> row<PendingListing>("""{"status": "$value"}""").status } +
            listingModeration.map { value -> row<PendingListing>("""{"moderation": "$value"}""").moderation } +
            moderationAction.map { value -> row<ModerationEntry>("""{"action": "$value"}""").action } +
            reportStatus.map { value -> row<Report>("""{"status": "$value"}""").status } +
            disputeStatus.map { value -> row<Dispute>("""{"status": "$value"}""").status } +
            reviewStatus.map { value -> row<Review>("""{"status": "$value"}""").status } +
            accountStatus.map { value -> row<Account>("""{"status": "$value"}""").status } +
            staffRole.map { value -> row<StaffMember>("""{"role": "$value"}""").role }
        for (value in shown) {
            assertNotNull("no label for $value", staffStatusLabelRes(value))
        }
    }

    @Test
    fun `a subscription's and an auction's cancelled, and a category's state, read as a status`() {
        for (value in listOf("cancelled", "active", "inactive")) {
            assertNotNull("no label for $value", staffStatusLabelRes(value))
        }
    }

    @Test
    fun `an appeal's decision badge reads as a status, as the web's does, not as the toast`() {
        assertEquals(
            org.mochios.staff.R.string.staff_status_upheld to org.mochios.staff.R.string.staff_status_denied,
            staffStatusLabelRes("upheld") to staffStatusLabelRes("denied"),
        )
    }

    @Test
    fun `the system's risk scoring reads in words, recorded as its code or as its older English`() {
        val scored = org.mochios.staff.R.string.staff_moderation_reason_scored
        assertEquals(scored, moderationReasonRes("scored"))
        assertEquals(scored, moderationReasonRes("AI risk scoring"))
        assertEquals(org.mochios.staff.R.string.staff_reports_reason_counterfeit, moderationReasonRes("counterfeit"))
        assertNull("staff's own words stay as written", moderationReasonRes("Held for review"))
    }

    @Test
    fun `values no row holds have no label`() {
        for (value in listOf("delivered", "auto_approved", "soft_approved", "reviewed", "reviewing", "escalated", "hidden")) {
            assertNull("a label for $value", staffStatusLabelRes(value))
        }
    }
}
