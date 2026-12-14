// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.navigation

import android.net.Uri
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import org.mochios.android.util.segment
import org.mochios.market.ui.account.AccountSettingsScreen
import org.mochios.market.ui.account.PublicProfileScreen
import org.mochios.market.ui.account.SellerSettingsScreen
import org.mochios.market.ui.browse.HomeScreen
import org.mochios.market.ui.buying.MyBidsScreen
import org.mochios.market.ui.buying.MyPurchasesScreen
import org.mochios.market.ui.buying.MySubscriptionsScreen
import org.mochios.market.ui.buying.PurchaseDetailScreen
import org.mochios.market.ui.buying.SavedListingsScreen
import org.mochios.market.ui.checkout.CheckoutScreen
import org.mochios.market.ui.editor.EditListingScreen
import org.mochios.market.ui.listing.ListingDetailScreen
import org.mochios.market.ui.messages.MessageThreadScreen
import org.mochios.market.ui.messages.MessagesInboxScreen
import org.mochios.market.ui.reviews.ReviewsScreen
import org.mochios.market.ui.selling.CreateListingScreen
import org.mochios.market.ui.selling.MyListingsScreen
import org.mochios.market.ui.selling.MySalesScreen
import org.mochios.market.ui.selling.MySubscribersScreen
import org.mochios.market.ui.selling.SaleDetailScreen

/**
 * Market routes. All class-level (no entity prefix) and all assume a signed-in
 * session.
 */
object MarketApp {
    // ---- Class-level routes ----
    const val HOME = "market"
    /** Pattern used when navigating to the browse screen pre-filtered by category. */
    const val HOME_PATTERN = "market?category={category}"
    const val LISTINGS = "market/listings"
    const val SALES = "market/sales"
    const val SUBSCRIBERS = "market/subscribers"
    const val PURCHASES = "market/purchases"
    const val SAVED = "market/saved"
    const val BIDS = "market/bids"
    const val SUBSCRIPTIONS = "market/subscriptions"
    const val MESSAGES = "market/messages"
    const val REVIEWS = "market/reviews"
    const val ACCOUNT = "market/account"
    const val SELLER_SETTINGS = "market/account/seller"
    /**
     * The seller settings route also receives Stripe's OAuth return: the
     * callback hands an app-platform state to `mochi://market/stripe/oauth`,
     * and MainActivity maps it here with Stripe's raw parameters.
     */
    const val SELLER_SETTINGS_PATTERN =
        "market/account/seller?state={state}&error={error}&error_description={error_description}"
    /**
     * The purchases and the subscriptions also receive a return from Stripe
     * Checkout: `session` names the Checkout session the buyer came back
     * from, which the screen asks the Comptroller about (CheckoutReturn).
     */
    const val PURCHASES_PATTERN = "market/purchases?session={session}"
    const val SUBSCRIPTIONS_PATTERN = "market/subscriptions?session={session}"

    // ---- Detail route patterns ----
    const val LISTING_DETAIL = "market/listing/{id}?title={title}"
    const val LISTING_EDIT = "market/listing/{id}/edit"
    const val CREATE_LISTING = "market/listings/create"
    const val NEW_LISTING = "market/listings/new?title={title}"
    const val CHECKOUT = "market/checkout/{listingId}"
    const val PURCHASE_DETAIL = "market/purchases/{orderId}"
    const val SALE_DETAIL = "market/sales/{orderId}"
    /**
     * A conversation about a listing; `new` as the thread opens (or reopens)
     * the caller's, and a seller names the [buyer] it is with.
     */
    const val MESSAGE_THREAD = "market/messages/{listingId}/{threadId}?buyer={buyer}"
    /** A conversation known by its id alone, as an order's message link names it. */
    const val CONVERSATION = "market/messages/{threadId}"
    const val PROFILE_PATTERN = "market/account/{accountId}"

