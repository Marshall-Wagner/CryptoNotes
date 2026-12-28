package com.cryptonotes.android

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy

/** Replaces [MarkdownRenderer.ImagePlaceholderSpan] markers with the actual images. */
object MarkdownImages {

    fun countWebImages(text: Spanned): Int = placeholders(text).count { isOnWeb(it.src) }

    /**
     * Blocks while loading, so call it from a background thread, before [text] is shown.
     * Images from the web are only loaded if [web] is set, since that tells the site that
     * the note was opened. [loadVaultImage] returns the decrypted bytes of an img/<name> image.
     */
    fun resolve(
        ctx: Context, text: SpannableStringBuilder, maxWidth: Int, web: Boolean, loadVaultImage: (String) -> ByteArray?
    ) {
        for (span in placeholders(text)) {
            val src = span.src
            if (isOnWeb(src) && !web) continue
            val drawable: Drawable = try {
                when {
                    src.startsWith("data:") -> decode(ctx, dataUriBytes(src), maxWidth)
                    isOnWeb(src) -> // not kept on disk, where it would be unencrypted
                        Glide.with(ctx).asDrawable().load(src).diskCacheStrategy(DiskCacheStrategy.NONE).submit().get()
                    else -> loadVaultImage(src.removePrefix("./").removePrefix("img/"))?.let { decode(ctx, it, maxWidth) }
                }
            } catch (e: Exception) { null } ?: continue // leave the placeholder

            // show images at the size they have on the desktop, but never wider than the screen
            val density = ctx.resources.displayMetrics.density
            val w = (drawable.intrinsicWidth * density).toInt().coerceIn(1, maxWidth)
            val h = (w.toFloat() / drawable.intrinsicWidth * drawable.intrinsicHeight).toInt().coerceAtLeast(1)
            drawable.setBounds(0, 0, w, h)

            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            text.removeSpan(span)
            text.setSpan(ImageSpan(drawable), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun placeholders(text: Spanned) =
        text.getSpans(0, text.length, MarkdownRenderer.ImagePlaceholderSpan::class.java)

    private fun isOnWeb(src: String) =
        src.startsWith("http://", ignoreCase = true) || src.startsWith("https://", ignoreCase = true)

    private fun dataUriBytes(uri: String): ByteArray {
        val data = uri.substringAfter(',')
        return if (uri.substringBefore(',').endsWith(";base64"))
            android.util.Base64.decode(data, android.util.Base64.DEFAULT)
        else
            java.net.URLDecoder.decode(data, "UTF-8").toByteArray()
    }

    /** Decode a bitmap, scaled down if it is much larger than it will be shown. Null for e.g. SVG. */
    private fun decode(ctx: Context, bytes: ByteArray, maxWidth: Int): Drawable? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = Integer.highestOneBit((opts.outWidth / maxWidth).coerceAtLeast(1))
        return BitmapDrawable(ctx.resources, BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
    }
}
