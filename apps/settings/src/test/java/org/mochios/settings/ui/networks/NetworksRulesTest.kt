// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.networks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.settings.api.Handle
import org.mochios.settings.api.Handles
import org.mochios.settings.api.NetworkAccount
import org.mochios.settings.api.NetworkFailure
import org.mochios.settings.api.NetworkFeed
import org.mochios.settings.api.NetworkProvider
import org.mochios.settings.api.NetworkRestoring
import org.mochios.settings.api.NetworksData
import org.mochios.settings.api.OtherToken
import org.mochios.settings.ui.sessions.recentFirst

/** The rules the Networks screen shares with the web page. */
class NetworksRulesTest {

    @Test
    fun `a handle is suggested from the name, unaccented, starting with a letter`() {
        assertEquals("josealvarez", suggestHandle("José Álvarez"))
        assertEquals("ab12", suggestHandle("12ab12"))
        assertEquals("", suggestHandle("Al"))
        assertEquals("abcdefghijklmnopqrst", suggestHandle("abcdefghijklmnopqrstuvwxyz"))
    }

    @Test
    fun `a handle is compared as the server keeps it`() {
        assertEquals("alice_news", normaliseHandle(" Alice-News "))
    }

    @Test
    fun `the accounts moving here are listed apart from the communities, until one is on a handle's card`() {
        val alice = Handle(domain = "a.example", name = "alice", kind = "handle", addresses = mapOf("bluesky" to "alice.a.example"))
        val restoring = NetworkRestoring(name = "alice", domain = "a.example")
        val zed = NetworkAccount(id = "1", type = "bluesky", hosted = true, identifier = "zed.old.example", restoring = restoring)
        val bob = NetworkAccount(id = "2", type = "bluesky", hosted = true, identifier = "Bob.old.example", restoring = restoring)
        val carded = NetworkAccount(id = "3", type = "bluesky", hosted = true, identifier = "alice.a.example", restoring = restoring)
        val community = NetworkAccount(id = "4", type = "bluesky", hosted = true, kind = "group", identifier = "club.a.example")
        val data = NetworksData(networks = listOf("bluesky"), handles = Handles(handles = listOf(alice)), accounts = listOf(zed, community, carded, bob))
        assertEquals(listOf("2", "1"), arrivingAccounts(data).map { it.id })
        assertEquals(listOf("4"), communityAccounts(data).map { it.id })
    }

    @Test
    fun `an account moving here is offered the user's handles on its domain with no Bluesky account on them, in order`() {
        fun held(name: String, domain: String = "a.example", kind: String = "handle", parent: String = "") =
            Handle(domain = domain, name = name, kind = kind, parent = parent, addresses = mapOf("bluesky" to "${name.replace('_', '-')}.$domain"))
        val moving = NetworkAccount(id = "b1", type = "bluesky", hosted = true, identifier = "alice.old.example", restoring = NetworkRestoring(name = "zoe", domain = "a.example"))
        val other = NetworkAccount(id = "b2", type = "bluesky", hosted = true, identifier = "carol.old.example", restoring = NetworkRestoring(name = "Dave-x"))
        val bob = NetworkAccount(id = "b3", type = "bluesky", hosted = true, identifier = "bob.a.example")
        val handles = listOf(
            held("zoe"),
            held("sam10"),
            held("sam2"),
            held("alice_x", parent = "alice"),
            // With an account on it, awaited by another, a community's, and another domain's.
            held("bob"),
            held("dave_x"),
            held("club", kind = "community"),
            held("eve", domain = "own.example"),
        )
        // The name it waits for itself is no other account's.
        assertEquals(listOf("alice_x", "sam2", "sam10", "zoe"), offeredHandles(moving, listOf(moving, other, bob), handles, "a.example").map { it.name })
    }

