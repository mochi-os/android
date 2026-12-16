// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.buying

import android.content.ActivityNotFoundException
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.ui.components.EmptyState
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.InfiniteList
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.util.webUri
import org.mochios.market.R
import org.mochios.market.lib.formatPrice
import org.mochios.market.model.Currency
import org.mochios.market.model.Interval
import org.mochios.market.model.Subscription
import org.mochios.market.model.SubscriptionStatus
import org.mochios.market.navigation.MarketApp
import org.mochios.market.navigation.open
import org.mochios.market.ui.components.MarketLayout
import org.mochios.market.ui.components.MarketListNote
import org.mochios.market.ui.components.MarketListPadding
import org.mochios.market.ui.components.MarketListPrice
import org.mochios.market.ui.components.MarketListRow
import org.mochios.market.ui.components.MarketListSpacing
import org.mochios.market.ui.components.MarketStatusBadge
import org.mochios.market.ui.components.StatusSubject

@Composable
fun MySubscriptionsScreen(
    navController: NavController,
    viewModel: MySubscriptionsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    CheckoutNoticeEffect(viewModel.checkout, R.string.market_checkout_subscription_started)
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val browserUnavailable = stringResource(R.string.market_checkout_browser_unavailable)
    val stripeOpenFailed = stringResource(R.string.market_account_stripe_open_failed)

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is MySubscriptionsEvent.Toast -> snackbar.showSnackbar(event.message)
                is MySubscriptionsEvent.OpenPortal -> {
                    // Only a web address leaves the app: launchUrl degrades
                    // to ACTION_VIEW.
                    val target = webUri(event.url)
                    if (target == null) {
                        snackbar.showSnackbar(stripeOpenFailed)
                    } else {
                        try {
                            CustomTabsIntent.Builder().build().launchUrl(context, target)
                        } catch (_: ActivityNotFoundException) {
                            snackbar.showSnackbar(browserUnavailable)
                        }
                    }
                }
            }
        }
    }

    var pendingCancel by remember { mutableStateOf<Subscription?>(null) }

    MarketLayout(
        navController = navController,
        currentRoute = MarketApp.SUBSCRIPTIONS,
        titleRes = R.string.market_subscriptions_title,
        // The scaffold's slot draws it above the list and clear of the
        // navigation bar.
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when {
                state.isLoading -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
                state.error != null -> ErrorState(error = state.error!!) { viewModel.load() }
                state.subscriptions.isEmpty() -> EmptyState(
                    icon = Icons.Default.Repeat,
                    title = stringResource(R.string.market_subscriptions_empty),
                    subtitle = stringResource(R.string.market_subscriptions_empty_body),
                )
                else -> InfiniteList(
                    items = state.subscriptions,
                    key = { subscription -> subscription.id },
                    load = state.load,
                    hasMore = state.paging.more,
                    onLoadMore = { viewModel.loadMore() },
                    contentPadding = MarketListPadding,
                    verticalArrangement = MarketListSpacing,
                ) { sub ->
                    SubscriptionRow(
                        sub = sub,
                        mutating = state.mutatingId == sub.id,
                        onTap = {
                            if (sub.listing.isNotBlank()) {
                                navController.open(
                                    MarketApp.listingDetail(sub.listing, sub.title),
                                )
                            }
                        },
                        onResubscribe = {
                            if (sub.listing.isNotBlank()) {
                                navController.open(MarketApp.checkout(sub.listing))
                            }
                        },
                        onPause = { viewModel.pause(sub.id) },
                        onResume = { viewModel.resume(sub.id) },
                        onReactivate = { viewModel.reactivate(sub.id) },
                        onUpdatePayment = { viewModel.updatePayment(sub.id) },
                        onCancelRequested = { pendingCancel = sub },
                    )
                }
            }
        }
    }

    pendingCancel?.let { sub ->
        MochiAlertDialog(
            onDismissRequest = { pendingCancel = null },
            title = stringResource(R.string.market_subscriptions_cancel_title),
            // A past-due subscription is cancelled at once: its renewal was
            // never paid.
            text = stringResource(
                if (sub.status == SubscriptionStatus.PAST_DUE) R.string.market_subscriptions_cancel_past_due_body
                else R.string.market_subscriptions_cancel_body,
            ),
            confirmText = stringResource(R.string.market_subscriptions_cancel_confirm),
            onConfirm = {
                viewModel.cancel(sub.id)
                pendingCancel = null
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}

@Composable
private fun SubscriptionRow(
    sub: Subscription,
    mutating: Boolean,
    onTap: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onReactivate: () -> Unit,
    onResubscribe: () -> Unit,
    onUpdatePayment: () -> Unit,
    onCancelRequested: () -> Unit,
) {
    val format = LocalFormat.current
    val currency = sub.currency ?: Currency.GBP
    val intervalText = if (sub.interval == Interval.YEARLY) {
        stringResource(R.string.market_subscribers_interval_year)
    } else {
        stringResource(R.string.market_subscribers_interval_month)
    }
    val cancelNote = cancelNote(sub).orEmpty()
    val renews = sub.ends > 0L && sub.cancelled == 0L &&
        (sub.status == SubscriptionStatus.ACTIVE || sub.status == SubscriptionStatus.PAST_DUE)
    MarketListRow(
        title = sub.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.market_listing_untitled),
        onClick = onTap,
        subtitle = if (renews) {
            stringResource(
                R.string.market_subscription_detail_next_billing,
                format.formatTimestamp(sub.ends),
            )
        } else {
            format.formatTimestamp(sub.created)
        },
        preview = cancelNote,
        badges = {
            MarketStatusBadge(
                status = sub.status?.name?.lowercase() ?: "",
                subject = StatusSubject.Subscription,
            )
        },
        trailing = {
            MarketListPrice(text = formatPrice(sub.amount, currency))
            MarketListNote(text = intervalText)
        },
    ) {
        Box {
            var menu by remember { mutableStateOf(false) }
            MochiIconButton(onClick = { menu = true }, enabled = !mutating) {
                Icon(
                    Icons.Default.MoreHoriz,
                    contentDescription = stringResource(R.string.market_subscriptions_actions_label),
                )
            }
            MochiDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for (action in subscriptionActions(sub)) {
                    when (action) {
                        SubscriptionAction.UPDATE_PAYMENT -> MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.market_subscriptions_action_update_payment)) },
                            onClick = { menu = false; onUpdatePayment() },
                            leadingIcon = { Icon(Icons.Outlined.CreditCard, contentDescription = null) },
                        )
                        SubscriptionAction.PAUSE -> MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.market_subscriptions_action_pause)) },
                            onClick = { menu = false; onPause() },
                            leadingIcon = { Icon(Icons.Outlined.Pause, contentDescription = null) },
                        )
                        SubscriptionAction.RESUME -> MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.market_subscriptions_action_resume)) },
                            onClick = { menu = false; onResume() },
                            leadingIcon = { Icon(Icons.Outlined.PlayArrow, contentDescription = null) },
                        )
                        SubscriptionAction.REACTIVATE -> MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.market_subscriptions_action_reactivate)) },
                            onClick = { menu = false; onReactivate() },
                            leadingIcon = { Icon(Icons.Outlined.Refresh, contentDescription = null) },
                        )
                        SubscriptionAction.RESUBSCRIBE -> MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.market_subscriptions_action_resubscribe)) },
                            onClick = {
                                menu = false
                                onResubscribe()
                            },
                            leadingIcon = { Icon(Icons.Default.Repeat, contentDescription = null) },
                        )
                        SubscriptionAction.CANCEL -> MochiDropdownMenuItem(
                            text = { Text(stringResource(R.string.market_subscriptions_action_cancel)) },
                            onClick = { menu = false; onCancelRequested() },
                            leadingIcon = { Icon(Icons.Outlined.Cancel, contentDescription = null) },
                        )
                    }
                }
            }
        }
    }
}

