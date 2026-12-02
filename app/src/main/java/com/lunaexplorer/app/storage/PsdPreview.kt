package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lunaexplorer.core.Entry

private val PSD_MIME_TYPES = setOf("image/vnd.adobe.photoshop", "image/x-photoshop", "application/x-photoshop",
    "image/x-psb", "application/x-psb")

internal fun isPsd(entry: Entry, mimeType: String = entry.mimeType): Boolean =
    entry.name.endsWith(".psd", ignoreCase = true) || entry.name.endsWith(".psb", ignoreCase = true) ||
        mimeType.substringBefore(';').lowercase() in PSD_MIME_TYPES

internal fun decodePsdThumbnail(jpeg: ByteArray, maxEdge: Int): Bitmap? {
    if (jpeg.size !in 1..512 * 1024) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048 ||
        bounds.outWidth.toLong() * bounds.outHeight > 2_000_000) return null
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    val limit = maxEdge.coerceAtLeast(1)
    var sample = 1
    while ((longest + sample - 1) / sample > limit) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
}
