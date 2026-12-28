package com.cryptonotes.android

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.*
import android.text.util.Linkify

/**
 * Minimal Markdown -> Spanned renderer (no WebView, no JS engine).
 *
 * Supports: ATX headings, fenced code blocks, inline code, bold, italic,
 * strikethrough, bullet and numbered lists, task checkboxes, blockquotes,
 * horizontal rules, links [text](url), and images ![alt](src).
 */
object MarkdownRenderer {

    /** Images are left as [ImagePlaceholderSpan]s for [MarkdownImages] to fill in. */
    fun render(markdown: String): SpannableStringBuilder {
        val out = SpannableStringBuilder()
        val lines = markdown.replace("\r\n", "\n").split("\n")
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // fenced code block
            if (trimmed.startsWith("```")) {
                val buf = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    buf.append(lines[i]).append('\n')
                    i++
                }
                i++ // closing fence
                appendCodeBlock(out, buf.toString().trimEnd('\n'))
                continue
            }

            // horizontal rule
            if (trimmed.matches(Regex("(-{3,}|\\*{3,}|_{3,})"))) {
                out.append("\n──────────────\n")
                i++
                continue
            }

            // heading
            val hm = Regex("^(#{1,6})\\s+(.*)$").find(trimmed)
            if (hm != null) {
                val level = hm.groupValues[1].length
                val start = out.length
                appendInline(out, hm.groupValues[2])
                val size = when (level) {
                    1 -> 24; 2 -> 21; 3 -> 18; else -> 16
                }
                out.setSpan(AbsoluteSizeSpan(size, true), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.append("\n\n")
                i++
                continue
            }

            // blockquote (collect consecutive > lines)
            if (trimmed.startsWith(">")) {
                val buf = StringBuilder()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    buf.append(lines[i].trim().removePrefix(">").trim())
                    if (i + 1 < lines.size) buf.append('\n')
                    i++
                }
                val start = out.length
                appendInline(out, buf.toString())
                out.setSpan(QuoteSpan(), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(ForegroundColorSpan(Color.parseColor("#949ba4")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.append("\n\n")
                continue
            }

            // task list item: - [ ] / - [x]
            val tm = Regex("^[-*+]\\s+\\[( |x|X)]\\s+(.*)$").find(trimmed)
            if (tm != null) {
                val checked = tm.groupValues[1].lowercase() == "x"
                out.append(if (checked) "☑  " else "☐  ")
                appendInline(out, tm.groupValues[2])
                out.append('\n')
                i++
                continue
            }

            // unordered list item
            val ul = Regex("^[-*+]\\s+(.*)$").find(trimmed)
            if (ul != null) {
                out.append("•  ")
                appendInline(out, ul.groupValues[1])
                out.append('\n')
                i++
                continue
            }

            // ordered list item
            val ol = Regex("^(\\d+)[.)]\\s+(.*)$").find(trimmed)
            if (ol != null) {
                out.append("${ol.groupValues[1]}.  ")
                appendInline(out, ol.groupValues[2])
                out.append('\n')
                i++
                continue
            }

            // blank line
            if (trimmed.isEmpty()) {
                if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
                i++
                continue
            }

            // paragraph: collect until blank line / block start
            val para = StringBuilder(trimmed)
            i++
            while (i < lines.size) {
                val t = lines[i].trim()
                if (t.isEmpty() || t.startsWith("#") || t.startsWith("```") ||
                    t.startsWith(">") || Regex("^[-*+]\\s").containsMatchIn(t) ||
                    Regex("^\\d+[.)]\\s").containsMatchIn(t)
                ) break
                para.append('\n').append(t)
                i++
            }
            appendInline(out, para.toString())
            out.append("\n\n")
        }

        while (out.isNotEmpty() && out.last().isWhitespace()) out.delete(out.length - 1, out.length)
        linkifyUrls(out)
        return out
    }

    /** Make bare URLs clickable. Linkify drops existing links, so put those back afterwards. */
    private fun linkifyUrls(out: SpannableStringBuilder) {
        val links = out.getSpans(0, out.length, URLSpan::class.java)
            .map { Triple(it, out.getSpanStart(it), out.getSpanEnd(it)) }
        Linkify.addLinks(out, Linkify.WEB_URLS)
        for ((span, start, end) in links) {
            out.getSpans(start, end, URLSpan::class.java).forEach { out.removeSpan(it) }
            out.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun appendCodeBlock(out: SpannableStringBuilder, code: String) {
        val start = out.length
        out.append(code).append("\n\n")
        out.setSpan(
            BackgroundColorSpan(Color.parseColor("#2b2d31")),
            start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private val PLAIN_URL = Regex("https?://[^\\s<>)\\]]+")

    /** Parse inline markdown (bold/italic/code/strike/links/images) into [out]. */
    private fun appendInline(out: SpannableStringBuilder, text: String) {
        var i = 0
        val plain = StringBuilder()

        fun flushPlain() {
            out.append(plain)
            plain.setLength(0)
        }

        while (i < text.length) {
            val c = text[i]

            // plain URL, copied as it is so that _ and * in it don't count as formatting
            val url = if (c == 'h') PLAIN_URL.matchAt(text, i)?.value else null
            if (url != null) {
                plain.append(url)
                i += url.length
                continue
            }

            // inline code `x`
            if (c == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i) {
                    flushPlain()
                    val s = out.length
                    out.append(text.substring(i + 1, end))
                    out.setSpan(TypefaceSpan("monospace"), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(Color.parseColor("#2b2d31")), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }

            // image ![alt](src)
            if (c == '!' && text.startsWith("![", i)) {
                val mid = text.indexOf("](", i + 2)
                val close = if (mid < 0) -1 else text.indexOf(')', mid + 2)
                if (close > mid) {
                    flushPlain()
                    val src = text.substring(mid + 2, close).trim().substringBefore(' ') // drop a "title"
                    val s = out.length
                    out.append("[image]")
                    out.setSpan(ImagePlaceholderSpan(src), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = close + 1
                    continue
                }
            }

            // link [text](url)
            if (c == '[' ) {
                val closeBracket = text.indexOf(']', i + 1)
                if (closeBracket > i && text.getOrNull(closeBracket + 1) == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket) {
                        flushPlain()
                        val label = text.substring(i + 1, closeBracket)
                        val url = text.substring(closeBracket + 2, closeParen).trim()
                        val s = out.length
                        out.append(label)
                        out.setSpan(URLSpan(url), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(ForegroundColorSpan(Color.parseColor("#00b0f4")), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = closeParen + 1
                        continue
                    }
                }
            }

            // bold **x** or __x__
            if ((c == '*' || c == '_') && text.startsWith("$c$c", i)) {
                val marker = "$c$c"
                val end = text.indexOf(marker, i + 2)
                if (end > i + 1) {
                    flushPlain()
                    val s = out.length
                    out.append(text.substring(i + 2, end))
                    out.setSpan(StyleSpan(Typeface.BOLD), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }

            // italic *x* or _x_
            if (c == '*' || c == '_') {
                val end = text.indexOf(c, i + 1)
                if (end > i + 1 && text.getOrNull(end - 1) != ' ') {
                    flushPlain()
                    val s = out.length
                    out.append(text.substring(i + 1, end))
                    out.setSpan(StyleSpan(Typeface.ITALIC), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }

            // strikethrough ~~x~~
            if (c == '~' && text.startsWith("~~", i)) {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 1) {
                    flushPlain()
                    val s = out.length
                    out.append(text.substring(i + 2, end))
                    out.setSpan(StrikethroughSpan(), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }

            plain.append(c)
            i++
        }
        flushPlain()
    }

    /** Marker span carrying an image source; resolved to a real ImageSpan by MarkdownImages. */
    class ImagePlaceholderSpan(val src: String)
}