    @Test
    fun `an account moving back onto its own handle is offered it, though the handle names the account itself`() {
        val alice = Handle(domain = "own.example", name = "alice", kind = "handle", addresses = mapOf("bluesky" to "alice.own.example"))
        val moving = NetworkAccount(id = "b1", type = "bluesky", hosted = true, identifier = "alice.own.example", restoring = NetworkRestoring(name = "alice", domain = "own.example"))
        val other = NetworkAccount(id = "b2", type = "bluesky", hosted = true, identifier = "alice.own.example")
        assertEquals(listOf("alice"), offeredHandles(moving, listOf(moving), listOf(alice), "own.example").map { it.name })
        // Another account on it still keeps it from being offered, whichever
        // of the two the list names first.
        assertEquals(emptyList<String>(), offeredHandles(moving, listOf(other, moving), listOf(alice), "own.example").map { it.name })
        assertEquals(emptyList<String>(), offeredHandles(moving, listOf(moving, other), listOf(alice), "own.example").map { it.name })
    }

    @Test
    fun `an account moving here is offered the domains of the handles it may take beside those the user may reserve on, once and in order`() {
        fun held(name: String, domain: String, kind: String = "handle") = Handle(domain = domain, name = name, kind = kind)
        val moving = NetworkAccount(id = "f1", type = "fediverse", hosted = true, identifier = "@alice@old.example", restoring = NetworkRestoring(name = "alice"))
        // Waits for carol, so carol's domain is not offered for her.
        val other = NetworkAccount(id = "f2", type = "fediverse", hosted = true, identifier = "@carol@old.example", restoring = NetworkRestoring(name = "carol"))
        val handles = listOf(
            held("alice", "given10.example"),
            held("zoe", "b.example"),
            held("sam", "given2.example"),
            held("carol", "taken.example"),
            held("club", "club.example", kind = "community"),
        )
        assertEquals(
            listOf("b.example", "given2.example", "given10.example"),
            offeredDomains(moving, listOf(moving, other), handles, listOf("b.example")),
        )
        // With none held, the domains the user may reserve on, as given.
        assertEquals(listOf("a.example", "b.example"), offeredDomains(moving, listOf(moving), emptyList(), listOf("a.example", "b.example")))
    }

    @Test
    fun `the cards are the handles under no other, and a card's names are those under it on its domain`() {
        val alice = Handle(domain = "a.example", name = "alice", kind = "handle")
        val zed = Handle(domain = "a.example", name = "Zed", kind = "handle")
        val news = Handle(domain = "a.example", name = "alice_news", parent = "alice", kind = "handle")
        val elsewhere = Handle(domain = "b.example", name = "alice_art", parent = "alice", kind = "handle")
        val community = Handle(domain = "a.example", name = "club", kind = "community")
        val all = listOf(zed, news, community, alice, elsewhere)
        assertEquals(listOf("alice", "Zed"), parentHandles(all).map { it.name })
        assertEquals(listOf("alice_news"), childHandles(all, alice).map { it.name })
    }

    @Test
    fun `an app sent here for a network the server only links opens the link form of its provider`() {
        val providers = listOf(NetworkProvider(type = "mastodon"), NetworkProvider(type = "matrix"))
        // THE POINT: a fediverse account is linked through Mastodon.
        assertEquals("mastodon", arrival("fediverse", emptyList(), providers))
        assertEquals("matrix", arrival("matrix", listOf("fediverse"), providers))
        // A hosted network opens as usual, on the chooser or the first handle's card.
        assertNull(arrival("fediverse", listOf("fediverse"), providers))
        // Nothing links it, or nothing was asked for.
        assertNull(arrival("xmpp", emptyList(), providers))
        assertNull(arrival(null, emptyList(), providers))
        assertNull(arrival("", emptyList(), providers))
    }

    @Test
    fun `a handle may be reserved only where a network is hosted, a domain is offered and the limit allows`() {
        val data = NetworksData(networks = listOf("fediverse"), domains = listOf("example.com"), handles = Handles(limit = 1, counted = 0))
        assertTrue(mayReserve(data))
        assertFalse(mayReserve(data.copy(handles = Handles(limit = 1, counted = 1))))
        assertTrue(mayReserve(data.copy(handles = Handles(limit = 1, counted = 1, unlimited = true))))
        assertFalse(mayReserve(data.copy(networks = emptyList())))
        // No domain the user may reserve on: every name would be refused.
        assertFalse(mayReserve(data.copy(domains = emptyList())))
        assertFalse(mayReserve(data.copy(domains = emptyList(), handles = Handles(unlimited = true))))
    }

