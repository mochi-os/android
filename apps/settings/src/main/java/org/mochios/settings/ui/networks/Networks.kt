// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.networks

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.providerName
import org.mochios.settings.R
import org.mochios.settings.api.Handle
import org.mochios.settings.api.NetworkAccount
import org.mochios.settings.api.NetworkFailure
import org.mochios.settings.api.NetworkFeed
import org.mochios.settings.api.NetworkProvider
import org.mochios.settings.api.NetworksData
import java.text.Normalizer

// What the Networks screen and the owner's Handles screen share: the networks'
// names, why a name cannot be reserved, and the rules the web page applies
// (apps/settings/web/src/features/user/networks.tsx).

/**
 * A network's name, from the one table every screen names a service by: a
 * hosted account on the fediverse goes by ActivityPub, the protocol it speaks.
 */
internal fun networkLabel(type: String): String = providerName(type)

/**
 * The provider an account on a network is linked through, where it is not the
 * network's own name: a fediverse account by Mastodon's.
 */
private val LINKED_THROUGH = mapOf("fediverse" to "mastodon")

/**
 * Where the screen takes someone another app sent to set up [network]: the
 * link form of the provider an account there is linked through, where the
 * server hosts no accounts on that network. A network it hosts needs nothing
 * more, as the screen opens on the handle chooser or the first handle's card.
 *
 * @return the provider to open the link dialog on, or null to open as usual.
 */
internal fun arrival(network: String?, networks: List<String>, providers: List<NetworkProvider>): String? {
    if (network.isNullOrEmpty() || network in networks) return null
    val type = LINKED_THROUGH[network] ?: network
    return type.takeIf { providers.any { it.type == type } }
}

/** Why a name cannot be reserved, in the user's words. */
@Composable
internal fun availabilityReason(reason: String): String = stringResource(
    when (reason) {
        "invalid" -> R.string.networks_reason_invalid
        "domain" -> R.string.networks_reason_domain
        "blocked" -> R.string.networks_reason_blocked
        "protected" -> R.string.networks_reason_protected
        "taken" -> R.string.networks_reason_taken
        "parent" -> R.string.networks_reason_parent
        "limit" -> R.string.networks_reason_limit
        else -> R.string.networks_reason_unavailable
    },
)

/**
 * A handle suggested from the person's name: its letters and digits,
 * lowercased and unaccented, within the rule of three to twenty characters
 * starting with a letter.
 */
internal fun suggestHandle(name: String): String {
    // Decomposed, an accent is a mark of its own, which the letters-and-digits
    // filter drops with the rest.
    val cleaned = Normalizer.normalize(name.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("[^a-z0-9]"), "")
        .replace(Regex("^[0-9]+"), "")
        .take(20)
    return if (cleaned.length >= 3) cleaned else ""
}

/**
 * A handle as the server keeps it: lower case, its separator an underscore
 * where a network's address writes a hyphen.
 */
internal fun normaliseHandle(name: String): String = name.trim().lowercase().replace('-', '_')

/** The handles the screen shows as cards: those that sit under no other. */
internal fun parentHandles(handles: List<Handle>): List<Handle> =
    handles.filter { it.kind == "handle" && it.parent.isEmpty() }
        .sortedWith(compareBy(NaturalCompare) { it.name })

/** The names under a handle, on its domain. */
internal fun childHandles(handles: List<Handle>, parent: Handle): List<Handle> =
    handles.filter { it.kind == "handle" && it.parent == parent.name && it.domain == parent.domain }
        .sortedWith(compareBy(NaturalCompare) { it.name })

/**
 * Whether the user may still reserve a handle: the server hosts a network, the
 * user has a domain to reserve on, and the limit allows it. A user who holds
 * handles still adds names under them, which core judges by the handle.
 */
internal fun mayReserve(data: NetworksData): Boolean =
    data.networks.isNotEmpty() && data.domains.isNotEmpty() &&
        (data.handles.unlimited || data.handles.counted < data.handles.limit)

/**
 * What a handle's network switch is busy and moved under: the whole handle,
 * since a name is unique only on its domain, so the same name on another of
 * the server's domains has a switch of its own. The view model's change and
 * the card both read it here, so the two cannot drift apart.
 */
internal fun networkKey(handle: Handle, network: String): String = "${handle.domain}/${handle.name}/$network"

