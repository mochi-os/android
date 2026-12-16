// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import coil3.ImageLoader
import coil3.Uri
import coil3.annotation.ExperimentalCoilApi
import coil3.annotation.InternalCoilApi
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.memory.MemoryCache
import coil3.network.CacheNetworkResponse
import coil3.network.CacheStrategy
import coil3.network.ConcurrentRequestStrategy
import coil3.network.HttpException
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.network.okhttp.asNetworkClient
import coil3.request.ImageResult
import coil3.request.Options
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.FileSystem
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.IOException
import java.util.Collections
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The image loader's fetcher for images over [client]: held copies served and
 * asked after as [RevalidatingCacheStrategy] says, a failing server covered by
 * [StaleIfError], and loads of one copy taking turns, whichever client fetches
 * it ([Sharing]), except a load that only reads the held copy
 * ([RevalidatingCacheStrategy.Reading]), which stores nothing and need not wait
 * out a load asking the server for the same image. No load holds a copy's
 * cache entry open past its fetch ([Released]): an entry held open takes no
 * answer. Each load notes which answer for its copy it read ([Load]), so the
 * loader's memory gives no image older than its copy's latest answer
 * ([Latest]). A copy its server has refused fails every load as the refusal
 * until an image is answered for it, whether or not the refusal could be
 * stored ([Refusal]). [now] is the clock a held copy's age is read on.
 */
@OptIn(ExperimentalCoilApi::class)
fun imageFetcher(now: () -> Long = System::currentTimeMillis, client: () -> OkHttpClient): Fetcher.Factory<Uri> {
    val network = NetworkFetcher.Factory(
        networkClient = { Unheld(Storing(client().newBuilder().addInterceptor(StaleIfError()).build().asNetworkClient(), now)) },
        cacheStrategy = { RevalidatingCacheStrategy(now) },
        concurrentRequestStrategy = { Sharing },
    )
    return object : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val fetcher = network.create(data, options, imageLoader) ?: return null
            return Released(fetcher, options.diskCacheKey ?: data.toString(), imageLoader)
        }
    }
}

/**
 * [fetcher] for the copy under the disk cache [key], let go of at once when
 * found or stored, before the load's turn at the copy ends, and read by the
 * file it is held in ([Sharing]). A load that only reads the held copy
 * ([RevalidatingCacheStrategy.Reading]) finds it in the key's turn at
 * [storing], apart from any answer being stored for the entry; a load asking
 * the server names the key ([Entry]), so its answer is stored in that turn,
 * and the loader's memory, whose images of the copy the answer supersedes.
 *
 * An empty copy is no image: an answer stored over an entry removed while it
 * was asked after keeps the answer's description and loses the bytes. It is
 * removed while still empty ([discard]), and the server asked once more; a
 * load reading the held copy alone fails instead, as with no copy, and the
 * load asking the server follows. A load asking the server that fails leaves
 * the copy due to be asked after, whatever the answer that failed to be
 * stored said; one given up on says nothing of the copy. One that fails
 * while a refusal stands for the copy ([Refusal]) fails as the refusal.
 */
private class Released(
    private val fetcher: Fetcher,
    private val key: String,
    private val loader: ImageLoader,
) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        // Noted before the load's turn at the copy, so what it is given then
        // is the copy noted or one stored since, never an older one.
        currentCoroutineContext()[Load]?.read(key)
        if (currentCoroutineContext()[RevalidatingCacheStrategy.Reading] != null) {
            return storing.take(key) {
                try {
                    fetcher.fetch()
                } catch (e: Empty) {
                    discard()
                    throw e
                }
            }
        }
        try {
            val entry = Entry(key, loader.memoryCache as? Latest, loader.diskCache, RevalidatingCacheStrategy.generation)
            return withContext(entry) { asked() ?: asked() } ?: throw IOException("The answer stored is empty")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RevalidatingCacheStrategy.lapse(key)
            // A connection dropped, an empty answer, or a failing server with
            // no copy held for its stand-in to cover, says nothing of an
            // image refused since the view drew it. Failed as itself, the
            // load would leave the copy refused drawn ([HeldImage]).
            if (!RevalidatingCacheStrategy.refusal(e)) RevalidatingCacheStrategy.standing(key)?.let { refusal -> throw refusal.failure() }
            throw e
        }
    }

    /**
     * What a fetch asking the server finds, let go of; null for an empty copy.
     * The fetch's turn at the copy ([Sharing]) has ended by then, so the copy
     * is removed in its turn at [storing]. A load begun before the account
     * changed is given its answer as it came, nothing of it stored
     * ([Unwritten]).
     */
    private suspend fun asked(): FetchResult? {
        try {
            return fetcher.fetch()
        } catch (_: Empty) {
            storing.take(key) { discard() }
            return null
        } catch (unwritten: Unwritten) {
            val source = ImageSource(unwritten.bytes, loader.diskCache?.fileSystem ?: FileSystem.SYSTEM)
            return SourceFetchResult(source, unwritten.type?.substringBefore(';')?.trim(), DataSource.NETWORK)
        }
    }

    /**
     * Removes the copy under [key] if it is still empty, in the key's turn at
     * [storing], which the caller holds. Another load may have stored an
     * answer since this one found the copy empty, which is kept; none can be
     * stored as the copy goes, and be taken with it.
     */
    private fun discard() {
        val cache = loader.diskCache ?: return
        val empty = cache.openSnapshot(key)?.use { snapshot -> cache.fileSystem.metadataOrNull(snapshot.data)?.size == 0L } ?: return
        if (empty) cache.remove(key)
    }
}

/**
 * Loads of one copy, by disk cache key, one at a time across the image
 * loader's fetchers, which share its disk cache: loads asking together each
 * held the copy open, so none could store its answer. Each takes its turn in
 * full, letting go of the copy it found or stored before the next begins
 * ([release]), so one that follows an answer finds that answer stored, and
 * can store its own: let go of once the turn had passed, the copy held the
 * entry open as the next load's answer came, which the entry then could not
 * take. A copy the server has just answered for, or refused, is not asked
 * after again by the loads waiting on it ([RevalidatingCacheStrategy.MOMENT]).
 * A load that only reads the held copy ([RevalidatingCacheStrategy.Reading])
 * runs at once, in its turn at [storing] ([Released]).
 */
@OptIn(ExperimentalCoilApi::class)
private object Sharing : ConcurrentRequestStrategy {
    private val turns = Turns()

