package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.PsdDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.ceil

internal class PsdLayerThumbnails(private val document: PsdDocument) {
    private class Thumbnail(val image: ImageBitmap?)

    private val cache = LruCache<Int, Thumbnail>(128)
    private val decoding = Semaphore(2)

    suspend fun load(layerId: Int): ImageBitmap? {
        cache.get(layerId)?.let { return it.image }
        return decoding.withPermit {
            cache.get(layerId)?.let { return@withPermit it.image }
            val thumbnail = try {
                withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    document.renderLayerThumbnail(layerId, 96, context::ensureActive)?.let { raster ->
                        Bitmap.createBitmap(raster.argb, raster.width, raster.height, Bitmap.Config.ARGB_8888).asImageBitmap()
                    }
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                return@withPermit null
            } catch (_: OutOfMemoryError) {
                currentCoroutineContext().ensureActive()
                cache.evictAll()
                return@withPermit null
            }
            cache.put(layerId, Thumbnail(thumbnail))
            thumbnail
        }
    }
}

@Composable
internal fun PsdLayerThumbnail(thumbnails: PsdLayerThumbnails, layerId: Int, modifier: Modifier,
    fallback: @Composable () -> Unit) {
    var image by remember(thumbnails, layerId) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(thumbnails, layerId) { image = thumbnails.load(layerId) }
    val bitmap = image
    Box(modifier, contentAlignment = Alignment.Center) {
        if (bitmap == null) {
            fallback()
        } else {
            val light = MaterialTheme.colorScheme.surfaceContainerLow
            val dark = MaterialTheme.colorScheme.surfaceVariant
            Canvas(Modifier.matchParentSize()) {
                drawRect(light)
                val tile = 4.dp.toPx()
                val columns = ceil(size.width / tile).toInt()
                val rows = ceil(size.height / tile).toInt()
                for (y in 0 until rows) for (x in (y and 1) until columns step 2) {
                    val left = x * tile
                    val top = y * tile
                    drawRect(dark, Offset(left, top), Size(minOf(tile, size.width - left), minOf(tile, size.height - top)))
                }
            }
            Image(bitmap, contentDescription = null, modifier = Modifier.fillMaxSize())
        }
    }
}
