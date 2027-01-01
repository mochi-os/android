// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.home.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.unwrap
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.SessionManager
import org.mochios.android.notifications.MochiNotification
import org.mochios.android.notifications.NotificationCategory
import org.mochios.android.notifications.NotificationTopic
import org.mochios.android.notifications.NotificationsRepository
import org.mochios.android.notifications.NotificationsUnreadStore
import org.mochios.home.api.HomeApi
import javax.inject.Inject

/** Who is signed in, as the user menu shows them. */
data class Person(val identity: String, val name: String)

/** Everything the user menu reads from and changes on the server. */
interface MenuSource {
    /** The unread count every app's bell shows. */
    val count: StateFlow<Int>

    /** How many times the count has been read: what is unread may have changed each time it moves. */
    val readings: StateFlow<Int>

    /** Start following the count, if nothing has yet. */
    fun follow()

    /** Fetch the count again, after the menu has changed it. The server's echo
     *  of the change asks for it too, so the two may make one fetch. */
    suspend fun recount()

    suspend fun person(): Person

    /**
     * Who the device holds as signed in, read without the server: the bound
     * identity and the name its account carries. Null when none is held.
     */
    suspend fun held(): Person? = null

    /** The accent colour [identity]'s avatar is ringed in, or null for none. */
    suspend fun accent(identity: String): String?

    suspend fun unread(): List<MochiNotification>
    suspend fun read(id: String)
    suspend fun readAll()
    suspend fun categories(): List<NotificationCategory>
    suspend fun topic(notification: MochiNotification): NotificationTopic?
    suspend fun categorise(notification: MochiNotification, category: String?)
}

/**
 * The menu's source on the server: the identity endpoint, the people app's
 * style and the notifications app.
 */
class ServerMenuSource @Inject constructor(
    private val notifications: NotificationsRepository,
    private val store: NotificationsUnreadStore,
    private val auth: AuthRepository,
    private val api: HomeApi,
    private val session: SessionManager,
    @param:ApplicationContext private val context: Context,
) : MenuSource {
    override val count: StateFlow<Int> = store.count

    override val readings: StateFlow<Int> = store.readings

    override fun follow() = store.ensureStarted()

    override suspend fun recount() = store.refreshLatest()

    override suspend fun person(): Person =
        auth.getIdentityInfo().identity.let { Person(it.identity, it.name) }

    override suspend fun held(): Person? {
        val identity = session.getBoundIdentity() ?: return null
        val name = withContext(Dispatchers.IO) { MochiAccount.byIdentity(context, identity)?.name }
        return Person(identity, name.orEmpty())
    }

    override suspend fun accent(identity: String): String? =
        api.style(identity).unwrap().accent?.takeIf { it.isNotBlank() }

    override suspend fun unread(): List<MochiNotification> =
        notifications.list().data.filter { it.isUnread }

    override suspend fun read(id: String) = notifications.markRead(id)

    override suspend fun readAll() = notifications.markAllRead()

    override suspend fun categories(): List<NotificationCategory> = notifications.categories()

    override suspend fun topic(notification: MochiNotification): NotificationTopic? =
        notifications.topic(notification)

    override suspend fun categorise(notification: MochiNotification, category: String?) =
        notifications.setCategory(notification, category)
}