    override suspend fun apply(key: String, block: suspend () -> FetchResult): FetchResult {
        if (currentCoroutineContext()[RevalidatingCacheStrategy.Reading] != null) return release(key, block())
        return turns.take(key) {
            // A refusal that could not be stored, as none can while another
            // load holds the copy open, takes the copy from disk: the loads
            // waiting on it, finding no copy, would each ask again, and a
            // failure of their server leave the copy refused drawn. Each
            // takes the refusal instead, stored or not.
            RevalidatingCacheStrategy.standing(key)?.takeIf { refusal -> refusal.recent() }?.let { refusal -> throw refusal.failure() }
            release(key, block())
        }
    }

    /**
     * [result], its copy under the disk cache [key] let go of and read by the
     * file it is held in; [Empty] for an empty copy. Held open until decoded,
     * as the loader holds it, the entry could take no answer another load
     * stored meanwhile. A file an answer replaces is replaced whole, so the
     * decoder reads the copy or the answer; one gone before it is read fails
     * the load. An answer read into memory with no bytes, as the loader
     * asking again after one it made nothing of takes one, fails the load
     * here, as any failure of its fetch does, rather than as no image to
     * decode: a refusal standing for the copy is what fails it then
     * ([Released]).
     */
    private fun release(key: String, result: FetchResult): FetchResult {
        if (result !is SourceFetchResult) return result
        val source = result.source
        val file = source.fileOrNull()
        if (file == null) {
            if (source.source().exhausted()) throw IOException("The answer is empty")
            return result
        }
        // Let go of whatever happens: an entry held open takes no answer for
        // as long as the app runs.
        val empty = try {
            source.fileSystem.metadata(file).size == 0L
        } finally {
            source.close()
        }
        if (empty) throw Empty()
        return SourceFetchResult(ImageSource(file, source.fileSystem, key, null, source.metadata), result.mimeType, result.dataSource)
    }
}

/**
 * A copy found empty, let go of ([Sharing]): no image, to be removed while
 * still empty and the server asked once more ([Released]).
 */
private class Empty : IOException("The copy held is empty")

/**
 * The image, [bytes] typed [type], answered to a load begun before the
 * account changed ([Entry.generation]), of which nothing is stored ([Storing]):
 * the cache it would go to is the next account's. Thrown, so the loader lets
 * go of the copy it read as it would on any failure, and handed to the load
 * as its image ([Released]).
 */
private class Unwritten(val bytes: Buffer, val type: String?) : IOException("Not stored, the account having changed")

/**
 * Turns, by disk cache key, at a copy's cache entry: storing an answer
 * ([Storing]), reading the held copy before the server is asked, or removing
 * an empty copy ([Released]). The entry takes no answer while a load reading
 * it holds it open, and an answer stored as it is removed goes with it. An
 * own copy, filed under the account that fetched it, and its address loaded
 * anonymously are two entries, which do not wait on each other.
 */
internal val storing = Turns()

/**
 * The copy a load asking the server is for, [name]d by its disk cache key,
 * which [Storing], seeing only the request, takes its turn by: the request
 * names the address, under which an own copy is not filed. [memory] is the
 * loader's, whose images of the copy an answer supersedes ([Latest]); null
 * for a loader whose memory keeps no track of them. [disk] is the loader's,
 * which holds the copy. [generation] is the account in turn as the load
 * began ([RevalidatingCacheStrategy.generation]).
 */
private class Entry(
    val name: String,
    val memory: Latest?,
    val disk: DiskCache?,
    val generation: Long,
) : AbstractCoroutineContextElement(Entry) {
    /**
     * Whether the load's next request is the loader asking again for the
     * whole image, as it does after a 304 it could not store ([Storing]).
     */
    @Volatile
    var again = false

    companion object Key : CoroutineContext.Key<Entry>
}

/**
 * The lifetime one answer gives its copy, as the strategy reads it in
 * writing the answer ([RevalidatingCacheStrategy.defer]), kept by [Storing]
 * once it has seen the answer stored, and otherwise not at all.
 */
private class Lifetime : AbstractCoroutineContextElement(Lifetime) {
    private var schedule: (() -> Unit)? = null

    /** Notes [schedule] as what keeping the lifetime does. */
    fun note(schedule: () -> Unit) {
        this.schedule = schedule
    }

    /** Keeps the lifetime noted, if any. */
    fun keep() {
        schedule?.invoke()
    }

    companion object Key : CoroutineContext.Key<Lifetime>
}

/**
 * Which answer for its copy a load read ([Version]). The image loader writes
 * each image it decodes to memory as the decode ends, over whatever was
 * written there meanwhile, and decodes of one copy end in any order: an image
 * read before its server last answered for the copy would replace the
 * answer's there, and be drawn by every view until evicted or the copy next
 * fell due, whether the late decode was another load's answer or a held copy
 * whose view was gone before it could be told. [Latest] refuses it by this,
 * which [Versioning] gives each load, and which is the running load's on
 * whatever thread its coroutine runs on: the memory write is handed nothing
 * else of the load.
 *
 * A load notes the copy it reads as it begins ([Released]), before its turn
 * at the copy, and an image answered is numbered only once its bytes are
 * stored ([Storing]), above every answer before it, whichever load stored
 * that: the bytes a load reads are those of the answer it noted or of a later
 * one, never of an earlier one. An answer stored as it waits counts as newer
 * than what it read, and its image is refused though it may be the answer's:
 * the next view reads the answer from disk. A refusal, saying the image is
 * gone or no longer the user's to see, is numbered as it comes, stored or
 * not, so no image read before it is kept. Any other answer that stores no
 * image supersedes nothing: one saying the copy stands (a 304), one whose
 * bytes break off or never come, and a web page, such as the sign-in page a
 * network's portal answers every address with.
 */
internal class Load : AbstractCoroutineContextElement(Load), ThreadContextElement<Load?> {
    /**
     * The account in turn as the load began
     * ([RevalidatingCacheStrategy.generation]): an image it decodes once the
     * account has changed is the account before's, and memory, emptied by the
     * change, takes none of it ([Latest]).
     */
    val generation = RevalidatingCacheStrategy.generation

    /**
     * The answer for its copy the load read; null until it notes one, as a
     * load of an image no answer is stored for (a clip's frame) never does.
     */
    @Volatile
    var version: Version? = null
        private set

    override fun updateThreadContext(context: CoroutineContext): Load? = thread.get().also { thread.set(this) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Load?) = thread.set(oldState)

    /** Notes that the load reads the copy under [key], as it now stands. */
    fun read(key: String) {
        version = Version(key, synchronized(versions) { versions[key] ?: 0L })
    }

