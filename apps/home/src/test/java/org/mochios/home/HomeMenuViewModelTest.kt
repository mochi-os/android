// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.home

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.mochios.android.notifications.MochiNotification
import org.mochios.android.notifications.NotificationCategory
import org.mochios.android.notifications.NotificationTopic
import org.mochios.home.repository.MenuSource
import org.mochios.home.repository.Person
import org.mochios.home.ui.HomeMenuViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The user menu's view model over a source that answers as a test tells it to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeMenuViewModelTest {

    private val chat = MochiNotification(id = "1", app = "chat", topic = "message", `object` = "c", title = "Hello")
    private val feeds = MochiNotification(id = "2", app = "feeds", topic = "post", `object` = "f", title = "Post")

    private class Source : MenuSource {
        override val count: StateFlow<Int> = MutableStateFlow(0)
        override val readings: StateFlow<Int> = MutableStateFlow(0)
        var followed = false
        var recounts = 0
        var unread = listOf<MochiNotification>()
        val read = mutableListOf<String>()
        var readAll = 0
        val moved = mutableListOf<Pair<String, String?>>()
        var fail = false
        var categories: CompletableDeferred<List<NotificationCategory>>? = null
        var topics = mapOf<String, NotificationTopic?>()
        var accent: String? = null
        var styleFails = false
        val styled = mutableListOf<String>()
        var personFails = false
        var held: Person? = null
        /** How many times the server has been asked who is signed in. */
        var asked = 0
        /** Set, the device's account, then the server, answer only once it completes. */
        var holding: CompletableDeferred<Person?>? = null
        var asking: CompletableDeferred<Person>? = null

        override fun follow() {
            followed = true
        }
        override suspend fun recount() {
            recounts++
        }
        override suspend fun person(): Person {
            asked++
            asking?.let { return it.await() }
            if (personFails) throw RuntimeException("offline")
            return Person("p1", "Ada")
        }
        override suspend fun held() = holding?.await() ?: held
        override suspend fun accent(identity: String): String? {
            styled += identity
            if (styleFails) throw RuntimeException("HTTP 502")
            return accent
        }
        override suspend fun unread(): List<MochiNotification> {
            if (fail) throw RuntimeException("HTTP 500")
            return unread
        }
        override suspend fun read(id: String) {
            if (fail) throw RuntimeException("HTTP 500")
            read += id
        }
        override suspend fun readAll() {
            if (fail) throw RuntimeException("HTTP 500")
            readAll++
        }
        override suspend fun categories(): List<NotificationCategory> =
            categories?.await() ?: listOf(NotificationCategory(id = "a", label = "Normal"))
        override suspend fun topic(notification: MochiNotification) = topics[notification.id]
        override suspend fun categorise(notification: MochiNotification, category: String?) {
            moved += notification.id to category
        }
    }

    private fun model(source: Source): HomeMenuViewModel {
        // A failure's message is read through the app's context.
        AppContext.set(RuntimeEnvironment.getApplication())
        return HomeMenuViewModel(source).also { settle() }
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    /** Clears [model], as leaving the home screen does: its scope is cancelled, with whatever it waits on. */
    private fun clear(model: ViewModel) {
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
        settle()
    }

    // Each read's cancellation was taken for a failed read, and the start
    // went on to the next request as the screen was left.
    @Test
    fun `a start left while the device's account is read asks the server nothing`() {
        val source = Source().apply { holding = CompletableDeferred() }
        val model = model(source)
        clear(model)
        assertEquals("THE POINT: no request once left", 0, source.asked)
        assertEquals("", model.state.value.identity)
    }

    @Test
    fun `a start left while the server is asked who is signed in reads no accent`() {
        val source = Source().apply {
            held = Person("p1", "Ada on this phone")
            asking = CompletableDeferred()
        }
        val model = model(source)
        assertEquals(1, source.asked)
        clear(model)
        assertEquals("THE POINT: no request once left", emptyList<String>(), source.styled)
        assertEquals("Ada on this phone", model.state.value.name)
    }

    // The home screen's first return arrives as it opens, while the start is
    // still asking: it asked who is signed in, and for the style, a second time.
    @Test
    fun `a return while the start is still asking who is signed in asks nothing more`() {
        val asking = CompletableDeferred<Person>()
        val source = Source().apply {
            this.asking = asking
            accent = "#00ff00"
        }
        val model = model(source)
        model.restyle()
        settle()
        assertEquals("THE POINT: one identity request", 1, source.asked)
        asking.complete(Person("p1", "Ada"))
        settle()
        assertEquals("and one style request", listOf("p1"), source.styled)
        assertEquals("#00ff00", model.state.value.accent)
        model.restyle()
        settle()
        assertEquals("once known, a return reads the accent alone", 1, source.asked)
        assertEquals(listOf("p1", "p1"), source.styled)
    }

    @Test
    fun `it follows the count and knows who is signed in`() {
        val source = Source()
        val model = model(source)
        assertTrue(source.followed)
        assertEquals("Ada", model.state.value.name)
        assertEquals("p1", model.state.value.identity)
    }

    @Test
    fun `a first read that failed is made again as the home screen returns`() {
        val source = Source().apply {
            personFails = true
            accent = "#00ff00"
        }
        val model = model(source)
        assertEquals("", model.state.value.identity)
        source.personFails = false
        model.restyle()
        settle()
        assertEquals("Ada", model.state.value.name)
        assertEquals("p1", model.state.value.identity)
        assertEquals("then the accent", "#00ff00", model.state.value.accent)
    }

    @Test
    fun `who the device holds draws the avatar while the server cannot be reached`() {
        val source = Source().apply {
            personFails = true
            held = Person("p1", "Ada on this phone")
        }
        val model = model(source)
        assertEquals("Ada on this phone", model.state.value.name)
        assertEquals("p1", model.state.value.identity)
        source.personFails = false
        model.restyle()
        settle()
        assertEquals("the server's word replaces it", "Ada", model.state.value.name)
    }

    @Test
    fun `it reads the user's accent once it knows who they are`() {
        val source = Source().apply { accent = "#00ff00" }
        val model = model(source)
        assertEquals(listOf("p1"), source.styled)
        assertEquals("#00ff00", model.state.value.accent)
    }

    @Test
    fun `restyle reads the accent again, and a failed read keeps the ring it had`() {
        val source = Source().apply { accent = "#00ff00" }
        val model = model(source)
        source.accent = "#0000ff"
        model.restyle()
        settle()
        assertEquals("#0000ff", model.state.value.accent)
        source.styleFails = true
        model.restyle()
        settle()
        assertEquals(3, source.styled.size)
        assertEquals("#0000ff", model.state.value.accent)
        source.styleFails = false
        source.accent = null
        model.restyle()
        settle()
        assertNull(model.state.value.accent)
    }

    @Test
    fun `it lists the unread notifications`() {
        val source = Source().apply { unread = listOf(chat, feeds) }
        val model = model(source)
        model.refresh()
        settle()
        assertEquals(listOf(chat, feeds), model.state.value.unread)
        assertEquals(false, model.state.value.loading)
    }

    @Test
    fun `a failed fetch is reported`() {
        val source = Source().apply { fail = true }
        val model = model(source)
        model.refresh()
        settle()
        assertNotNull(model.state.value.error)
    }

    @Test
    fun `a notification read leaves the list and the count is fetched again`() {
        val source = Source().apply { unread = listOf(chat, feeds) }
        val model = model(source)
        model.refresh()
        settle()
        model.read(chat)
        settle()
        assertEquals(listOf(feeds), model.state.value.unread)
        assertEquals(listOf("1"), source.read)
        assertEquals(1, source.recounts)
    }

    @Test
    fun `a notification already read is not read again`() {
        val source = Source()
        val model = model(source)
        model.read(chat.copy(read = 5))
        settle()
        assertEquals(emptyList<String>(), source.read)
    }

    @Test
    fun `reading them all empties the list, and a failure puts them back`() {
        val source = Source().apply { unread = listOf(chat, feeds) }
        val model = model(source)
        model.refresh()
        settle()
        model.readAll()
        settle()
        assertEquals(emptyList<MochiNotification>(), model.state.value.unread)
        assertEquals(1, source.readAll)

        model.refresh()
        settle()
        source.fail = true
        model.readAll()
        settle()
        assertEquals(listOf(chat, feeds), model.state.value.unread)
        assertEquals(listOf("Failed to mark all notifications as read"), said(model))
    }

    /** What failed, said once wherever the user is; empty when nothing waits. */
    private fun said(model: HomeMenuViewModel): List<String> {
        val messages = mutableListOf<String>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { model.failures.collect { messages += it } }
        settle()
        collector.cancel()
        return messages
    }

    /**
     * The menu closes on "mark all read", and the list read as it next opened
     * cleared the error before it was ever seen: the failure now waits for the
     * home screen, and a list read since leaves it.
     */
    @Test
    fun `a failed read of them all waits to be said, through the next list read`() {
        val source = Source().apply { unread = listOf(chat, feeds) }
        val model = model(source)
        model.refresh()
        settle()
        source.fail = true
        model.readAll()
        settle()
        source.fail = false
        model.refresh()
        settle()
        assertNull("a failed action is not the list's error", model.state.value.error)
        assertEquals(listOf("Failed to mark all notifications as read"), said(model))
        assertEquals("said once", emptyList<String>(), said(model))
    }

    @Test
    fun `a failed read is said, and the row comes back`() {
        val source = Source().apply { unread = listOf(chat, feeds) }
        val model = model(source)
        model.refresh()
        settle()
        source.fail = true
        model.read(chat)
        settle()
        source.fail = false
        model.refresh()
        settle()
        assertEquals(listOf(chat, feeds), model.state.value.unread)
        assertNull(model.state.value.error)
        assertEquals(listOf("Failed to mark notification as read"), said(model))
    }

    @Test
    fun `a picker loads the categories and the notification's topic`() {
        val source = Source().apply { topics = mapOf("1" to NotificationTopic(app = "chat", category = "a")) }
        val model = model(source)
        model.pick(chat)
        settle()
        val picker = model.state.value.picker!!
        assertEquals("1", picker.notification)
        assertEquals(listOf("a"), picker.categories?.map { it.id })
        assertEquals("a", picker.topic?.category)
    }

    @Test
    fun `a picker's late answer is dropped once another row's picker has opened`() {
        val slow = CompletableDeferred<List<NotificationCategory>>()
        val source = Source().apply { categories = slow }
        val model = model(source)
        model.pick(chat)
        settle()
        source.categories = null
        model.pick(feeds)
        settle()
        slow.complete(listOf(NotificationCategory(id = "late")))
        settle()
        val picker = model.state.value.picker!!
        assertEquals("2", picker.notification)
        assertEquals(listOf("a"), picker.categories?.map { it.id })
    }

    @Test
    fun `choosing a category moves the topic and closes the picker`() {
        val source = Source()
        val model = model(source)
        model.pick(chat)
        settle()
        model.categorise(chat, "a")
        model.categorise(feeds, null)
        settle()
        assertNull(model.state.value.picker)
        assertEquals(listOf("1" to "a", "2" to null), source.moved)
    }
}