    // ---- Detail route builders ----
    // Every id goes into its route as one segment (segment()): one holding a
    // slash or a question mark would otherwise name another route, or carry
    // a query of its own. Null for an id no segment can carry, which opens
    // nothing ([open]).
    fun listingDetail(id: String, title: String? = null): String? {
        val part = segment(id) ?: return null
        val query = title?.takeIf { text -> text.isNotBlank() }?.let { text -> "?title=${Uri.encode(text)}" }
        return "market/listing/$part${query.orEmpty()}"
    }
    fun listingEdit(id: String): String? = segment(id)?.let { part -> "market/listing/$part/edit" }
    // Title comes from CreateListingScreen; the editor seeds its state with it
    // and still creates the listing row lazily on first save.
    fun newListing(title: String) = "market/listings/new?title=" + Uri.encode(title)
    fun checkout(listingId: String): String? = segment(listingId)?.let { part -> "market/checkout/$part" }
    fun purchaseDetail(orderId: String): String? = segment(orderId)?.let { part -> "market/purchases/$part" }
    /** The purchases, asking what became of Checkout [session] when it is one. */
    fun purchases(session: String?): String = checkoutSession(session)?.let { value -> "$PURCHASES?session=$value" } ?: PURCHASES
    /** The subscriptions, asking what became of Checkout [session] when it is one. */
    fun subscriptions(session: String?): String =
        checkoutSession(session)?.let { value -> "$SUBSCRIPTIONS?session=$value" } ?: SUBSCRIPTIONS

    /**
     * [value] when it has the shape of a Stripe Checkout session id
     * (`cs_test_...`, `cs_live_...`), else null. It rides in an intent any app
     * can send, so it may carry nothing a route or a request would read as
     * more than one value; the Comptroller answers only for the caller's own
     * sessions.
     */
    fun checkoutSession(value: String?): String? = value?.takeIf { text -> text.matches(SESSION) }
    fun saleDetail(orderId: String): String? = segment(orderId)?.let { part -> "market/sales/$part" }
    fun messageThread(listingId: String, threadId: String, buyer: String? = null): String? {
        val listing = segment(listingId) ?: return null
        val thread = segment(threadId) ?: return null
        val query = buyer?.takeIf { id -> id.isNotBlank() }?.let { id -> "?buyer=${Uri.encode(id)}" }
        return "market/messages/$listing/$thread${query.orEmpty()}"
    }
    fun conversation(threadId: String): String? = segment(threadId)?.let { part -> "market/messages/$part" }
    /**
     * An account's profile, addressed by the [fingerprint] where the
     * Comptroller sends one, else by its [accountId], which it accepts as well.
     */
    fun publicProfile(accountId: String, fingerprint: String? = null): String? =
        segment(fingerprint?.takeIf { value -> value.isNotBlank() } ?: accountId)?.let { part -> "market/account/$part" }

    /** Seller settings carrying Stripe's OAuth return, for the deep-link handler. */
    fun sellerSettings(state: String?, error: String?, errorDescription: String?): String {
        val query = listOf("state" to state, "error" to error, "error_description" to errorDescription)
            .filter { !it.second.isNullOrBlank() }
            .joinToString("&") { (name, value) -> name + "=" + Uri.encode(value) }
        return if (query.isEmpty()) SELLER_SETTINGS else "$SELLER_SETTINGS?$query"
    }