    /** Notes that the load stored the answer numbered [number] for the copy under [key]. */
    fun stored(key: String, number: Long) {
        version = Version(key, number)
    }

    companion object Key : CoroutineContext.Key<Load> {
        private val thread = ThreadLocal<Load?>()

        /** The load whose coroutine is running on this thread, if any. */
        fun current(): Load? = thread.get()
    }
}

/**
 * The answer numbered [number] for the copy under the disk cache key [copy];
 * 0 for the copy as it stood before any answer noted for it.
 */
internal class Version(val copy: String, val number: Long) {
    /**
     * Whether an answer for the copy has been stored since. A copy whose
     * answers have been let go of ([versions]) reads as answered by none:
     * taken for superseded, every image of it would be refused and passed
     * over in memory until its server next answered.
     */
    fun superseded(): Boolean = synchronized(versions) { versions[copy] ?: 0L } > number
}

/**
 * The number of the latest answer stored for each copy, by disk cache key
 * ([Load]): the [RevalidatingCacheStrategy.KEPT] used most lately, as with
 * when copies fall due. Numbers grow across all copies, so an answer stored
 * for a copy let go of is still numbered above any read of it before.
 */
private val versions: MutableMap<String, Long> = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > RevalidatingCacheStrategy.KEPT
}

/** How many answers have been stored, under the lock of [versions]. */
private var answers = 0L

/** Notes an answer stored for the copy under [key], and returns its number, above every answer's before it. */
internal fun answered(key: String): Long = synchronized(versions) { (++answers).also { number -> versions[key] = number } }

/** Gives each load of the image loader its [Load], under which the loader writes its image to memory ([Latest]). */
object Versioning : coil3.intercept.Interceptor {
    override suspend fun intercept(chain: coil3.intercept.Interceptor.Chain): ImageResult = withContext(Load()) { chain.proceed() }
}

/**
 * The image loader's memory, [cache], which gives no image older than its
 * copy's latest answer ([Load]). Each image written is marked with the answer
 * it was read from ([VERSION]) and noted under its copy ([copies]). An answer
 * that supersedes a copy, a new image stored for it or a refusal, lets go of
 * every image of the copy as it is numbered ([supersede]): at every size
 * memory keeps it at, and from the references [cache] keeps to images a
 * screen still draws, into which an image replaced moves, as well. The view
 * then reads the answer from disk, or the refusal: the answer's own load
 * writes it to memory only once decoded, if ever, and a view opened
 * meanwhile, or after that load was given up on, would draw the older image,
 * its copy no longer due to be asked after. Let go of only as each was looked
 * up, an image kept at a size no view asked for again stayed, and once its
 * copy's answers were let go of ([versions]), its mark read as current.
 *
 * An image decoded from a copy answered for since it was read is refused, so
 * what memory holds, the answer's image, none, or the refusal, stands. One
 * found superseded is passed over and let go of: an answer reaching another
 * loader's memory, or none, numbers the copy without letting go of this
 * memory's images of it. An image written outside a load, or by a load that
 * read no copy an answer is stored for, is not marked and always found: no
 * answer can supersede it, and passed over it would never be drawn from
 * memory. Each load needs its [Load] from [Versioning], and each answer comes
 * through the loader's fetcher ([imageFetcher]). An image decoded by a load
 * begun before the account changed is refused ([Load.generation]): memory is
 * emptied by the change, and an image written after it would be the account
 * before's.
 */
class Latest(private val cache: MemoryCache) : MemoryCache by cache {
    /**
     * The memory keys each copy's images were written under, by its disk
     * cache key: the [RevalidatingCacheStrategy.KEPT] copies written most
     * lately, as with their answers, and of each the [VARIANTS] keys written
     * most lately. The images under a key let go of here are let go of from
     * [cache] too, so an answer reaches every marked image [cache] holds.
     */
    private val copies = object : LinkedHashMap<String, LinkedHashSet<MemoryCache.Key>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LinkedHashSet<MemoryCache.Key>>): Boolean {
            if (size <= RevalidatingCacheStrategy.KEPT) return false
            for (key in eldest.value) cache.remove(key)
            return true
        }
    }

    // Reads, writes and answers take turns, so the image let go of is the one
    // found superseded, never one written in its place meanwhile, and no
    // image is written for a copy between its answer being numbered and its
    // images let go of.
    override fun get(key: MemoryCache.Key): MemoryCache.Value? {
        synchronized(this) {
            val value = cache[key] ?: return null
            if ((value.extras[VERSION] as? Version)?.superseded() != true) return value
            cache.remove(key)
            return null
        }
    }

    override fun set(key: MemoryCache.Key, value: MemoryCache.Value) {
        val load = Load.current()
        val version = load?.version
        synchronized(this) {
            when {
                // Refused in the turn [clear] takes, which the account's
                // change takes after moving on ([RevalidatingCacheStrategy.reset]):
                // written before it, the image goes with what is cleared.
                load != null && RevalidatingCacheStrategy.moved(load.generation) -> Unit
                version == null -> cache[key] = value
                !version.superseded() -> {
                    note(version.copy, key)
                    cache[key] = value.copy(extras = value.extras + (VERSION to version))
                }
            }
        }
    }

    override fun clear() {
        synchronized(this) {
            copies.clear()
            cache.clear()
        }
    }

    /**
     * Numbers an answer superseding the copy under the disk cache key [copy]
     * ([answered]), and lets go of every image of the copy, in one turn.
     */
    internal fun supersede(copy: String): Long = synchronized(this) {
        answered(copy).also { copies.remove(copy)?.forEach { key -> cache.remove(key) } }
    }

    /** Notes [key] as written for the copy under [copy], in the caller's turn. */
    private fun note(copy: String, key: MemoryCache.Key) {
        val keys = copies.getOrPut(copy) { LinkedHashSet() }
        keys.remove(key)
        keys.add(key)
        if (keys.size <= VARIANTS) return
        val eldest = keys.first()
        keys.remove(eldest)
        cache.remove(eldest)
    }
}

/**
 * How many memory keys of one copy [Latest] keeps track of, at different
 * sizes or transformed differently: past them, the image under the key
 * written least lately is let go of.
 */
internal const val VARIANTS = 16

/** The extra marking an image in memory with the answer for its copy it was read from ([Version]). */
internal const val VERSION = "mochi#version"

/**
 * One holder at a time for each key, the others waiting in the order they
 * came. A key is let go of once none holds or waits for it.
 */
internal class Turns {
    private class Turn {
        val mutex = Mutex()
        var users = 0
    }

