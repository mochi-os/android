// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chat.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import org.mochios.chat.model.ChatGap
import org.mochios.chat.model.ChatMessage
import java.util.TimeZone

/**
 * The list emits a load-older row and day headers, not one item per message.
 */
class MessageListTest {

    private fun message(id: String, created: Long) =
        ChatMessage(id = id, created = created, body = id)

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    // 2026-03-01 23:30 UTC — the same instant is 2026-03-02 in Sydney.
    private val lateEvening = 1772407800L

    @Test
    fun `a search marks its matches in the message's own text, after a capital dotted İ too`() {
        // İ lowercases to two characters, so positions found in a lowercased
        // copy fell one place late, and past the end near it.
        val marked = highlightQuery("İyi akşamlar dostlar canım", "LAR")
        assertEquals("İyi akşamlar dostlar canım", marked.text)
        assertEquals(listOf("lar", "lar"), marked.spanStyles.map { span -> marked.text.substring(span.start, span.end) })
        assertEquals(listOf("lar"), highlightQuery("İyi akşamlar", "lar").let { last -> last.spanStyles.map { span -> last.text.substring(span.start, span.end) } })
    }

    @Test
    fun `the last index counts headers and the load-older row, not messages`() {
        val messages = listOf(message("a", lateEvening), message("b", lateEvening + 60))
        val grouped = groupMessagesByDate(messages, utc)
        // One header plus two messages, and the load-older row above them.
        assertEquals(3, grouped.size)
        assertEquals(3, lastLazyIndex(grouped, more = true))
        assertEquals(2, lastLazyIndex(grouped, more = false))
    }

    /** The shipped bug: messages.size - 1 was short by headers + 1. */
    @Test
    fun `counting messages alone lands short of the newest row`() {
        val messages = listOf(message("a", lateEvening), message("b", lateEvening + 60))
        val grouped = groupMessagesByDate(messages, utc)
        assertEquals(3, lastLazyIndex(grouped, more = true))
        assertEquals(1, messages.size - 1)
    }

    @Test
    fun `an empty list has no last index to scroll to`() {
        assertEquals(0, lastLazyIndex(emptyList(), more = false))
        assertEquals(0, lastLazyIndex(emptyList(), more = true))
    }

    @Test
    fun `each day boundary gets exactly one header`() {
        val day = 24 * 60 * 60L
        val grouped = groupMessagesByDate(
            listOf(message("a", lateEvening), message("b", lateEvening + day), message("c", lateEvening + day + 60)),
            utc,
        )
        assertEquals(2, grouped.count { it is MessageListEntry.DateHeader })
        assertEquals(3, grouped.count { it is MessageListEntry.MessageItem })
    }

    @Test
    fun `a message from the socket is added in time order`() {
        val held = listOf(message("a", 100), message("c", 300))
        assertEquals(listOf("a", "b", "c"), held.adding(message("b", 200), more = false).map { it.id })
        assertEquals(listOf("a", "c", "d"), held.adding(message("d", 400), more = false).map { it.id })
        // Same second: the id breaks the tie, as the server orders a page.
        assertEquals(listOf("a", "b", "c"), listOf(message("a", 100), message("c", 100)).adding(message("b", 100), more = false).map { it.id })
    }

    @Test
    fun `a message older than everything loaded waits for paging while older pages remain`() {
        val held = listOf(message("b", 200), message("c", 300))
        assertEquals(listOf("b", "c"), held.adding(message("a", 100), more = true).map { it.id })
        assertEquals(listOf("a", "b", "c"), held.adding(message("a", 100), more = false).map { it.id })
    }

    @Test
    fun `an edit is applied only over an older one, and never to a tombstone`() {
        val held = message("a", 100).copy(edited = 50)
        assertEquals("newer", held.rewritten("newer", 60).body)
        assertEquals("a", held.rewritten("same", 50).body)
        assertEquals("a", held.rewritten("older", 40).body)
        val tombstone = held.tombstone()
        assertEquals("", tombstone.rewritten("again", 70).body)
    }

    /**
     * 23:30 -> 00:10 UTC spans midnight in UTC but not in Sydney, so the zone
     * decides the header count.
     */
    @Test
    fun `the zone decides where a day boundary falls`() {
        val messages = listOf(message("a", lateEvening), message("b", lateEvening + 40 * 60))
        val inUtc = groupMessagesByDate(messages, utc)
        val inSydney = groupMessagesByDate(messages, TimeZone.getTimeZone("Australia/Sydney"))
        assertEquals(2, inUtc.count { it is MessageListEntry.DateHeader })
        assertEquals(1, inSydney.count { it is MessageListEntry.DateHeader })
    }