    /**
     * The screens a `/market/...` link opens over the market home, in order,
     * from the path after `market/` and a reader of its query, for every shape
     * the Comptroller writes: a listing (`listings/<id>`, or `listing/<id>` as
     * this client's own shortcuts write it) with its conversation on top when
     * the link names one (`listings/<id>/messages/<thread>`), or the seller's
     * listings for `listings` alone; the bids; a purchase or a sale, with the
     * conversation on top for `?thread=<id>`, or the purchases or the sales;
     * the subscriptions and the subscribers; the account, an account's
     * profile, or the seller settings a Stripe return carries. Empty for a
     * link that names none of them: the home alone.
     */
    fun linkRoutes(parts: List<String>, query: (String) -> String?): List<String> {
        val id = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
        return when (parts.getOrNull(0)) {
            "listing", "listings" -> {
                if (id == null) return listOf(LISTINGS)
                val thread = parts.getOrNull(3)?.takeIf { parts.getOrNull(2) == "messages" && it.isNotEmpty() }
                listOfNotNull(listingDetail(id), thread?.let { messageThread(id, it) })
            }
            "bids" -> listOf(BIDS)
            "purchases" -> order(id, purchases(query("session")), purchaseDetail(id.orEmpty()), query("thread"))
            "sales" -> order(id, SALES, saleDetail(id.orEmpty()), query("thread"))
            "subscriptions" -> listOf(subscriptions(query("session")))
            "subscribers" -> listOf(SUBSCRIBERS)
            "account" -> when (id) {
                null -> listOf(ACCOUNT)
                "seller" -> listOf(
                    sellerSettings(query("state"), query("error"), query("error_description")),
                )
                else -> listOfNotNull(publicProfile(id))
            }
            else -> emptyList()
        }
    }

    /**
     * An order's page, or the [list] it is in when the link names no order,
     * with the conversation [thread] names on top, so Back from it lands on
     * the order. A thread that is not an id is left out, and the list stands
     * for an order whose id no route can carry.
     */
    private fun order(id: String?, list: String, page: String?, thread: String?): List<String> {
        if (id == null || page == null) return listOf(list)
        val conversation = thread?.takeIf { value -> value.matches(IDENTIFIER) }?.let { value -> conversation(value) }
        return listOfNotNull(page, conversation)
    }

    /**
     * Where Stripe Checkout's return to the app (`mochi://market/checkout/<outcome>`)
     * leads, as a `/market/...` link: a subscription to the subscriptions, any
     * other success to the purchases, either carrying the Checkout [session]
     * so the screen asks what became of the payment rather than take the
     * return as proof of it, and a cancel back to its listing, or the market
     * when the listing is not an id. Null for an outcome it does not know. The
     * values ride in an intent any app can send, so a listing is accepted only
     * in an identifier's shape and a session only in a session's: neither can
     * smuggle path segments or a query of its own into the route.
     */
    fun checkoutReturn(outcome: String, kind: String?, listing: String?, session: String? = null): String? = when (outcome) {
        "success" -> {
            val query = checkoutSession(session)?.let { value -> "?session=$value" }.orEmpty()
            (if (kind == "subscription") "/market/subscriptions" else "/market/purchases") + query
        }
        "cancel" -> listing?.takeIf { value -> value.matches(IDENTIFIER) }
            ?.let { value -> "/market/listing/$value" }
            ?: "/market"
        else -> null
    }

    /** The shape of an id a link may carry into a route. */
    private val IDENTIFIER = Regex("[A-Za-z0-9]{1,64}")

    /** The shape of a Stripe Checkout session id. */
    private val SESSION = Regex("cs_[A-Za-z0-9_]{1,250}")
}

/** Go to [route], one of [MarketApp]'s builders' answers: none, for an id no route can carry, goes nowhere. */
fun NavController.open(route: String?) {
    if (route != null) navigate(route)
}

/** [open] with the navigation's options. */
fun NavController.open(route: String?, builder: NavOptionsBuilder.() -> Unit) {
    if (route != null) navigate(route, builder)
}

/**
 * Registers every market route; detail screens read their id from
 * SavedStateHandle in the ViewModel.
 */
