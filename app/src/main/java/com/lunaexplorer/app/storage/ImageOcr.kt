package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal data class ImageOcrRegion(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    init {
        require(left >= 0f && left < right && right <= 1f && top >= 0f && top < bottom && bottom <= 1f)
    }

    internal fun pixelBounds(width: Int, height: Int): Rect {
        val x = floor(left.toDouble() * width).toInt().coerceIn(0, width - 1)
        val y = floor(top.toDouble() * height).toInt().coerceIn(0, height - 1)
        return Rect(x, y, ceil(right.toDouble() * width).toInt().coerceIn(x + 1, width),
            ceil(bottom.toDouble() * height).toInt().coerceIn(y + 1, height))
    }
}

internal suspend fun recognizeImageText(context: Context, bitmap: Bitmap, region: ImageOcrRegion): String =
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext().job
        job.ensureActive()
        val selected = prepareImageOcrBitmap(bitmap, region)
        try {
            job.ensureActive()
            PdfOcr(context) { job.isActive }.use { ocr ->
                ocr.recognizeImage(selected, job::ensureActive, retrySparseText = true)
            }
        } finally { selected.recycle() }
    }

internal fun prepareImageOcrBitmap(bitmap: Bitmap, region: ImageOcrRegion): Bitmap {
    val selected = region.pixelBounds(bitmap.width, bitmap.height)
    val width = selected.width()
    val height = selected.height()
    val pixels = (Runtime.getRuntime().maxMemory() / 32).coerceIn(1, 4_194_304)
    val scale = minOf(1.0, 3200.0 / maxOf(width, height), sqrt(pixels.toDouble() / (width.toLong() * height)))
    val result = Bitmap.createBitmap((width * scale).toInt().coerceAtLeast(1),
        (height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    try {
        Canvas(result).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, selected, Rect(0, 0, result.width, result.height), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return result
    } catch (failure: Throwable) {
        result.recycle()
        throw failure
    }
}
