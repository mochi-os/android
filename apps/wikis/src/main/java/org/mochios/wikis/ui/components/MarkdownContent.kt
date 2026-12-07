// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.components

import android.content.Intent
import android.net.Uri
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.View
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text as M3Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.LinkResolver
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.core.spans.HeadingSpan
import io.noties.markwon.core.spans.LinkSpan
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TableAwareMovementMethod
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.html.HtmlPlugin
import io.noties.markwon.image.AsyncDrawableSpan
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.mochios.android.api.OwnedAddress
import org.mochios.android.model.Attachment as MochiAttachment
import org.mochios.android.ui.components.ClickableLinkTextView
import org.mochios.android.ui.components.CoilImagesPlugin
import org.mochios.android.ui.components.CopyButton
import org.mochios.android.ui.components.LightboxScreen
import org.mochios.android.ui.components.UnopenedFileDialog
import org.mochios.android.util.AttachmentOpener
import org.mochios.android.util.isMailUrl
import org.mochios.android.util.linkUri
import org.mochios.android.util.linkifyPlugin
import java.text.Normalizer

/**
 * A heading in the page's table of contents. Only H2..H4 are exposed - H1 is
 * the page title, deeper levels are dropped.
 */
data class TocHeading(val id: String, val text: String, val level: Int)

/**
 * Wiki-flavoured markdown renderer over the lib Markwon stack: TOC anchors
 * (H2..H4), attachment URL rewriting against [LocalWikiContext], red styling
 * for [missingLinks], internal page links through [onInternalLink], image taps
 * into the lightbox, a link to any other of the wiki's attachments into the
 * device's viewer, external links in a Custom Tab.
 */