fun NavGraphBuilder.marketNavGraph(
    navController: NavController,
    onOpenNotifications: () -> Unit,
) {
    // ---- Class-level routes ----
    composable(
        route = MarketApp.HOME_PATTERN,
        arguments = listOf(
            navArgument("category") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
        ),
    ) {
        HomeScreen(
            navController = navController,
            onOpenNotifications = onOpenNotifications,
        )
    }
    composable(MarketApp.LISTINGS) { MyListingsScreen(navController = navController) }
    composable(MarketApp.SALES) { MySalesScreen(navController = navController) }
    composable(MarketApp.SUBSCRIBERS) { MySubscribersScreen(navController = navController) }
    composable(
        route = MarketApp.PURCHASES_PATTERN,
        arguments = listOf(checkoutArgument()),
    ) { MyPurchasesScreen(navController = navController) }
    composable(MarketApp.SAVED) { SavedListingsScreen(navController = navController) }
    composable(MarketApp.BIDS) { MyBidsScreen(navController = navController) }
    composable(
        route = MarketApp.SUBSCRIPTIONS_PATTERN,
        arguments = listOf(checkoutArgument()),
    ) { MySubscriptionsScreen(navController = navController) }
    composable(MarketApp.MESSAGES) { MessagesInboxScreen(navController = navController) }
    composable(MarketApp.REVIEWS) { ReviewsScreen(navController = navController) }
    composable(MarketApp.ACCOUNT) { AccountSettingsScreen(navController = navController) }
    composable(
        route = MarketApp.SELLER_SETTINGS_PATTERN,
        arguments = listOf("state", "error", "error_description").map { name ->
            navArgument(name) {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            }
        },
    ) {
        // The screen's view model reads a Stripe return from these arguments
        // and completes it once.
        SellerSettingsScreen(navController = navController)
    }

    // ---- Detail routes ----
    composable(MarketApp.CREATE_LISTING) { CreateListingScreen(navController = navController) }
    composable(
        route = MarketApp.NEW_LISTING,
        arguments = listOf(navArgument("title") { type = NavType.StringType; defaultValue = "" }),
    ) { EditListingScreen(navController = navController) }
    composable(
        route = MarketApp.LISTING_DETAIL,
        arguments = listOf(
            navArgument("id") { type = NavType.StringType },
            navArgument("title") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
        ),
    ) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        ListingDetailScreen(
            listingId = id,
            navController = navController,
            initialTitle = entry.arguments?.getString("title").orEmpty(),
        )
    }
    composable(
        route = MarketApp.LISTING_EDIT,
        arguments = listOf(navArgument("id") { type = NavType.StringType }),
    ) { EditListingScreen(navController = navController) }
    composable(
        route = MarketApp.CHECKOUT,
        arguments = listOf(navArgument("listingId") { type = NavType.StringType }),
    ) { CheckoutScreen(navController = navController) }
    composable(
        route = MarketApp.PURCHASE_DETAIL,
        arguments = listOf(navArgument("orderId") { type = NavType.StringType }),
    ) { PurchaseDetailScreen(navController = navController) }
    composable(
        route = MarketApp.SALE_DETAIL,
        arguments = listOf(navArgument("orderId") { type = NavType.StringType }),
    ) { SaleDetailScreen(navController = navController) }
    composable(
        route = MarketApp.MESSAGE_THREAD,
        arguments = listOf(
            navArgument("listingId") { type = NavType.StringType },
            navArgument("threadId") { type = NavType.StringType },
            navArgument("buyer") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
        ),
    ) { MessageThreadScreen(navController = navController) }
    composable(
        route = MarketApp.CONVERSATION,
        arguments = listOf(navArgument("threadId") { type = NavType.StringType }),
    ) { MessageThreadScreen(navController = navController) }
    composable(
        route = MarketApp.PROFILE_PATTERN,
        arguments = listOf(navArgument("accountId") { type = NavType.StringType }),
    ) { PublicProfileScreen(navController = navController) }
}

/** The Stripe Checkout session a purchases or subscriptions route may carry, none by default. */
private fun checkoutArgument() = navArgument("session") {
    type = NavType.StringType
    nullable = true
    defaultValue = null
}
