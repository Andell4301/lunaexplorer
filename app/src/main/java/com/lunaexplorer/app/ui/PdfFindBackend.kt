package com.lunaexplorer.app.ui

import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresExtension
import androidx.compose.ui.geometry.Rect
import java.io.Closeable

internal data class PdfFindMatch(val page: Int, val bounds: List<Rect>)

private const val PDF_FIND_EXTENSION = 13

@get:ChecksSdkIntAtLeast(extension = Build.VERSION_CODES.S, api = PDF_FIND_EXTENSION)
internal val hasPdfFindBackport: Boolean get() =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= PDF_FIND_EXTENSION

@RequiresApi(35)
internal fun findPdfText(page: PdfRenderer.Page, index: Int, query: String): List<PdfFindMatch> {
    val pageBounds = Rect(0f, 0f, page.width.toFloat(), page.height.toFloat())
    return page.searchText(query).map { findMatch(index, it.bounds, pageBounds) }
}

internal interface PdfFindBackport : Closeable {
    fun find(index: Int, query: String): List<PdfFindMatch>
}

@RequiresExtension(extension = Build.VERSION_CODES.S, version = PDF_FIND_EXTENSION)
internal fun openPdfFindBackport(descriptor: ParcelFileDescriptor): PdfFindBackport {
    // Both renderers own their descriptors, including when the source is an anonymous vault file.
    val duplicate = descriptor.dup()
    val renderer = try { PdfRendererPreV(duplicate) }
    catch (error: Throwable) { duplicate.close(); throw error }
    return object : PdfFindBackport {
        override fun find(index: Int, query: String): List<PdfFindMatch> =
            renderer.openPage(index).use { page ->
                val pageBounds = Rect(0f, 0f, page.width.toFloat(), page.height.toFloat())
                page.searchText(query).map { findMatch(index, it.bounds, pageBounds) }
            }

        override fun close() {
            val owned: AutoCloseable = renderer
            owned.close()
        }
    }
}

private fun findMatch(page: Int, platformBounds: List<RectF>, pageBounds: Rect): PdfFindMatch {
    val bounds = platformBounds.mapNotNull { rect ->
        if (!rect.left.isFinite() || !rect.top.isFinite() || !rect.right.isFinite() || !rect.bottom.isFinite() ||
            rect.isEmpty) null
        else Rect(rect.left, rect.top, rect.right, rect.bottom).intersect(pageBounds).takeUnless { it.isEmpty }
    }
    return PdfFindMatch(page, bounds)
}