@Composable
fun MarkdownContent(
    content: String,
    modifier: Modifier = Modifier,
    missingLinks: List<String> = emptyList(),
    onHeadingsExtracted: ((List<TocHeading>) -> Unit)? = null,
    onHeadingPositions: ((Map<String, Int>) -> Unit)? = null,
    onInternalLink: (slug: String) -> Unit = {},
) {
    val context = LocalContext.current
    val wiki = LocalWikiContext.current
        ?: error("MarkdownContent requires LocalWikiContext")

    // Lightbox state — set to (urls, index) when the user taps an image,
    // cleared on dismiss.
    var lightbox by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }
    // A linked file no app on the device could open, offered to save or share.
    var unopened by remember { mutableStateOf<AttachmentOpener.UnopenedFile?>(null) }
    val scope = rememberCoroutineScope()

    // Walk the markdown AST once per `content` change. This is used for
    // *both* heading extraction and image-URL collection — cheaper than
    // running two regex passes and more correct (commonmark respects code
    // fences, HTML blocks, etc., where a naive regex would miss).
    val parsed = remember(content) {
        val parser = Parser.builder().build()
        val doc = parser.parse(content)

        val headings = extractHeadings(doc)
        val imageUrls = lightboxImages(wiki, extractImageUrls(doc))

        ParsedDocument(headings = headings, imageUrls = imageUrls, labels = attachmentLabels(wiki, doc))
    }
    // The link resolver outlives a change of content; it reads the latest.
    val currentParsed by rememberUpdatedState(parsed)

    // Push headings up to the caller's TableOfContents host. Using
    // DisposableEffect (not LaunchedEffect) lets the caller treat the
    // callback as a side-effect that doesn't keep the composition alive.
    DisposableEffect(parsed.headings, onHeadingsExtracted) {
        onHeadingsExtracted?.invoke(parsed.headings)
        onDispose { }
    }

    // Split into alternating prose / fenced-code segments so each code block
    // can carry a Compose header strip while the prose stays one Markwon
    // TextView.
    //
    // The split runs BEFORE the attachment rewrite, and the rewrite is applied
    // only to prose. Rewriting the whole document first turned link syntax
    // inside a fenced block into a resolved absolute URL, so a page documenting
    // its own markdown showed the reader something it had not written.
    val segments = remember(content, wiki.baseURL) {
        splitIntoSegments(content).map { seg ->
            when (seg) {
                is MarkdownSegment.Prose ->
                    MarkdownSegment.Prose(
                        // An attachment URL with no address stays as written:
                        // the page's own render asks without the session.
                        rewriteAttachmentUrls(seg.markdown) { url -> wiki.resolveAttachmentUrl(url) ?: url },
                    )
                is MarkdownSegment.Code -> seg
            }
        }
    }

    // Build the Markwon stack. Same plugins as `HtmlContent`, plus:
    //  - a link resolver that routes through Custom Tabs / lightbox /
    //    onInternalLink based on the URL's classification.
    //  - a post-render visitor that paints missing-link spans red.
    val missingLinksKey = remember(missingLinks) { missingLinks.toSet() }
    val missingColor = Color(0xFFDC2626).toArgb() // web: text-red-600

    // Build a stable ordered list of heading ids so we can match the
    // n-th `HeadingSpan` in the rendered Spannable back to the heading id
    // we computed up-front. (Markwon's spans don't carry the slug; we walk
    // them in document order to attach the right id by index.)
    val headingIds = remember(parsed.headings) { parsed.headings.map { it.id } }

    val markwon = remember(context, wiki.baseURL, wiki.info.moves, missingLinksKey, onInternalLink) {
        Markwon.builder(context)
            // CommonMark folds a single newline into the paragraph around it and
            // renders it as a space, so a page typed as two lines came out as
            // one. Matches HtmlContent, which every other body is drawn with.
            .usePlugin(SoftBreakAddsNewLinePlugin.create())
            .usePlugin(HtmlPlugin.create())
            // This wiki's own attachments load with the reader's credential,
            // as the wiki serves them only to those who may read it; every
            // other image the page names loads without one.
            .usePlugin(CoilImagesPlugin.create(context) { destination -> wiki.image(destination) })
            .usePlugin(TablePlugin.create(context))
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TaskListPlugin.create(context))
            // LinkifyPlugin auto-links bare URLs in the text. We *don't*
            // want it to fight our LinkResolver on already-linked markdown,
            // but it only adds spans where none exist, so it's safe. Only
            // what the resolver opens is linked: a phone number drawn as a
            // link would take the tap and do nothing.
            .usePlugin(linkifyPlugin())
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    // LinkResolver fires for every `LinkSpan` click —
                    // attachment links, internal page links, external
                    // links all funnel here. Classify and dispatch.
                    builder.linkResolver(WikiLinkResolver(
                        wiki = wiki,
                        onInternalLink = onInternalLink,
                        onAttachmentLink = { resolvedUrl ->
                            val document = currentParsed
                            val full = stripVariant(resolvedUrl)
                            val idx = document.imageUrls.indexOf(full)
                            if (idx >= 0) {
                                lightbox = document.imageUrls to idx
                            } else {
                                // A file, or an image the page links rather
                                // than shows: the device's own viewer, fetched
                                // with the reader's credential. The link's text
                                // names it, and its extension picks the viewer.
                                val id = wiki.identify(full)
                                val address = wiki.local(full) as? OwnedAddress
                                if (id != null && address != null) {
                                    val attachment = MochiAttachment(id = id, name = document.labels[full].orEmpty())
                                    openAttachment(scope, context, address, attachment) { file -> unopened = file }
                                }
                            }
                        },
                    ))
                }

                override fun afterSetText(textView: android.widget.TextView) {
                    if (missingLinksKey.isEmpty()) return
                    val text = textView.text as? Spannable ?: return
                    val builder = text as? SpannableStringBuilder ?: SpannableStringBuilder(text)

                    val linkSpans: Array<LinkSpan> =
                        builder.getSpans(0, builder.length, LinkSpan::class.java)
                    for (span in linkSpans) {
                        val href = span.link ?: continue
                        if (!isInternalRelative(href)) continue
                        val clean = href.substringBefore('#').substringBefore('?')
                        if (clean !in missingLinksKey) continue

                        val start = builder.getSpanStart(span)
                        val end = builder.getSpanEnd(span)
                        if (start < 0 || end < 0) continue
                        builder.setSpan(
                            ForegroundColorSpan(missingColor),
                            start, end,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }

                    if (builder !== text) {
                        textView.text = builder
                    }
                }
            })
            .build()
    }

    // Heading positions are measured per segment TextView and merged as
    // `headingId -> yOffsetPx` relative to this Column; the host adds the
    // Column's own scroll offset when matching.
    val segmentTops = remember(segments) { mutableMapOf<Int, Int>() }
    val segmentHeadingOffsets = remember(segments) { mutableMapOf<Int, Map<String, Int>>() }

    fun publishHeadingPositions() {
        if (onHeadingPositions == null) return
        val merged = mutableMapOf<String, Int>()
        for ((segIdx, perSeg) in segmentHeadingOffsets) {
            val segTop = segmentTops[segIdx] ?: continue
            for ((id, offset) in perSeg) merged[id] = segTop + offset
        }
        if (merged.isNotEmpty()) onHeadingPositions(merged)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Hand each prose TextView the sub-slice of heading ids its spans will
        // carry, in document order. Safe because a fenced code block cannot
        // contain a heading.
        var headingCursor = 0
        for ((idx, seg) in segments.withIndex()) {
            when (seg) {
                is MarkdownSegment.Prose -> {
                    // Count how many H2..H4 headings appear in this prose
                    // chunk so the TextView can match them by ordinal.
                    val proseHeadingCount = countH2H4Headings(seg.markdown)
                    val proseIds = headingIds.subList(
                        headingCursor.coerceAtMost(headingIds.size),
                        (headingCursor + proseHeadingCount).coerceAtMost(headingIds.size),
                    ).toList()
                    headingCursor += proseHeadingCount

                    ProseSegment(
                        markwon = markwon,
                        markdown = seg.markdown,
                        headingIds = proseIds,
                        imageUrls = parsed.imageUrls,
                        wiki = wiki,
                        onTopMeasured = { top ->
                            if (segmentTops[idx] != top) {
                                segmentTops[idx] = top
                                publishHeadingPositions()
                            }
                        },
                        onHeadingOffsetsMeasured = { perHeading ->
                            segmentHeadingOffsets[idx] = perHeading
                            publishHeadingPositions()
                        },
                        onImageTap = { resolvedUrl ->
                            val imageUrls = parsed.imageUrls
                            val i = imageUrls.indexOf(resolvedUrl)
                            if (i >= 0) lightbox = imageUrls to i
                        },
                    )
                }
                is MarkdownSegment.Code -> {
                    CodeBlockSegment(
                        markwon = markwon,
                        language = seg.language,
                        codeMarkdown = seg.fullMarkdown,
                        codeText = seg.codeText,
                    )
                }
            }
        }
    }

    val lightboxState = lightbox
    if (lightboxState != null) {
        LightboxScreen(
            // This wiki's own attachments go server-relative, the only kind the
            // loader asks with the session; another host's image goes as given.
            images = lightboxState.first.map(wiki::local),
            initialIndex = lightboxState.second,
            onDismiss = { lightbox = null },
        )
    }

    unopened?.let { file ->
        UnopenedFileDialog(file = file, onDismiss = { unopened = null })
    }

    // TODO: trailing external-link icon after http(s) links. Needs an ImageSpan
    // built from a rasterised vector drawable in afterSetText.
}