    @Test
    fun `a network is switched on for a name when a hosted account has its address there`() {
        val handle = Handle(name = "alice", addresses = mapOf("fediverse" to "@alice@a.example"))
        val hosted = NetworkAccount(id = "1", type = "fediverse", hosted = true, identifier = "@alice@a.example")
        val linked = hosted.copy(id = "2", hosted = false)
        assertEquals("1", hostedAccount(listOf(linked, hosted), handle, "fediverse")?.id)
        assertNull(hostedAccount(listOf(linked), handle, "fediverse"))
        assertNull(hostedAccount(listOf(hosted), handle, "bluesky"))
    }

    @Test
    fun `the linked accounts are those not hosted, and the communities the hosted ones no card shows`() {
        val alice = Handle(domain = "a.example", name = "alice", kind = "handle", addresses = mapOf("fediverse" to "@alice@a.example"))
        val news = Handle(domain = "a.example", name = "alice_news", parent = "alice", kind = "handle", addresses = mapOf("fediverse" to "@alice_news@a.example"))
        val club = Handle(domain = "a.example", name = "club", kind = "community", addresses = mapOf("fediverse" to "@club@a.example"))
        val own = NetworkAccount(id = "1", type = "fediverse", hosted = true, identifier = "@alice@a.example")
        val name = NetworkAccount(id = "2", type = "fediverse", hosted = true, identifier = "@alice_news@a.example")
        val community = NetworkAccount(id = "3", type = "fediverse", hosted = true, kind = "group", identifier = "@club@a.example")
        val zed = NetworkAccount(id = "4", type = "mastodon", identifier = "@Zed@m.example")
        val bob = NetworkAccount(id = "5", type = "mastodon", identifier = "@bob@m.example")
        val data = NetworksData(
            networks = listOf("fediverse"),
            handles = Handles(handles = listOf(club, news, alice)),
            accounts = listOf(zed, community, own, bob, name),
        )
        assertEquals(listOf("5", "4"), linkedAccounts(data.accounts).map { it.id })
        assertEquals(listOf("3"), communityAccounts(data).map { it.id })
    }

    @Test
    fun `a card has rows for the offered networks, then one a name under it still has an account on`() {
        val alice = Handle(name = "alice", kind = "handle", addresses = mapOf("fediverse" to "@alice@a.example", "xmpp" to "alice@a.example"))
        val news = Handle(name = "alice_news", parent = "alice", kind = "handle", addresses = mapOf("xmpp" to "alice_news@a.example", "matrix" to "@alice_news:a.example"))
        val accounts = listOf(
            NetworkAccount(id = "1", type = "xmpp", hosted = true, identifier = "alice@a.example"),
            NetworkAccount(id = "2", type = "xmpp", hosted = true, identifier = "alice_news@a.example"),
            NetworkAccount(id = "3", type = "matrix", hosted = true, identifier = "@alice_news:a.example"),
            NetworkAccount(id = "4", type = "lemmy", identifier = "alice@a.example"),
        )
        assertEquals(listOf("fediverse", "xmpp", "matrix"), handleNetworks(listOf("fediverse"), accounts, listOf(alice, news)))
        assertEquals(listOf("fediverse"), handleNetworks(listOf("fediverse"), accounts.drop(1), listOf(alice)))
        val data = NetworksData(networks = listOf("fediverse"), handles = Handles(handles = listOf(alice, news)), accounts = accounts)
        assertEquals(emptyList<String>(), communityAccounts(data).map { it.id })
    }

