// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import okhttp3.Interceptor
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The answer to the first request for [path] held back while a test leaves
 * the screen that sent it, its view model waiting on the request: a broad
 * catch around the request took the cancellation for the server failing, and
 * showed an error or went on to the next request.
 */
internal class Hold(private val path: String) {
    private val taken = AtomicBoolean()
    private val gate = CountDownLatch(1)

    /** Whether the request has reached the server. */
    val reached: Boolean get() = taken.get()

    /** For a server's dispatcher, with each request's path: holds the first for [path] until [release]. */
    fun pass(path: String) {
        if (path == this.path && taken.compareAndSet(false, true)) gate.await(5, TimeUnit.SECONDS)
    }

    /** Lets the server answer. */
    fun release() = gate.countDown()

    /**
     * Leaves [model]'s screen, clearing it as leaving does, once the request
     * has reached the server, then lets the server answer: what [observe]
     * reads as the screen is left, and once the answer has had time to land.
     */
    fun <T> leave(model: ViewModel, observe: () -> T): Pair<T, T> {
        idle { reached }
        val left = observe()
        clear(model)
        idle()
        release()
        idle()
        return left to observe()
    }
}

/**
 * Each request the client sends, by path, as it leaves the client: one sent
 * by a coroutine already cancelled is counted, though it never reaches the
 * server.
 */
internal class Sent : Interceptor {
    val paths = CopyOnWriteArrayList<String>()

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        paths += chain.request().url.encodedPath.removePrefix("/")
        return chain.proceed(chain.request())
    }
}

/** Clears [model], as leaving its screen does: its scope is cancelled, with whatever it waits on. */
private fun clear(model: ViewModel) {
    val store = ViewModelStore()
    ViewModelProvider(store, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
    })[model.javaClass]
    store.clear()
}

/** Runs the main looper until [done], failing after five seconds; a while, with no [done]. */
private fun idle(done: (() -> Boolean)? = null) {
    val deadline = System.currentTimeMillis() + 5_000
    var rounds = 0
    while (if (done != null) !done() else rounds++ < 30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        check(System.currentTimeMillis() < deadline) { "timed out" }
        Thread.sleep(10)
    }
}