/** What a buyer can do to one of their subscriptions, from its row's menu. */
internal enum class SubscriptionAction { UPDATE_PAYMENT, PAUSE, RESUME, REACTIVATE, RESUBSCRIBE, CANCEL }

/**
 * The actions [sub] offers, in menu order: each only where the Comptroller
 * takes it. The billing portal, pause and resume refuse a subscription
 * scheduled to end. A past-due one is cancelled at once whether or not it is
 * scheduled to end, which stops Stripe retrying its unpaid renewal; and since
 * that is the usual way one comes to be scheduled (its listing was removed),
 * it is offered Cancel, never Reactivate. Reactivate needs the listing still
 * for sale, where the row says (a Comptroller from before sends no status).
 */
internal fun subscriptionActions(sub: Subscription): List<SubscriptionAction> = buildList {
    val pastDue = sub.status == SubscriptionStatus.PAST_DUE
    val scheduled = sub.cancelled > 0L
    if (pastDue && !scheduled) add(SubscriptionAction.UPDATE_PAYMENT)
    if (sub.status == SubscriptionStatus.ACTIVE && !scheduled) add(SubscriptionAction.PAUSE)
    if (sub.status == SubscriptionStatus.PAUSED && !scheduled) add(SubscriptionAction.RESUME)
    when {
        sub.status == SubscriptionStatus.CANCELLED -> add(SubscriptionAction.RESUBSCRIBE)
        pastDue || !scheduled -> add(SubscriptionAction.CANCEL)
        sub.listingStatus.isNullOrBlank() || sub.listingStatus == "active" -> add(SubscriptionAction.REACTIVATE)
    }
}

/**
 * When a subscription cancelled but still running ends: on its end date, or at
 * the end of the current period when the server has not set one. Null for one
 * not cancelled, or already over. Shared by the buyer's and the seller's lists.
 */
@Composable
internal fun cancelNote(subscription: Subscription): String? {
    val running = subscription.status == SubscriptionStatus.ACTIVE ||
        subscription.status == SubscriptionStatus.PAUSED
    if (subscription.cancelled <= 0L || !running) return null
    return if (subscription.ends > 0L) {
        stringResource(
            R.string.market_subscriptions_cancels_on,
            LocalFormat.current.formatTimestamp(subscription.ends),
        )
    } else {
        stringResource(R.string.market_subscriptions_cancels_period_end)
    }
}