    @Test
    fun `a run of history from before the account was added shows as one line where it starts`() {
        val day = 24 * 60 * 60L
        fun sealed(id: String, created: Long, encrypted: Int) =
            ChatMessage(id = id, created = created, encrypted = encrypted)
        val grouped = groupMessagesByDate(
            listOf(
                sealed("a", lateEvening, 2),
                // The next day, but within the run: no header of its own.
                sealed("b", lateEvening + day, 2),
                message("c", lateEvening + day + 60),
                sealed("d", lateEvening + day + 120, 2),
                sealed("e", lateEvening + day + 180, 2),
                sealed("f", lateEvening + day + 240, 3),
                sealed("g", lateEvening + day + 300, 1),
            ),
            utc,
        )
        assertEquals(
            listOf("date", "earlier a", "date", "message c", "earlier d", "message f", "message g"),
            grouped.map {
                when (it) {
                    is MessageListEntry.DateHeader -> "date"
                    is MessageListEntry.EarlierHistory -> "earlier " + it.message.id
                    is MessageListEntry.MessageItem -> "message " + it.message.id
                    is MessageListEntry.Gap -> "gap " + it.gap.member
                }
            },
        )
    }

    private fun rows(grouped: List<MessageListEntry>): List<String> = grouped.map {
        when (it) {
            is MessageListEntry.DateHeader -> "date"
            is MessageListEntry.EarlierHistory -> "earlier " + it.message.id
            is MessageListEntry.MessageItem -> "message " + it.message.id
            is MessageListEntry.Gap -> "gap " + it.gap.member + " " + it.gap.created
        }
    }

    @Test
    fun `a gap stands after the messages that had come when it was found`() {
        val messages = listOf(message("a", lateEvening), message("b", lateEvening + 60), message("c", lateEvening + 120))
        val grouped = groupMessagesByDate(messages, utc, listOf(ChatGap("b1", "Bea", lateEvening + 90)))
        assertEquals(
            listOf("date", "message a", "message b", "gap b1 ${lateEvening + 90}", "message c"),
            rows(grouped),
        )
    }

    @Test
    fun `a gap found after the newest message closes the list, in time order`() {
        val messages = listOf(message("a", lateEvening))
        val grouped = groupMessagesByDate(
            messages,
            utc,
            listOf(ChatGap("c1", "Cy", lateEvening + 200), ChatGap("b1", "Bea", lateEvening + 100)),
        )
        assertEquals(
            listOf("date", "message a", "gap b1 ${lateEvening + 100}", "gap c1 ${lateEvening + 200}"),
            rows(grouped),
        )
    }

    @Test
    fun `a gap found on a later day has that day's header`() {
        val day = 24 * 60 * 60L
        val messages = listOf(message("a", lateEvening), message("b", lateEvening + 2 * day))
        val grouped = groupMessagesByDate(messages, utc, listOf(ChatGap("b1", "", lateEvening + day)))
        assertEquals(
            listOf("date", "message a", "date", "gap b1 ${lateEvening + day}", "date", "message b"),
            rows(grouped),
        )
    }

    @Test
    fun `a gap inside a run of earlier history leaves the run as one line`() {
        fun sealed(id: String, created: Long) = ChatMessage(id = id, created = created, encrypted = 2)
        val grouped = groupMessagesByDate(
            listOf(sealed("a", lateEvening), sealed("b", lateEvening + 60), message("c", lateEvening + 120)),
            utc,
            listOf(ChatGap("b1", "Bea", lateEvening + 30)),
        )
        assertEquals(
            listOf("date", "earlier a", "gap b1 ${lateEvening + 30}", "message c"),
            rows(grouped),
        )
    }

    @Test
    fun `gaps from pages and frames are joined once each, in time order`() {
        val held = listOf(ChatGap("b1", "Bea", 300), ChatGap("c1", "Cy", 100))
        val joined = joinGaps(held, listOf(ChatGap("b1", "Bea", 300), ChatGap("b1", "Bea", 200)))
        assertEquals(listOf("c1" to 100L, "b1" to 200L, "b1" to 300L), joined.map { gap -> gap.member to gap.created })
    }

    @Test
    fun `a gap with no member or no time is dropped`() {
        val joined = joinGaps(emptyList(), listOf(ChatGap("", "Bea", 100), ChatGap("b1", "Bea", 0), ChatGap("b1", "Bea", 50)))
        assertEquals(listOf("b1" to 50L), joined.map { gap -> gap.member to gap.created })
    }

    @Test
    fun `a deleted message or one with text is never history`() {
        assertEquals(true, isEarlierHistory(ChatMessage(id = "a", encrypted = 2)))
        assertEquals(false, isEarlierHistory(ChatMessage(id = "a", encrypted = 2, deleted = true)))
        assertEquals(false, isEarlierHistory(ChatMessage(id = "a", encrypted = 2, body = "text")))
        assertEquals(false, isEarlierHistory(ChatMessage(id = "a", encrypted = 3)))
    }
}