    private val turns = HashMap<String, Turn>()

    suspend fun <T> take(key: String, block: suspend () -> T): T {
        val turn = synchronized(turns) { turns.getOrPut(key) { Turn() }.also { turn -> turn.users++ } }
        try {
            return turn.mutex.withLock { block() }
        } finally {
            synchronized(turns) {
                turn.users--
                if (turn.users == 0) turns.remove(key)
            }
        }
    }
}

/**
 * How the image loader treats what it holds on disk. Coil's default serves a
 * held image without asking the server again, so an avatar behind an
 * unchanging address (`/people/<id>/-/avatar`) stayed as it was until evicted,
 * however often its owner changed it.
 *
 * This honours the server's `max-age`: within it the held copy is served; past
 * it, or under `no-cache`, the server is asked again, with the copy's
 * validators where it has them, and a 304 keeps the held bytes. An answer that
 * names no lifetime is served from the cache as before - attachment and
 * variant addresses never change their bytes.
 *
 * A load running in a [Reading] asks for the held copy alone, to draw it at
 * once whatever its age ([HeldImage]); one past its lifetime is noted on the
 * [Reading], so the load that asks the server follows it. When each copy read
 * or answered for falls due to be asked after is kept for the loads that draw
 * it from memory ([overdue]), an answer's only once it is stored ([Lifetime]).
 */