/** What a handle's release is busy under, its own, so another handle's release queues behind it. */
internal fun releaseKey(handle: Handle): String = "release:${handle.domain}/${handle.name}"

/** The hosted account a network made of a handle, if switched on. */
internal fun hostedAccount(accounts: List<NetworkAccount>, handle: Handle, network: String): NetworkAccount? =
    accounts.firstOrNull { it.hosted && it.type == network && it.identifier == handle.addresses[network] }

/**
 * The networks a handle card has rows for, given the card's handle and the
 * names under it: those the server offers, then any one of them still has a
 * hosted account on since the server stopped offering it, so that the account
 * stays listed and can be switched off.
 */
internal fun handleNetworks(networks: List<String>, accounts: List<NetworkAccount>, rows: List<Handle>): List<String> {
    val extra = accounts
        .filter { account -> account.hosted && account.type !in networks && rows.any { it.addresses[account.type] == account.identifier } }
        .map { it.type }
    return (networks + extra).distinct()
}

/** The accounts linked on other servers, each a row of its own. */
internal fun linkedAccounts(accounts: List<NetworkAccount>): List<NetworkAccount> =
    accounts.filter { !it.hosted }.sortedWith(compareBy(NaturalCompare) { it.identifier })

/** The hosted accounts no handle card shows, in order of address. */
private fun uncarded(data: NetworksData): List<NetworkAccount> {
    val handles = data.handles.handles
    val shown = parentHandles(handles).flatMap { parent ->
        val rows = listOf(parent) + childHandles(handles, parent)
        val networks = handleNetworks(data.networks, data.accounts, rows)
        rows.flatMap { row -> networks.mapNotNull { hostedAccount(data.accounts, row, it) } }
    }.toSet()
    return data.accounts.filter { it.hosted && it !in shown }.sortedWith(compareBy(NaturalCompare) { it.identifier })
}

/**
 * The communities among them: a forum's account, made on a community name,
 * which has no card of its own.
 */
internal fun communityAccounts(data: NetworksData): List<NetworkAccount> = uncarded(data).filter { it.restoring == null }

/** The restored Bluesky and fediverse accounts not yet moved here, which no handle's card shows. */
internal fun arrivingAccounts(data: NetworksData): List<NetworkAccount> = uncarded(data).filter { it.restoring != null }

/**
 * The user's own handles a restored Bluesky or fediverse account may be moved
 * here onto: those on the domain with no other account of its network on
 * them, that no other restored account of its network would take. The
 * account itself may be the one on its own handle: restored with the address
 * it had, which that handle names. Any other hosted account of its network on
 * the handle keeps it, wherever each is listed.
 */
internal fun offeredHandles(
    account: NetworkAccount,
    accounts: List<NetworkAccount>,
    handles: List<Handle>,
    domain: String,
): List<Handle> = freeHandles(account, accounts, handles)
    .filter { it.domain == domain }
    .sortedWith(compareBy(NaturalCompare) { it.name })

/**
 * The domains a restored account whose domain the server does not name may
 * be moved onto: those the user may reserve on, and those of the handles
 * [offeredHandles] would give it, since an administrator may have given the
 * user a handle on a domain they may not reserve on. Each once, in order.
 */
internal fun offeredDomains(
    account: NetworkAccount,
    accounts: List<NetworkAccount>,
    handles: List<Handle>,
    domains: List<String>,
): List<String> = (domains + freeHandles(account, accounts, handles).map { it.domain })
    .distinct()
    .sortedWith(NaturalCompare)

/** The user's handles, on any domain, that no other account of [account]'s network is on or waits for. */
private fun freeHandles(account: NetworkAccount, accounts: List<NetworkAccount>, handles: List<Handle>): List<Handle> {
    val others = accounts.filter { it.id != account.id && it.type == account.type }
    val awaited = others.mapNotNull { it.restoring?.name }.map(::normaliseHandle)
    return handles.filter { it.kind == "handle" && it.name !in awaited && hostedAccount(others, it, account.type) == null }
}

/**
 * The server another app is given to sign in to an account: the bare domain
 * for XMPP, an address for the rest.
 */
internal fun serverAddress(account: NetworkAccount): String {
    val domain = account.domain.ifEmpty { account.server }
    return when {
        account.type == "xmpp" -> domain
        domain.isNotEmpty() -> "https://$domain"
        else -> ""
    }
}

