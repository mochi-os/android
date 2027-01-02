// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.model

import com.google.gson.annotations.SerializedName
import org.mochios.android.model.Attachment
import org.mochios.android.model.Comment
import org.mochios.android.model.PlaceData
import org.mochios.android.model.Reaction
import org.mochios.android.util.isWebUrl

data class Post(
    val id: String = "",
    val feed: String = "",
    @SerializedName("feed_fingerprint") val feedFingerprint: String = "",
    @SerializedName("feed_name") val feedName: String = "",
    val body: String = "",
    @SerializedName("body_markdown") val bodyMarkdown: String = "",
    val data: PostData? = null,
    val created: Long = 0,
    @SerializedName("created_string") val createdString: String = "",
    val updated: Long = 0,
    val attachments: List<Attachment> = emptyList(),
    @SerializedName("my_reaction") val myReaction: String = "",
    val reactions: List<Reaction> = emptyList(),
    val comments: List<Comment> = emptyList(),
    val tags: List<Tag> = emptyList(),
    val up: Int = 0,
    val down: Int = 0,
    val read: Long = 0,
    val source: PostSource? = null,
    val score: Double? = null,
    /** Whether the reader follows the post; only the single-post view says. */
    val following: Boolean? = null,
    /** Where else the post is: its copies on other networks. */
    val copies: List<PostCopy> = emptyList(),
    /** How many times the post was boosted on other networks. */
    val boosts: Int = 0,
    /**
     * Who may see the post (public, unlisted or followers), its content
     * warning and sensitive flag, when it was pinned (0 for not) and its
     * language.
     */
    val visibility: String = "",
    val warning: String = "",
    val sensitive: Int = 0,
    val pinned: Long = 0,
    val language: String = "",
    /** For a post from another network: its author's id and its id there. */
    val author: String = "",
    val remote: String = "",
    /** The options the reader voted for in the post's poll. */
    val voted: List<Int> = emptyList(),
    /**
     * For the feed's owner, the post's copies on other networks while they
     * are made, or what they went without; null once all are made.
     */
    val publishing: Publishing? = null,
) {
    /** A post from another network, whose author a boost names. */
    val elsewhere: Boolean get() = remote.isNotEmpty() && author.isNotEmpty()
}

/**
 * A post's copies on other networks, made after it: [state] is "pending"
 * while they are made and "failed" when some could not be, [unsent] then
 * saying what each went without, a line each in the owner's language.
 */
data class Publishing(
    val state: String = "",
    val unsent: List<String> = emptyList(),
)

data class PostData(
    val checkin: PlaceData? = null,
    val travelling: TravellingData? = null,
    val memory: MemoryData? = null,
    val rss: RssData? = null,
    /** The post on another network the post's first link quotes. */
    val quote: PostQuote? = null,
    val poll: PostPoll? = null,
    /** For a post from another network: its author and, for a boost, who boosted it. */
    val person: PostPerson? = null,
    val boost: PostPerson? = null,
    val media: List<PostMedia>? = null,
    val emoji: List<PostEmoji>? = null,
) {
    /** The check-in the post draws on a map: none where its author turned the map off or it has no coordinates. */
    val checkinOnMap: PlaceData?
        get() = checkin?.takeIf { it.map != false && it.located }

    /** The journey the post draws on a map, as [checkinOnMap] is its check-in. */
    val travellingOnMap: TravellingData?
        get() = travelling?.takeIf { it.map != false && it.origin?.located == true && it.destination?.located == true }

    /** Whether the post shows its place's map, as its author left it; null where it has no place. */
    val map: Boolean?
        get() = when {
            checkin != null -> checkin.map != false
            travelling != null -> travelling.map != false
            else -> null
        }
}

/** Whether the place is somewhere on a map: zero coordinates are a place found without any. */
private val PlaceData.located: Boolean
    get() = lat != 0.0 || lon != 0.0

/**
 * [image], an article's picture, when it is a web address, and null otherwise.
 * The feed's source chose it, and a path would be taken for one of the app's
 * own addresses and fetched with the session and the feeds token.
 */
fun articleImage(image: String?): String? = image?.takeIf { isWebUrl(it) }

data class RssData(
    val html: String = "",
    val image: String = "",
    val link: String = "",
    val source: String = "",
    val title: String = ""
)

data class TravellingData(
    val origin: PlaceData? = null,
    val destination: PlaceData? = null,
    /** False when the post's author turned the map off. */
    val map: Boolean? = null,
)

data class MemoryData(
    @SerializedName("years_ago") val yearsAgo: Int = 0
)

data class PostSource(
    val name: String = "",
    val url: String = ""
)