@OptIn(ExperimentalCoilApi::class)
class RevalidatingCacheStrategy(
    private val now: () -> Long = System::currentTimeMillis,
) : CacheStrategy {

    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult {
        val key = options.diskCacheKey ?: networkRequest.url
        val control = control(cacheResponse.headers)
        val lifetime = control.lifetime
        // A copy its server has since refused, or an answer that was no image
        // (see write), is never current; nor is a web page, such as the
        // sign-in page a network's portal answers every address with. A
        // refusal stands for the copy whether or not it was stored over it
        // ([Refusal]): one held as an image is refused all the same.
        val standing = standing(key)
        val refused = cacheResponse.code !in 200..299 || page(cacheResponse.headers["Content-Type"]) || standing != null
        // A copy the server answered for a moment ago stands, whatever its
        // lifetime, for the loads that waited on that answer ([Sharing]).
        val answered = now() - cacheResponse.responseMillis
        val fresh = when {
            refused -> false
            answered in 0L until MOMENT -> true
            control.revalidate -> false
            lifetime == null -> true
            else -> answered < lifetime * 1000
        }
        // Offline, or to draw it before the server is asked, the loader asks
        // for the held copy alone; there is no server to ask again. A refused
        // copy, served, fails the load, or is a 304 the server sent unasked,
        // whose bytes are no answer: either way it is noted stale, and its
        // refusal has already made it due (see write). A copy served offline
        // keeps its lifetime from now, as one a failing server's stand-in
        // keeps. A copy a refusal stands for fails as the refusal, whatever
        // is held.
        if (control(networkRequest.headers).cached) {
            val reading = currentCoroutineContext()[Reading]
            if (reading != null && !fresh) reading.stale = true
            when {
                refused -> Unit
                reading == null -> schedule(key, control, now())
                else -> schedule(key, control, cacheResponse.responseMillis)
            }
            return CacheStrategy.ReadResult(if (standing != null) cacheResponse.copy(code = standing.code) else cacheResponse)
        }
        if (fresh) {
            schedule(key, control, cacheResponse.responseMillis)
            return CacheStrategy.ReadResult(cacheResponse)
        }
        // A refusal the server gave a moment ago stands too, for the loads
        // that waited on it, each failing as the refusal: asking again, one
        // whose server then failed would be taken for a failure that says
        // nothing of the image, and draw the copy refused ([HeldImage]).
        if (cacheResponse.code in REFUSALS && answered in 0L until MOMENT) return CacheStrategy.ReadResult(cacheResponse)
        // A refused copy is asked after afresh and unmarked: a failing
        // server's stand-in 304 ([StaleIfError]) must not make it current
        // again.
        if (refused) return CacheStrategy.ReadResult(networkRequest)
        val headers = networkRequest.headers.newBuilder().set(REVALIDATION, "1")
        cacheResponse.headers["ETag"]?.let { headers.set("If-None-Match", it) }
        cacheResponse.headers["Last-Modified"]?.let { headers.set("If-Modified-Since", it) }
        return CacheStrategy.ReadResult(networkRequest.copy(headers = headers.build()))
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult {
        val key = options.diskCacheKey ?: networkRequest.url
        // The refusal the copy stands as, if any: noted for it, whether or
        // not it could be stored over it ([Refusal]), or stored over it.
        val refusal = standing(key)?.code ?: cacheResponse?.code?.takeIf { code -> code in REFUSALS }
        if (networkResponse.code == NOT_MODIFIED) {
            // A 304 says the copy the request named stands. One to a request
            // that named none, for an entry whose description could not be
            // read or for none at all, is no answer: stored, the old bytes
            // would be drawn as one. The load fails, before anything is
            // written, so the entry is let go of as it was.
            if (cacheResponse == null) throw HttpException(NetworkResponse(code = NOT_MODIFIED))
            // A refused copy is asked after without its validators, so a 304
            // says nothing of it either. The load fails as the refusal it
            // still is, or, for a web page, as the stray 304 it is.
            if (refusal != null) throw HttpException(NetworkResponse(code = refusal))
            if (cacheResponse.code !in 200..299) throw HttpException(NetworkResponse(code = cacheResponse.code))
            if (page(cacheResponse.headers["Content-Type"])) throw HttpException(NetworkResponse(code = NOT_MODIFIED))
            // The held bytes stand: the held response is written back with
            // the new answer's headers over its own and the time the answer
            // came, from which the next lifetime is counted. It carries no
            // body, so the bytes held stay as they are.
            val headers = cacheResponse.headers.newBuilder()
            for ((name, values) in networkResponse.headers.asMap()) headers.set(name, values)
            val merged = headers.build()
            defer(key, control(merged), networkResponse.responseMillis)
            return CacheStrategy.WriteResult(
                cacheResponse.copy(
                    requestMillis = networkResponse.requestMillis,
                    responseMillis = networkResponse.responseMillis,
                    headers = merged,
                )
            )
        }
        // The loader writes an answer to the cache before it looks at its
        // status: kept, a refusal or a failure would stand in for the image
        // until it was evicted. The held copy is written back, still stale, so
        // the next load asks again; refusing the write instead would leave the
        // loader's open hold on the entry in place, and no later answer could
        // be stored over it. A refusal saying the image is gone or no longer
        // the user's to see marks it refused: it is not drawn before the
        // server is asked, nor offline. An entry whose description could not
        // be read, or no entry, takes the answer's status alone, which reads
        // as refused: written nothing, the loader would keep its hold on the
        // entry for as long as the app runs, and no later answer could be
        // stored over it. Either way the load fails, which leaves the copy due
        // for every view ([Released]). A refusal is held as of when it came,
        // so the loads that waited on it take it (see read). Any other failure
        // says nothing of a copy that stands as a refusal, stored over it or
        // not: the load fails as the refusal it still is, before anything is
        // written, so the entry is let go of as it was. Failed with the
        // failure's status, it would draw the copy refused, as after a failure
        // that leaves the image standing ([HeldImage]).
        if (networkResponse.code !in 200..299) {
            if (cacheResponse == null) return CacheStrategy.WriteResult(networkResponse.copy(body = null))
            if (networkResponse.code in REFUSALS) {
                return CacheStrategy.WriteResult(
                    cacheResponse.copy(
                        code = networkResponse.code,
                        requestMillis = networkResponse.requestMillis,
                        responseMillis = networkResponse.responseMillis,
                    )
                )
            }
            if (refusal != null) throw HttpException(NetworkResponse(code = refusal))
            return CacheStrategy.WriteResult(cacheResponse)
        }
        // A web page, such as the sign-in page a network's portal answers
        // every address with, says nothing of when the image falls due, and
        // names no lifetime: scheduled from it, the copy would no longer be
        // due, and a view drawing the image from memory would never ask
        // again. The copy is left due instead, as a page stored is never
        // current (see read). Nor does a page say anything of a copy that
        // stands as a refusal: stored over it, it would fail to decode, a
        // failure that leaves the copy refused drawn. The load fails as the
        // refusal instead, before anything is written.
        if (page(networkResponse.headers["Content-Type"])) {
            if (refusal != null) throw HttpException(NetworkResponse(code = refusal))
            lapse(key)
        } else {
            defer(key, control(networkResponse.headers), networkResponse.responseMillis)
        }
        return CacheStrategy.WriteResult(networkResponse)
    }

    /**
     * [schedule]s the copy under [key] as an answer [from] then, described
     * by [control], would have it, once the answer is stored ([Lifetime]):
     * the loader writes an answer to the cache only after this has said what
     * to write, and an answer it could not store, which it decodes from the
     * bytes as they came, leaves the copy held as it was. Scheduled from the
     * answer, those held bytes would be taken for current, and a view drawing
     * them from memory would not ask again. A fetch that does not say whether
     * its answers are stored has the copy scheduled at once.
     */
    private suspend fun defer(key: String, control: Control, from: Long) {
        val lifetime = currentCoroutineContext()[Lifetime] ?: return schedule(key, control, from)
        lifetime.note { schedule(key, control, from) }
    }

    /**
     * Notes when the copy under [key], described by [control] and counted
     * [from] the time it was answered, falls due to be asked after: at once
     * under `no-cache`, never with no lifetime.
     */
    private fun schedule(key: String, control: Control, from: Long) {
        val lifetime = control.lifetime
        when {
            control.revalidate -> due[key] = Due(Long.MIN_VALUE, now)
            lifetime == null -> due.remove(key)
            else -> due[key] = Due(from + lifetime * 1000, now)
        }
    }

    /**
     * Marks the fetch of a load that asks for the held copy alone, to draw it
     * before the server is asked, and notes what it found of the copy.
     */
    class Reading : AbstractCoroutineContextElement(Reading) {
        /** Whether the copy had outlived its lifetime. */
        @Volatile
        var stale = false
            internal set

        companion object Key : CoroutineContext.Key<Reading>
    }

    companion object {
        /** How long, in ms, a copy just answered for, or refused, stands whatever its lifetime. */
        internal const val MOMENT = 1_000L

        /** How many copies' due times are kept. */
        internal const val KEPT = 8192

        /**
         * When each copy, by disk cache key, falls due to be asked after: the
         * [KEPT] used most lately, so the map does not grow with every image
         * the app shows. A copy let go of is one no view has drawn for long;
         * read from disk again, its age is read afresh.
         */
        private val due: MutableMap<String, Due> = Collections.synchronizedMap(
            object : LinkedHashMap<String, Due>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Due>): Boolean = size > KEPT
            }
        )

        /**
         * Whether the copy held under the disk cache [key] has outlived its
         * lifetime or been refused, and its server has not answered for it
         * since.
         */
        fun overdue(key: String?): Boolean = key != null && due[key]?.passed() == true

        /** Marks the copy under the disk cache [key] due: a load asking the server for it failed. */
        internal fun lapse(key: String) {
            due[key] = Due(Long.MIN_VALUE, System::currentTimeMillis)
        }

        /** Whether [error] is a server saying the image is gone or no longer the user's to see. */
        fun refusal(error: Throwable?): Boolean = (error as? HttpException)?.response?.code in REFUSALS

        /**
         * The refusal standing for each copy, by disk cache key, until an
         * image is answered for it ([Refusal]): the [KEPT] used most lately,
         * as with [due]. A copy let go of is one no view has asked after for
         * long; its refusal, if stored, is read from disk again.
         */
        private val refusals: MutableMap<String, Refusal> = Collections.synchronizedMap(
            object : LinkedHashMap<String, Refusal>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Refusal>): Boolean = size > KEPT
            }
        )

        /**
         * Which account in turn the refusals are noted for, counting each
         * change ([reset]); changed under the lock of [refusals]. A load notes
         * the one it began under ([Entry]), and notes nothing of its answer
         * once the account has changed ([refuse], [admit]).
         */
        @Volatile
        internal var generation = 0L
            private set

        /**
         * Whether the account has changed since a load began under
         * [generation]: such a load stores nothing of what it fetched, and
         * takes back what it wrote as the change came. Every kind the app
         * caches asks this ([Storing], [VideoFrameFetcher]).
         */
        internal fun moved(generation: Long): Boolean = generation != this.generation

        /** The refusal standing for the copy under the disk cache [key], if any. */
        internal fun standing(key: String): Refusal? = refusals[key]

        /**
         * Notes [refusal] as standing for the copy under the disk cache [key],
         * in place of any before it, if the load it answered began under the
         * account now in turn ([generation]).
         */
        internal fun refuse(key: String, refusal: Refusal, generation: Long) {
            synchronized(refusals) { if (generation == this.generation) refusals[key] = refusal }
        }

        /**
         * Notes that an image was answered for the copy under the disk cache
         * [key], if the load it answered began under the account now in turn
         * ([generation]): no refusal stands for it.
         */
        internal fun admit(key: String, generation: Long) {
            synchronized(refusals) { if (generation == this.generation) refusals.remove(key) }
        }

        /**
         * Forgets what is noted of every copy, as the image loader's caches
         * are emptied when the account changes. A refusal was given to the
         * account before, and would fail the next account's loads of an image
         * its server may let it see, without the server being asked a moment
         * after it came. A load begun before the change and answered after it
         * stores and notes nothing of its answer ([generation]), so the
         * caches are emptied after this, not before: one answered as they
         * are emptied stores nothing in them. When each copy falls
         * due, and the answers noted for each ([versions]), are of copies and
         * images no longer held. Answers stored from now are still numbered
         * above every one before, so an image a load read before the change
         * reads as older than any of them.
         */
        internal fun reset() {
            synchronized(refusals) {
                generation++
                refusals.clear()
            }
            due.clear()
            synchronized(versions) { versions.clear() }
        }
    }
}