/**
 * One prose run - everything that is not a fenced code block - rendered by
 * Markwon in an `AndroidView`.
 */
@Composable
private fun ProseSegment(
    markwon: Markwon,
    markdown: String,
    headingIds: List<String>,
    imageUrls: List<String>,
    wiki: WikiContextValue,
    onTopMeasured: (top: Int) -> Unit,
    onHeadingOffsetsMeasured: (perHeading: Map<String, Int>) -> Unit,
    onImageTap: (resolvedUrl: String) -> Unit,
) {
    val spanned = remember(markwon, markdown) { markwon.toMarkdown(markdown) }
    // Markwon renders into a platform TextView, which knows nothing about the
    // Compose theme; onSurface keeps prose readable on either scheme, where the
    // old fixed android.R.color.primary_text_light went black in dark mode.
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()

    // The pre-draw listener is attached once, in `factory`, and reads the
    // current values through these. `update` runs on every recomposition, so
    // attaching there piled up a listener per recomposition, none of them ever
    // removed, and every one of them re-ran the whole heading-offset walk on
    // every layout pass.
    val currentHeadingIds by rememberUpdatedState(headingIds)
    val currentOffsetsMeasured by rememberUpdatedState(onHeadingOffsetsMeasured)

    AndroidView(
        factory = { ctx ->
            ClickableLinkTextView(ctx).apply {
                // A tapped link, in a table cell too, is dispatched by the view
                // itself; Markwon's movement method lets a keyboard step
                // through the links.
                movementMethod = TableAwareMovementMethod.create()
                textSize = 16f
                setTextColor(textColor)

                // OnPreDraw fires on every layout pass, so heading offsets stay
                // fresh through text-size, configuration and content changes.
                viewTreeObserver.addOnPreDrawListener {
                    val layout = layout
                    val body = text as? Spannable
                    val ids = currentHeadingIds
                    if (layout != null && body != null && ids.isNotEmpty()) {
                        val perHeading = mutableMapOf<String, Int>()
                        val spans = body.getSpans(0, body.length, HeadingSpan::class.java)
                            .filter { span -> span.level in 2..4 }
                            .sortedBy { span -> body.getSpanStart(span) }
                        val limit = minOf(spans.size, ids.size)
                        for (i in 0 until limit) {
                            val start = body.getSpanStart(spans[i]).coerceAtLeast(0)
                            val line = layout.getLineForOffset(start)
                            perHeading[ids[i]] = layout.getLineTop(line)
                        }
                        if (perHeading.isNotEmpty()) {
                            currentOffsetsMeasured(perHeading)
                        }
                    }
                    true
                }
            }
        },
        update = { textView ->
            textView.setTextColor(textColor)
            textView.ellipsize = TextUtils.TruncateAt.END
            markwon.setParsedMarkdown(textView, spanned)

            // Wire up bare-image tap-to-lightbox. The TextView already
            // routes LinkSpan clicks through its movement method; here
            // we hook the touch event to look for AsyncDrawableSpan at
            // the tap offset (which LinkResolver never sees).
            installImageTapInterceptor(
                textView = textView,
                wiki = wiki,
                imageUrls = imageUrls,
                onImageTap = onImageTap,
            )

        },
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                onTopMeasured(coords.positionInParent().y.toInt())
            },
    )
}

