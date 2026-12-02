package com.lunaexplorer.app.ui

import com.lunaexplorer.core.PsdDocument
import com.lunaexplorer.core.PsdLayer
import java.io.IOException
import java.io.OutputStream

internal fun writePsdPng(document: PsdDocument, layers: List<PsdLayer>, approximate: Boolean,
    output: OutputStream, checkCancelled: () -> Unit) {
    val width = document.width
    val layered = approximate || layers != document.layers
    val layerPasses = if (layered) maxOf(1, layers.count { it.visible }) * 6 else 1
    val budget = minOf(512 * 1024, 24_000_000 / layerPasses)
    writePhotoPng(width, document.height, output, readRows = { first, count ->
        val columns = minOf(width, maxOf(1, budget / count))
        if (columns == width) {
            document.renderRegion(0, first, width, count, layers, checkCancelled = checkCancelled)?.argb
                ?: throw IOException("Full-resolution preview unavailable")
        } else {
            val pixels = IntArray(width * count)
            for (left in 0 until width step columns) {
                checkCancelled()
                val length = minOf(columns, width - left)
                val tile = document.renderRegion(left, first, length, count, layers, checkCancelled = checkCancelled)
                    ?: throw IOException("Full-resolution preview unavailable")
                for (row in 0 until count) {
                    tile.argb.copyInto(pixels, row * width + left, row * length, (row + 1) * length)
                }
            }
            pixels
        }
    }, checkCancelled = checkCancelled, stripPixelBudget = budget)
}