/** A time [at] which a copy falls due, on the clock [now] it is read on. */
private class Due(private val at: Long, private val now: () -> Long) {
    fun passed(): Boolean = now() >= at
}

/**
 * A refusal, [code], that a copy's server gave [at] a time on the clock
 * [now]. It stands for the copy until an image is answered for it, and every
 * load of the copy fails as it meanwhile, whatever else the load meets
 * ([RevalidatingCacheStrategy.standing]). A dropped connection, a failing
 * server or a web page says nothing of the image, and taken for a failure
 * that leaves the image standing, would draw the copy refused ([HeldImage]).
 * It is noted whether or not it could be stored over the copy, as none can
 * while another load holds the copy open, when the copy is taken from disk
 * instead ([Storing]).
 */
internal class Refusal(val code: Int, private val at: Long, private val now: () -> Long) {
    /**
     * Whether it came a moment ago ([RevalidatingCacheStrategy.MOMENT]), so
     * the loads that waited on it take it rather than asking again ([Sharing]).
     */
    fun recent(): Boolean = now() - at in 0L until RevalidatingCacheStrategy.MOMENT

    /** What a load of the copy fails with while the refusal stands. */
    fun failure(): HttpException = HttpException(NetworkResponse(code = code))
}

private const val NOT_MODIFIED = 304

/** Answers saying the image is gone or no longer the user's to see. */
private val REFUSALS = setOf(403, 404, 410)

/** The header on a request asking a server after a copy held ([StaleIfError]). */
internal const val REVALIDATION = "Mochi-Revalidation"

/** A `Cache-Control`, as far as it bears on serving a held copy. */
private class Control(val lifetime: Long?, val revalidate: Boolean, val cached: Boolean)

private fun control(headers: NetworkHeaders): Control {
    var lifetime: Long? = null
    var revalidate = false
    var cached = false
    for (value in headers.getAll("Cache-Control")) {
        for (directive in value.split(',')) {
            val part = directive.trim().lowercase()
            when {
                part == "no-cache" -> revalidate = true
                part == "only-if-cached" -> cached = true
                part.startsWith("max-age=") -> lifetime = part.removePrefix("max-age=").trim('"').toLongOrNull()
            }
        }
    }
    return Control(lifetime, revalidate, cached)
}

/**
 * [network], except for a request for the held copy alone (`only-if-cached`),
 * which comes here only when no copy that can be read is held. It fails at
 * once, as the client, which keeps no cache of its own, would answer it, but
 * without waiting behind other requests for a connection to the server. A
 * failure, unlike an answer, also makes the loader let go of an entry whose
 * description it could not read: an answer it may not store would leave the
 * entry open, and no later answer could be stored over it.
 */
private class Unheld(private val network: NetworkClient) : NetworkClient {
    override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
        if (control(request.headers).cached) throw HttpException(NetworkResponse(code = UNSATISFIABLE))
        return network.executeRequest(request, block)
    }

    private companion object {
        const val UNSATISFIABLE = 504
    }
}

/**
 * [network], with each answer stored in its copy's turn ([storing]), by the
 * disk cache key its load names ([Entry]), apart from loads reading the held
 * copy before the server is asked: one of those holding the copy's entry open
 * as the answer came would have the entry refuse it. The turn is taken once
 * the answer has come, and an answer asking after a held copy has come whole
 * ([StaleIfError]), so a load reading the held copy never waits on the
 * server, only on the answer being stored. A request no load names a key for
 * is stored in its address's turn, the key a copy is filed under by default.
 * An image answered is noted in that turn once its bytes are stored, as newer
 * than every copy read before it ([Load]), and every image of the copy the
 * loader's memory holds let go of ([Latest]); so is a refusal, whether or not
 * the loader stores it, and one it could not store takes the copy from disk.
 * Any other answer that stores no image is not: one whose bytes break off, of
 * which the loader stores nothing, one with no bytes, one the loader could not
 * store, or a web page. The lifetime an answer gives its copy is kept in that
 * turn too, once the answer is stored ([Lifetime]). A refusal is noted as
 * standing for the copy, as of when it came on the clock [now], stored or
 * not; an image the loader is answered with, stored or read into memory,
 * ends it ([Refusal]). A load begun before the account changed
 * ([RevalidatingCacheStrategy.generation]) stores nothing, removes nothing
 * and notes nothing: it is given what it was answered ([unwritten]). One
 * whose answer the change overtook as it was written has what it wrote
 * removed, and is given it as it came ([withdrawn]); memory takes neither's
 * image ([Latest]).
 *
 * A 304 to an asking after the held copy that the loader could not store,
 * for want of the copy's entry, leaves it nothing to draw: it asks again for
 * the whole image at once, without the copy's validators, and would draw
 * whatever it is answered, whatever its status ([again]).
 */