/**
 * A fenced code block: Compose header strip (language + copy) over a
 * Markwon-rendered body. Markwon renders the body so escaped fences and
 * embedded markdown survive identically.
 */
@Composable
private fun CodeBlockSegment(
    markwon: Markwon,
    language: String,
    codeMarkdown: String,
    codeText: String,
) {
    val spanned = remember(markwon, codeMarkdown) { markwon.toMarkdown(codeMarkdown) }
    // The block sits on surfaceVariant, so its code follows that role rather
    // than the fixed near-black it used to draw in.
    val textColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                M3Text(
                    text = language.uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CopyButton(value = codeText)
            }
            Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                AndroidView(
                    factory = { ctx ->
                        ClickableLinkTextView(ctx).apply {
                            movementMethod = LinkMovementMethod.getInstance()
                            textSize = 13f
                            setTextColor(textColor)
                        }
                    },
                    update = { textView ->
                        textView.setTextColor(textColor)
                        textView.ellipsize = TextUtils.TruncateAt.END
                        markwon.setParsedMarkdown(textView, spanned)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Tap handling for bare `![alt](img)` images, which Markwon never surfaces to
 * [LinkResolver]. Link spans are left alone.
 */
private fun installImageTapInterceptor(
    textView: android.widget.TextView,
    wiki: WikiContextValue,
    imageUrls: List<String>,
    onImageTap: (resolvedUrl: String) -> Unit,
) {
    textView.setOnTouchListener { v, event ->
        if (event.action != MotionEvent.ACTION_UP) return@setOnTouchListener false
        val spanned = textView.text as? Spannable ?: return@setOnTouchListener false
        val layout = textView.layout ?: return@setOnTouchListener false

        val x = event.x.toInt() - textView.totalPaddingLeft + textView.scrollX
        val y = event.y.toInt() - textView.totalPaddingTop + textView.scrollY
        val line = layout.getLineForVertical(y)
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) {
            return@setOnTouchListener false
        }
        val offset = layout.getOffsetForHorizontal(line, x.toFloat())

        // Don't fire when the tap also lands inside a clickable span —
        // ClickableLinkTextView already handles those via the movement
        // method and our LinkResolver.
        val clickable = spanned.getSpans(offset, offset, ClickableSpan::class.java)
        if (clickable.isNotEmpty()) return@setOnTouchListener false

        val drawSpans = spanned.getSpans(offset, offset, AsyncDrawableSpan::class.java)
        if (drawSpans.isEmpty()) return@setOnTouchListener false

        val dest = drawSpans[0].drawable.destination ?: return@setOnTouchListener false
        val resolved = wiki.resolveAttachmentUrl(stripThumbnail(dest)) ?: return@setOnTouchListener false
        val idx = imageUrls.indexOf(resolved)
        if (idx >= 0) {
            onImageTap(resolved)
            v.performClick()
            true
        } else {
            false
        }
    }
}

// --------------------------------------------------------------------------
// Internal helpers — kept package-private so tests can exercise them.
// --------------------------------------------------------------------------

private data class ParsedDocument(
    val headings: List<TocHeading>,
    val imageUrls: List<String>,
    /** Each linked attachment's text, by its full-size address ([attachmentLabels]). */
    val labels: Map<String, String>,
)

internal sealed class MarkdownSegment {
    data class Prose(val markdown: String) : MarkdownSegment()
    data class Code(
        val language: String,
        /** Inner code, without the fence lines. Used by the CopyButton. */
        val codeText: String,
        /** Full original block including fences, so Markwon can render it. */
        val fullMarkdown: String,
    ) : MarkdownSegment()
}

/**
 * Split [content] into alternating prose / fenced-code segments. Recognises ```
 * and ~~~ fences; the closing fence must use the same character and at least
 * the same length. Indented code blocks stay in the prose segment.
 */
internal fun splitIntoSegments(content: String): List<MarkdownSegment> {
    val out = mutableListOf<MarkdownSegment>()
    val lines = content.split("\n")
    val prose = StringBuilder()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val fenceMatch = Regex("^(\\s*)(`{3,}|~{3,})(.*)$").matchEntire(line)
        if (fenceMatch != null) {
            val indent = fenceMatch.groupValues[1]
            val fence = fenceMatch.groupValues[2]
            val info = fenceMatch.groupValues[3].trim()
            // Find the matching closing fence (same char, >= same length).
            val fenceChar = fence[0]
            val fenceLen = fence.length
            var close = -1
            var j = i + 1
            while (j < lines.size) {
                val l = lines[j]
                val cm = Regex("^(\\s*)(`{3,}|~{3,})\\s*$").matchEntire(l)
                if (cm != null) {
                    val cFence = cm.groupValues[2]
                    if (cFence[0] == fenceChar && cFence.length >= fenceLen) {
                        close = j
                        break
                    }
                }
                j++
            }
            if (close < 0) {
                // No closing fence — treat the rest of the document as
                // an open code block. Match commonmark behaviour.
                close = lines.size
            }

            if (prose.isNotEmpty()) {
                out += MarkdownSegment.Prose(prose.toString().trimEnd('\n'))
                prose.clear()
            }

            val codeLines = if (close <= lines.size) lines.subList(i + 1, minOf(close, lines.size)) else emptyList()
            val codeText = codeLines.joinToString("\n")
            // Reconstruct the original block so Markwon parses it the
            // same way the un-split renderer would have.
            val fullBlock = buildString {
                append(line)
                append('\n')
                for (cl in codeLines) {
                    append(cl)
                    append('\n')
                }
                if (close < lines.size) {
                    append(lines[close])
                }
            }
            val language = info.split(Regex("\\s+")).firstOrNull()?.ifBlank { null } ?: "text"
            out += MarkdownSegment.Code(
                language = language,
                codeText = codeText,
                fullMarkdown = fullBlock,
            )
            // Skip past the closing fence so the next iteration starts
            // on the line after it (or off the end if the block was
            // unterminated).
            i = if (close < lines.size) close + 1 else lines.size
            // Discard the indent — it's only relevant to the fence
            // detection; the block itself is reconstructed verbatim.
            @Suppress("UNUSED_EXPRESSION") indent
        } else {
            prose.append(line)
            prose.append('\n')
            i++
        }
    }
    if (prose.isNotEmpty()) {
        out += MarkdownSegment.Prose(prose.toString().trimEnd('\n'))
    }
    return out
}

/**
 * Count H2..H4 headings in [markdown]; used to slice the global heading-id list
 * per prose segment.
 */
internal fun countH2H4Headings(markdown: String): Int {
    val parser = Parser.builder().build()
    val doc = parser.parse(markdown)
    return extractHeadings(doc).size
}

/**
 * Emit H2..H4 headings in document order. Slug collisions get a `-2`, `-3`, ...
 * suffix so anchor ids stay stable.
 */
internal fun extractHeadings(root: Node): List<TocHeading> {
    val headings = mutableListOf<TocHeading>()
    val seen = mutableMapOf<String, Int>()

    root.accept(object : AbstractVisitor() {
        override fun visit(heading: Heading) {
            val level = heading.level
            if (level < 2 || level > 4) {
                super.visit(heading)
                return
            }
            val text = nodeText(heading).trim()
            if (text.isEmpty()) {
                super.visit(heading)
                return
            }

            val base = slugifyHeading(text)
            val count = (seen[base] ?: 0) + 1
            seen[base] = count
            val id = if (count == 1) base else "$base-$count"

            headings += TocHeading(id = id, text = text, level = level)
            // Don't recurse — heading children are inline text we've
            // already flattened via nodeText().
        }
    })

    return headings
}

/**
 * Flatten a node's inline children to plain text.
 */
private fun nodeText(node: Node): String {
    val sb = StringBuilder()
    node.accept(object : AbstractVisitor() {
        override fun visit(text: Text) {
            sb.append(text.literal)
        }
    })
    return sb.toString()
}

/**
 * Canonical heading slug; must match web's `slugifyHeading`.
 */
internal fun slugifyHeading(text: String): String {
    val noAccents = Normalizer.normalize(text, Normalizer.Form.NFKD)
        .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
    val cleaned = noAccents.lowercase()
        .replace(Regex("[^a-z0-9\\s-]"), "")
        .trim()
        .replace(Regex("[\\s_]+"), "-")
        .replace(Regex("-+"), "-")
    return cleaned.ifEmpty { "section" }
}

internal fun extractImageUrls(root: Node): List<String> {
    val urls = mutableListOf<String>()
    root.accept(object : AbstractVisitor() {
        override fun visit(image: Image) {
            image.destination?.let(urls::add)
            super.visit(image)
        }
    })
    return urls
}

/**
 * The lightbox's images: each of [urls], a page's image sources, resolved
 * full-size, keeping only those [WikiContextValue.viewable] allows. The
 * lightbox loads them with the session, and a page is peer-authored.
 */
internal fun lightboxImages(wiki: WikiContextValue, urls: List<String>): List<String> =
    urls.mapNotNull { wiki.resolveAttachmentUrl(stripThumbnail(it)) }.filter { wiki.viewable(it) }

/** Drop a trailing `/thumbnail` segment so the lightbox shows full-size. */
private fun stripThumbnail(url: String): String =
    if (url.endsWith("/thumbnail")) url.removeSuffix("/thumbnail") else url

/** Drop a trailing `/thumbnail` or `/preview` segment, for the file itself. */
private fun stripVariant(url: String): String = stripThumbnail(url).removeSuffix("/preview")

/**
 * The text of each link in [root] to one of [wiki]'s own attachments, by the
 * attachment's full-size address: the name a linked file is opened under.
 */
internal fun attachmentLabels(wiki: WikiContextValue, root: Node): Map<String, String> {
    val labels = mutableMapOf<String, String>()
    root.accept(object : AbstractVisitor() {
        override fun visit(link: Link) {
            val resolved = link.destination?.let { destination -> wiki.resolveAttachmentUrl(destination) }
            if (resolved != null && wiki.identify(resolved) != null) {
                labels.putIfAbsent(stripVariant(resolved), nodeText(link).trim())
            }
            super.visit(link)
        }
    })
    return labels
}

/**
 * Link text, `[`, then any run of escaped characters, characters other than a
 * bracket or backslash, and bracketed runs of the same one level deep, then
 * `]`: what CommonMark reads as link text, so a name holding a bracket,
 * escaped as [escapeLabel] writes it or balanced as older pages have it, is
 * matched whole.
 */
private const val LINK_TEXT = "\\[((?:\\\\.|[^\\\\\\[\\]]|\\[(?:\\\\.|[^\\\\\\[\\]])*])*)]"

/**
 * Rewrite every `![alt](url)` / `[text](url)` through [resolve]; non-attachment
 * URLs pass through. Rewriting the source once is cheaper than hooking
 * Markwon's rendering twice.
 */
internal fun rewriteAttachmentUrls(content: String, resolve: (String) -> String): String {
    val linkRe = Regex("(!?)$LINK_TEXT\\(([^)\\s]+)(\\s+\"[^\"]*\")?\\)")
    // Backtick spans are code, not links: `![a](b)` is meant to be read, not
    // resolved. Split on them and rewrite only what falls outside.
    val codeSpan = Regex("`+[^`]*`+")
    val out = StringBuilder()
    var cursor = 0
    for (span in codeSpan.findAll(content)) {
        out.append(linkRe.replace(content.substring(cursor, span.range.first)) { rewrite(it, resolve) })
        out.append(span.value)
        cursor = span.range.last + 1
    }
    out.append(linkRe.replace(content.substring(cursor)) { rewrite(it, resolve) })
    return out.toString()
}

private fun rewrite(match: MatchResult, resolve: (String) -> String): String {
    val bang = match.groupValues[1]
    val alt = match.groupValues[2]
    val url = match.groupValues[3]
    val title = match.groupValues[4]
    return "$bang[$alt](${resolve(url)}$title)"
}

/** Is `href` a relative wiki-page link (i.e. not http/https/scheme/anchor-only)? */
private fun isInternalRelative(href: String): Boolean {
    if (href.isEmpty()) return false
    if (href.startsWith("#")) return false
    if (href.startsWith("http://") || href.startsWith("https://")) return false
    if (href.startsWith("//")) return false
    // Any other scheme (mailto:, tel:, ftp:, ...) is external too.
    if (Regex("^[a-zA-Z][a-zA-Z0-9+\\-.]*:").containsMatchIn(href)) return false
    // Attachment links are rewritten to absolute URLs before this runs, so an
    // attachments path here is never an internal page link.
    if (href.startsWith("attachments/") || href.contains("/attachments/")) return false
    return true
}

/**
 * The page a relative link names, read as the web client reads it: against the
 * page the link sits on, so `changelog`, `./changelog` and `../changelog` all
 * name the page beside it. A query or fragment is dropped.
 */
internal fun linkSlug(link: String): String {
    val path = link.substringBefore('#').substringBefore('?')
    val relative = if (path.startsWith("../")) path else "../$path"
    // The empty segment stands for the page the link sits on.
    val segments = mutableListOf("")
    for (segment in relative.split('/')) {
        when (segment) {
            ".." -> segments.removeLastOrNull()
            ".", "" -> {}
            else -> segments.add(segment)
        }
    }
    return segments.joinToString("/")
}

/**
 * Routes link taps: relative slugs to [onInternalLink], this wiki's own
 * attachments to [onAttachmentLink] - the lightbox for an image the page
 * shows, the device's viewer for anything else - and everything else to a
 * Chrome Custom Tab.
 */
private class WikiLinkResolver(
    private val wiki: WikiContextValue,
    private val onInternalLink: (String) -> Unit,
    private val onAttachmentLink: (String) -> Unit,
) : LinkResolver {
    override fun resolve(view: View, link: String) {
        if (isInternalRelative(link)) {
            val slug = linkSlug(link)
            if (slug.isNotEmpty()) {
                // A page's name before a schema step moved it off a reserved
                // one, which the page text still names: the page it moved to.
                onInternalLink(wiki.info.moves?.get(slug) ?: slug)
                return
            }
        }

        val resolved = wiki.resolveAttachmentUrl(link) ?: return

        // For `[![](img)](resolved)` the LinkSpan targets the outer URL; if it
        // is one of this wiki's attachments, the host opens it.
        if (wiki.identify(resolved) != null) {
            onAttachmentLink(resolved)
            return
        }
        // Any other attachments path is not this wiki's, and is not asked with
        // the reader's credential: it opens, as any other link does, outside.

        // The link text is peer-authored page content: only web and e-mail
        // addresses may leave the app. Anything else — tel:, intent:, another
        // app's custom scheme — is dropped rather than launched.
        val uri = linkUri(resolved) ?: return
        try {
            if (isMailUrl(resolved)) {
                // A draft in the mail app; a Custom Tab shows only web pages.
                view.context.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } else {
                CustomTabsIntent.Builder().build().launchUrl(view.context, uri)
            }
        } catch (_: Exception) {
            // No browser or mail app; swallow so a bad link doesn't crash the page.
            // Markwon's default behaviour here is to throw, which would
            // propagate to the user.
        }
    }
}