    @Test
    fun `another app is given the bare domain for XMPP and an address otherwise`() {
        assertEquals("a.example", serverAddress(NetworkAccount(type = "xmpp", domain = "a.example")))
        assertEquals("https://a.example", serverAddress(NetworkAccount(type = "fediverse", domain = "a.example")))
        assertEquals("https://s.example", serverAddress(NetworkAccount(type = "bluesky", server = "s.example")))
        assertEquals("", serverAddress(NetworkAccount(type = "matrix")))
    }

    @Test
    fun `only a hosted fediverse or Bluesky account of a person has a home feed`() {
        assertTrue(homed(NetworkAccount(type = "fediverse", hosted = true)))
        assertTrue(homed(NetworkAccount(type = "bluesky", hosted = true)))
        assertFalse(homed(NetworkAccount(type = "fediverse", hosted = true, kind = "group")))
        assertFalse(homed(NetworkAccount(type = "xmpp", hosted = true)))
        assertFalse(homed(NetworkAccount(type = "fediverse", hosted = false)))
    }

    @Test
    fun `an account's card says the most pressing thing about it`() {
        val feeds = listOf(NetworkFeed(id = "f", privacy = "private"))
        val base = NetworkAccount(type = "fediverse", hosted = true, server = "a.example")
        val offered = listOf("fediverse", "bluesky", "matrix", "xmpp")
        assertEquals(AccountStatus.Failure(NetworkFailure("closed")), accountStatus(base.copy(failure = NetworkFailure("closed"), error = "refused"), feeds, offered))
        assertEquals(AccountStatus.Failed("refused"), accountStatus(base.copy(error = "refused", moved = "x"), feeds, offered))
        assertEquals(AccountStatus.Moved("@a@b"), accountStatus(base.copy(moved = "@a@b", home = "gone"), feeds, offered))
        assertEquals(AccountStatus.HomeDeleted, accountStatus(base.copy(home = "gone"), feeds, offered))
        assertEquals(AccountStatus.HomePrivate, accountStatus(base.copy(home = "f"), feeds, offered))
        assertEquals(AccountStatus.NoRecovery, accountStatus(base.copy(type = "bluesky"), feeds, offered))
        assertEquals(AccountStatus.Server("a.example"), accountStatus(base.copy(type = "bluesky", recovery = true), feeds, offered))
        assertEquals(AccountStatus.Connected, accountStatus(NetworkAccount(type = "matrix", connected = true), feeds, offered))
        assertEquals(AccountStatus.Disconnected, accountStatus(NetworkAccount(type = "xmpp"), feeds, offered))
        assertEquals(AccountStatus.Server("a.example"), accountStatus(base, feeds, offered))
        // A hosted account on a network the server no longer offers says so first;
        // a linked one is not the server's to switch off.
        assertEquals(AccountStatus.Off, accountStatus(base.copy(error = "refused"), feeds, listOf("bluesky")))
        assertEquals(AccountStatus.Failed("refused"), accountStatus(base.copy(hosted = false, error = "refused"), feeds, emptyList()))
        // A restored one not yet moved here says so before anything else of it, whatever
        // handle it would take; moved, it says what any other would.
        val restoring = base.copy(type = "bluesky", error = "refused", restoring = NetworkRestoring(name = "alice", domain = "a.example"))
        assertEquals(AccountStatus.Restoring, accountStatus(restoring, feeds, offered))
        assertEquals(AccountStatus.Restoring, accountStatus(restoring.copy(restoring = NetworkRestoring(name = "zoe")), feeds, offered))
        assertEquals(AccountStatus.Failed("refused"), accountStatus(restoring.copy(restoring = null), feeds, offered))
        assertEquals(AccountStatus.Off, accountStatus(restoring, feeds, listOf("fediverse")))
    }

    @Test
    fun `sign-ins and passwords are listed most recently used first, then most recently made`() {
        val tokens = listOf(
            OtherToken(hash = "old", used = 10, created = 1),
            OtherToken(hash = "unused", used = 0, created = 50),
            OtherToken(hash = "recent", used = 20, created = 2),
            OtherToken(hash = "unused-new", used = 0, created = 60),
        )
        assertEquals(listOf("recent", "old", "unused-new", "unused"), recentFirst(tokens).map { it.hash })
    }
}