private class Storing(private val network: NetworkClient, private val now: () -> Long) : NetworkClient {
    override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
        val context = currentCoroutineContext()
        val entry = context[Entry]
        if (entry != null && entry.again) {
            entry.again = false
            return again(request, entry, block)
        }
        val key = entry?.name ?: request.url
        val generation = entry?.generation ?: RevalidatingCacheStrategy.generation
        return network.executeRequest(request) { response ->
            if (RevalidatingCacheStrategy.moved(generation)) throw unwritten(response, entry)
            storing.take(key) {
                val lifetime = Lifetime()
                // Whether the account changed as the answer was written.
                var moved = false
                val result = try {
                    withContext(lifetime) { block(response) }
                } finally {
                    // The loader fails a refusal once it is written, if the
                    // entry takes it: either way, nothing read of the copy
                    // before it stands. One the entry did not take, as it
                    // takes none while another load holds the copy open,
                    // left the copy a 200, to be drawn once more by the next
                    // held load before its server is asked: it goes from
                    // disk, as on the asking again ([again]). Whatever the
                    // disk meets, as a cache closed meanwhile throws, the
                    // copy's images still go from memory, and the refusal is
                    // what fails the load: a copy that cannot be read is
                    // taken as not held as the refusal, and removed.
                    if (response.code in REFUSALS) {
                        if (entry != null && !runCatching { refused(entry) }.getOrDefault(false)) {
                            runCatching { entry.disk?.remove(key) }
                        }
                        supersede(entry, key)
                        RevalidatingCacheStrategy.refuse(key, Refusal(response.code, response.responseMillis, now), generation)
                    }
                    // The account changed after the answer came and before it
                    // was written, its caches perhaps emptied meanwhile: what
                    // was written went to the cache the next account's loads
                    // use, and goes as the change would have taken it. Loads
                    // of one copy that ask its server take turns ([Sharing]),
                    // so what is removed is this load's. One written before
                    // the caches were emptied went with them, and one being
                    // written as they were is not kept by the disk.
                    moved = RevalidatingCacheStrategy.moved(generation)
                    if (moved) runCatching { entry?.disk?.remove(key) }
                }
                // The load is given what it was answered, read whole before
                // the copy's files go ([Unwritten]).
                if (moved && written(result)) throw withdrawn(result as SourceFetchResult)
                // The loader asking again after an answer it made nothing of
                // takes what it is answered as the image, whatever its status:
                // a failure, a refusal among them, fails the load as the
                // loader fails any other.
                if (result != null && response.code !in 200..299 && response.code != NOT_MODIFIED) throw HttpException(response)
                // Whether the server served an image, rather than saying the
                // copy stands or answering with a web page.
                val served = response.code in 200..299 && !page(response.headers["Content-Type"])
                if (written(result)) {
                    lifetime.keep()
                    // Numbered whether or not the load storing it notes it: a
                    // load that read the copy before it is superseded either way.
                    if (served) {
                        val version = supersede(entry, key)
                        context[Load]?.stored(key, version)
                    }
                }
                // An image whose bytes came, stored or read into memory, ends
                // any refusal of the copy; an answer with no bytes, which is
                // no image, does not.
                if (served && delivered(result)) RevalidatingCacheStrategy.admit(key, generation)
                // A 304 the loader made nothing of went unstored: it asks again.
                if (result == null && response.code == NOT_MODIFIED && request.headers[REVALIDATION] != null) entry?.again = true
                result
            }
        }
    }

    /**
     * The loader asking again for the whole image after a 304 it could not
     * store: the server has said the copy held stands. An answer that is no
     * image, as [StaleIfError] takes one, or none at all, is answered with
     * the copy held, read from disk in the copy's turn as a 200 giving it, so
     * the loader draws that rather than failing; a failing server's stand-in
     * covers only the asking after the copy. A refusal fails the load as one,
     * numbered as [executeRequest] numbers it, and the copy goes from disk,
     * since no refusal can be stored over it; an image is drawn as it came.
     * The loader stores none of them, so the copy keeps its lifetime and its
     * number, and stays due. The answer is read whole before the turn is
     * taken, so a load reading the held copy does not wait on its bytes.
     */
    private suspend fun <T> again(request: NetworkRequest, entry: Entry, block: suspend (NetworkResponse) -> T): T {
        val key = entry.name
        val (response, length) = try {
            network.executeRequest(request) { response ->
                val bytes = Buffer()
                response.body?.writeTo(bytes)
                response.copy(body = NetworkResponseBody(bytes)) to bytes.size
            }
        } catch (e: IOException) {
            // One the caller gave up on is not answered.
            currentCoroutineContext().ensureActive()
            return storing.take(key) { block(held(entry) ?: throw e) }
        }
        if (RevalidatingCacheStrategy.moved(entry.generation)) throw unwritten(response, entry)
        return storing.take(key) {
            if (response.code in REFUSALS) {
                // The refusal cannot be stored over the copy either, for want
                // of the entry that sent the loader here: left a 200, the copy
                // would be drawn once more by the next held load, before its
                // server is asked. Removed, it is no copy at once for every
                // load that opens it, and its files go as whoever holds them
                // open lets go. Whatever the removal meets, the refusal is
                // what fails the load, and stands for the copy.
                runCatching { entry.disk?.remove(key) }
                supersede(entry, key)
                RevalidatingCacheStrategy.refuse(key, Refusal(response.code, response.responseMillis, now), entry.generation)
                throw HttpException(response)
            }
            block(if (image(response.code, response.headers["Content-Type"], length)) response else held(entry) ?: response)
        }
    }

    /**
     * What a load begun before the account changed is given of [response],
     * nothing of it stored: an image as it came, or the copy held under
     * [entry]'s key for a 304, which says it stands ([Unwritten]); or the
     * failure the answer is, a refusal among them. The cache the answer
     * would be stored in, or a refused copy removed from, is the next
     * account's: one asked for in flight as the account changed, answered
     * once the cache was emptied, left the account before's image on the
     * phone, or its refusal for the next account's loads to take.
     */
    private suspend fun unwritten(response: NetworkResponse, entry: Entry?): Exception {
        val answer = when {
            response.code != NOT_MODIFIED -> response
            entry == null -> return HttpException(response)
            else -> storing.take(entry.name) { held(entry) } ?: return HttpException(response)
        }
        if (answer.code !in 200..299) return HttpException(answer)
        val bytes = Buffer()
        answer.body?.writeTo(bytes)
        val type = answer.headers["Content-Type"]
        if (!image(answer.code, type, bytes.size)) return IOException("The answer is no image")
        return Unwritten(bytes, type)
    }

    /**
     * [result], written as the account changed and removed since, read whole
     * and let go of, so its files go: to be given to the load as it came
     * ([Unwritten]).
     */
    private fun withdrawn(result: SourceFetchResult): Unwritten {
        val bytes = Buffer()
        result.source.use { source -> source.source().readAll(bytes) }
        return Unwritten(bytes, result.mimeType)
    }

    /**
     * The copy held under [entry]'s key, read whole, as a 200 giving it; null
     * if none is held, it is no image, or it cannot be read.
     */
    @OptIn(InternalCoilApi::class)
    private fun held(entry: Entry): NetworkResponse? {
        val cache = entry.disk ?: return null
        return try {
            cache.openSnapshot(entry.name)?.use { snapshot ->
                val described = cache.fileSystem.read(snapshot.metadata) { CacheNetworkResponse.readFrom(this) }
                val bytes = Buffer()
                cache.fileSystem.read(snapshot.data) { readAll(bytes) }
                if (!image(described.code, described.headers["Content-Type"], bytes.size)) return null
                NetworkResponse(headers = described.headers, body = NetworkResponseBody(bytes))
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            // A description cut short or garbled.
            null
        }
    }

    /**
     * Whether the copy under [entry]'s key is held as a refusal, as the
     * loader writes one the entry takes: false when no copy is held, or its
     * description cannot be read. The loader fails a refusal whether or not
     * it was written, so what it made of it does not say.
     */
    @OptIn(InternalCoilApi::class)
    private fun refused(entry: Entry): Boolean {
        val cache = entry.disk ?: return false
        return try {
            cache.openSnapshot(entry.name)?.use { snapshot ->
                cache.fileSystem.read(snapshot.metadata) { CacheNetworkResponse.readFrom(this) }.code in REFUSALS
            } ?: false
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            // A description cut short or garbled.
            false
        }
    }

    /**
     * Numbers an answer superseding the copy under [key], letting go of its
     * images in the memory of the loader [entry] names, if it keeps track of
     * them.
     */
    private fun supersede(entry: Entry?, key: String): Long = entry?.memory?.supersede(key) ?: answered(key)

    /**
     * Whether [result], what the loader made of an answer, is read from bytes
     * it stored, or held and described anew by a 304: not from an answer read
     * into memory, which it could not store, nor from one stored with no
     * bytes. For a 304 it could not store, it has asked again, and made
     * nothing of the 304.
     */
    private fun written(result: Any?): Boolean {
        val source = (result as? SourceFetchResult)?.source ?: return false
        val file = source.fileOrNull() ?: return false
        return try {
            (source.fileSystem.metadataOrNull(file)?.size ?: 0L) > 0L
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Whether [result], what the loader made of an answer, holds its bytes:
     * stored ([written]), or read into memory, as the loader reads an answer
     * it could not store. The loader asking again after an answer it made
     * nothing of reads into memory whatever it is answered, with no bytes
     * as well.
     */
    private fun delivered(result: Any?): Boolean {
        val source = (result as? SourceFetchResult)?.source ?: return false
        if (source.fileOrNull() != null) return written(result)
        return !source.source().exhausted()
    }
}

/**
 * Stale-if-error for the image loader's revalidations, the requests the
 * strategy marks [REVALIDATION]: asked after a held copy, a server that fails
 * (a 5xx, a 4xx such as 429 or 401 that says nothing of the image, a redirect
 * the client could not follow, an image whose bytes break off, a 2xx with no
 * bytes at all, or no answer at all) is answered as if it had said the copy
 * stands, so the held image is shown rather than a placeholder: the loader
 * fails a load on any answer but a 2xx or 304, though the held copy survives
 * on disk. A friend's server that is offline answers its avatar 502 through
 * ours. The copy then keeps its lifetime from now, and is asked after again
 * when that passes. A refusal passes through: the image is gone or no longer
 * the user's to see. A web page, such as a network's portal answers every
 * address with, is a failure too. A new image is read whole here, so one that
 * breaks off is known for a failure before the loader stores it, and the
 * loader stores it at once: the copy's entry is not open to be written while
 * its bytes come, so a load drawing the held copy meanwhile does not wait on
 * them ([Storing]). One of up to [LIMIT] bytes, an avatar's worth, is read
 * into memory, a larger one into a file, so no answer is held in memory whole
 * however large a server makes it. The mark is taken off before the request
 * leaves. The loader asking again for the whole image after a 304 it could
 * not store carries no mark: [Storing] covers that.
 */
class StaleIfError(private val now: () -> Long = System::currentTimeMillis) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val marked = chain.request()
        if (marked.header(REVALIDATION) == null) return chain.proceed(marked)
        val request = marked.newBuilder().removeHeader(REVALIDATION).build()
        val response = try {
            val answer = chain.proceed(request)
            if (answer.code in 200..299) whole(answer) else answer
        } catch (_: IOException) {
            // One the caller gave up on is not answered: the client fails a
            // cancelled call whatever its interceptors answer.
            return held(request)
        }
        // Read whole, a 2xx's length is exact: one with no bytes, stored
        // over the copy, would leave it empty, to be removed and asked for
        // whole of a server that has just answered with nothing.
        if (image(response.code, response.header("Content-Type"), response.body.contentLength())) return response
        if (response.code == NOT_MODIFIED || response.code in REFUSALS) return response
        response.close()
        return held(request)
    }

    /** [answer], read whole: into memory up to [LIMIT] bytes, a larger one into a file. */
    private fun whole(answer: Response): Response {
        val body = answer.body
        val type = body.contentType()
        body.use {
            val source = body.source()
            if (!source.request(LIMIT + 1)) {
                return answer.newBuilder().body(source.buffer.readByteString().toResponseBody(type)).build()
            }
            val file = File.createTempFile("image", null)
            try {
                file.sink().buffer().use { sink -> sink.writeAll(source) }
                val length = file.length()
                // Read by its handle alone: the name goes now, so nothing is
                // left behind however the answer is used.
                return answer.newBuilder().body(file.source().buffer().asResponseBody(type, length)).build()
            } finally {
                file.delete()
            }
        }
    }

    /** The answer a server gives when the copy asked after stands. */
    private fun held(request: Request): Response {
        val time = now()
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(304)
            .message("Not Modified")
            .sentRequestAtMillis(time)
            .receivedResponseAtMillis(time)
            .build()
    }

    companion object {
        /** The largest answer read whole, in bytes. */
        const val LIMIT = 1L shl 20
    }
}

/**
 * Whether [type], a `Content-Type`, names a web page, which no image is. Plain
 * text says nothing: a server whose types do not name an image's format
 * answers with it.
 */
private fun page(type: String?): Boolean = type?.trim()?.startsWith("text/html", ignoreCase = true) == true

/**
 * Whether an answer of [code], typed [type] and [length] bytes long (-1 for
 * a length not known), can be an image: a 2xx with bytes that is no web page.
 * Any other but a refusal is a failure the copy held covers ([StaleIfError],
 * [Storing]).
 */
private fun image(code: Int, type: String?, length: Long): Boolean = code in 200..299 && !page(type) && length != 0L
