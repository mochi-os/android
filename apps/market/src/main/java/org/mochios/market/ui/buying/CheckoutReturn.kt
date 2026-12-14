// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.buying

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.messageOrFallback
import org.mochios.android.api.toMochiError
import org.mochios.market.R
import org.mochios.market.navigation.MarketApp
import org.mochios.market.repository.MarketRepository

/** What a return from Stripe Checkout turned out to be, for the screen to say once. */
sealed interface CheckoutNotice {
    /** Paid, and fulfilled: the list was read again. */
    data object Paid : CheckoutNotice
    /** A delayed payment method still under way. */
    data object Processing : CheckoutNotice
    /** Not paid, or the session expired. */
    data object Unpaid : CheckoutNotice
    /** The Comptroller could not be asked. */
    data class Failed(val error: MochiError) : CheckoutNotice
}

/**
 * The return from Stripe Checkout a purchases or subscriptions screen was
 * opened with: `session` in its [handle], the Checkout session the buyer came
 * back from. The buyer is often back before Stripe's webhook has made the
 * order, so the return is not taken as proof of the payment: the Comptroller
 * is asked once what became of it, as the web's useCheckoutReturn asks. It
 * fulfils a paid session as the webhook would, so [paid] reads the list again.
 */
class CheckoutReturn(
    private val handle: SavedStateHandle,
    private val repository: MarketRepository,
    private val scope: CoroutineScope,
    private val paid: () -> Unit,
) {
    private val _notice = MutableStateFlow<CheckoutNotice?>(null)
    val notice: StateFlow<CheckoutNotice?> = _notice.asStateFlow()

    /** Ask about the session the screen was opened with, if any, once. */
    fun start() {
        val session = MarketApp.checkoutSession(handle.get<String>(SESSION)) ?: return
        // Asked once: a screen restored later does not ask again.
        handle.remove<String>(SESSION)
        scope.launch {
            _notice.value = try {
                when (repository.confirmCheckout(session).status) {
                    "paid" -> {
                        paid()
                        CheckoutNotice.Paid
                    }
                    "processing" -> CheckoutNotice.Processing
                    else -> CheckoutNotice.Unpaid
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CheckoutNotice.Failed(e.toMochiError())
            }
        }
    }

    /** The screen has said [notice]. */
    fun shown() {
        _notice.value = null
    }

    private companion object {
        const val SESSION = "session"
    }
}

/** Says what [checkout] found once, [paidMessage] for a paid session. */
@Composable
fun CheckoutNoticeEffect(checkout: CheckoutReturn, @StringRes paidMessage: Int) {
    val notice by checkout.notice.collectAsState()
    val context = LocalContext.current
    val resources = LocalResources.current
    LaunchedEffect(notice) {
        val message = when (val shown = notice) {
            null -> return@LaunchedEffect
            CheckoutNotice.Paid -> resources.getString(paidMessage)
            CheckoutNotice.Processing -> resources.getString(R.string.market_checkout_payment_processing)
            CheckoutNotice.Unpaid -> resources.getString(R.string.market_checkout_unpaid)
            is CheckoutNotice.Failed -> shown.error.messageOrFallback(resources.getString(R.string.market_checkout_check_failed))
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        checkout.shown()
    }
}
