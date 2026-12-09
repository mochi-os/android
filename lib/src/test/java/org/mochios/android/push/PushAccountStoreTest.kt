// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The push account a registration's answer keeps, and the removals a
 * retired registration owes, change together: the one never takes the
 * other's place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushAccountStoreTest {
    private val context = RuntimeEnvironment.getApplication()

    // A registration's answer kept as the distributor retired the one before:
    // the retirement read the old id, the answer was kept, and the retirement
    // then removed the answer with the old id it moved to the removals owed,
    // so the new push account was neither held nor owed, and no sign-out
    // could remove it.
    @Test
    fun `a push account kept as the one before it is owed a removal is not lost`() {
        val reading = AtomicBoolean(false)
        val read = CountDownLatch(1)
        val kept = CountDownLatch(1)
        // Preferences that, once [reading] is set, wait at the next id read
        // for the answer to be kept, as long as the store lets it be.
        val hooked = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by real {
                    override fun getString(key: String?, defValue: String?): String? {
                        val value = real.getString(key, defValue)
                        if (reading.getAndSet(false)) {
                            read.countDown()
                            kept.await(2, TimeUnit.SECONDS)
                        }
                        return value
                    }
                }
            }
        }
        val store = PushAccountStore(hooked)
        store.store("interleaved", "old")
        reading.set(true)
        val owing = thread { store.owe("interleaved") }
        check(read.await(5, TimeUnit.SECONDS)) { "the retirement never read the id it owes" }
        val keeping = thread {
            store.store("interleaved", "new")
            kept.countDown()
        }
        owing.join(10_000)
        keeping.join(10_000)
        check(!owing.isAlive && !keeping.isAlive) { "the retirement or the answer never ended" }
        assertEquals("THE POINT: the answer kept is held", "new", store.read("interleaved"))
        assertEquals("and the one retired is owed its removal", setOf("old"), store.owed("interleaved"))
    }

    // A removal confirmed for one push account forgot the one a registration
    // had kept in its place meanwhile.
    @Test
    fun `a push account is forgotten as removed only while it is the one held`() {
        val store = PushAccountStore(context)
        store.store("A", "new")
        store.clear("A", "old")
        assertEquals("THE POINT: another held is kept", "new", store.read("A"))
        store.clear("A", "new")
        assertNull("the one removed is forgotten", store.read("A"))
    }

    @Test
    fun `the instances listed are those holding a push account`() {
        val store = PushAccountStore(context)
        store.store("A", "push-A")
        store.store("B", "push-B")
        store.owe("B")
        store.store("C", "push-C")
        store.clear("C")
        assertEquals("THE POINT: neither one owing alone nor one cleared", setOf("A"), store.instances())
    }
}