/** Whether an account has a home feed: a hosted fediverse or Bluesky account of a person. */
internal fun homed(account: NetworkAccount): Boolean =
    account.hosted && account.kind != "group" && (account.type == "fediverse" || account.type == "bluesky")

/**
 * Whether a hosted account has keys of its own: a fediverse account signs with
 * one, a Bluesky account has its signing and rotation keys. Matrix signs per
 * domain and XMPP per device, so theirs have none.
 */
internal fun keyed(account: NetworkAccount): Boolean =
    account.type == "fediverse" || account.type == "bluesky"

/** What an account's row says of it, most pressing first, as the web's status column does. */
internal sealed interface AccountStatus {
    data object Restoring : AccountStatus
    data class Failure(val failure: NetworkFailure) : AccountStatus
    data class Failed(val message: String) : AccountStatus
    data class Moved(val to: String) : AccountStatus
    data object Off : AccountStatus
    data object HomeDeleted : AccountStatus
    data object HomePrivate : AccountStatus
    data object NoRecovery : AccountStatus
    data object Connected : AccountStatus
    data object Disconnected : AccountStatus
    data class Server(val server: String) : AccountStatus
}

internal fun accountStatus(account: NetworkAccount, feeds: List<NetworkFeed>, networks: List<String>): AccountStatus {
    val chat = account.type == "xmpp" || account.type == "matrix"
    val home = if (account.home.isNotEmpty()) feeds.firstOrNull { it.id == account.home } else null
    return when {
        // A hosted account stays listed, so it can be removed, after the server
        // stops offering its network; nothing reaches it until it is offered again.
        account.hosted && account.type !in networks -> AccountStatus.Off
        account.restoring != null -> AccountStatus.Restoring
        account.failure != null -> AccountStatus.Failure(account.failure)
        account.error.isNotEmpty() -> AccountStatus.Failed(account.error)
        account.moved.isNotEmpty() -> AccountStatus.Moved(account.moved)
        account.home.isNotEmpty() && home == null -> AccountStatus.HomeDeleted
        home != null && home.privacy != "public" -> AccountStatus.HomePrivate
        account.hosted && account.type == "bluesky" && !account.recovery -> AccountStatus.NoRecovery
        !account.hosted && chat -> if (account.connected) AccountStatus.Connected else AccountStatus.Disconnected
        else -> AccountStatus.Server(account.server)
    }
}

/** Why a linked account is not working, in the user's language, and when it tries again. */
@Composable
internal fun failureText(failure: NetworkFailure): String {
    val reason = when (failure.reason) {
        "unreachable" -> stringResource(R.string.networks_failure_unreachable)
        "status" -> stringResource(R.string.networks_failure_status, failure.status.toString())
        "closed" -> stringResource(R.string.networks_failure_closed)
        "blocked" -> stringResource(R.string.networks_failure_blocked)
        "signed_out" -> stringResource(R.string.networks_failure_signed_out)
        "encryption" -> stringResource(R.string.networks_failure_encryption)
        else -> stringResource(R.string.networks_failure_failed)
    }
    if (failure.retry <= 0) return reason
    return reason + "\n" + stringResource(R.string.networks_failure_retry, LocalFormat.current.formatTime(failure.retry))
}

/** The status in words, and whether it is a problem the user should see as one. */
@Composable
internal fun statusText(status: AccountStatus): Pair<String, Boolean> = when (status) {
    AccountStatus.Restoring -> stringResource(R.string.networks_restoring) to true
    is AccountStatus.Failure -> failureText(status.failure) to true
    is AccountStatus.Failed -> status.message to true
    is AccountStatus.Moved -> stringResource(R.string.networks_moved_to, status.to) to false
    AccountStatus.Off -> stringResource(R.string.networks_off) to true
    AccountStatus.HomeDeleted -> stringResource(R.string.networks_home_deleted) to true
    AccountStatus.HomePrivate -> stringResource(R.string.networks_home_private) to true
    AccountStatus.NoRecovery -> stringResource(R.string.networks_no_recovery) to true
    AccountStatus.Connected -> stringResource(R.string.networks_connected) to false
    AccountStatus.Disconnected -> stringResource(R.string.networks_not_connected) to false
    is AccountStatus.Server -> status.server to false
}
