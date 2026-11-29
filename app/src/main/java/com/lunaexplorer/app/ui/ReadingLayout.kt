package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import com.artifex.mupdf.fitz.Cookie
import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.DisplayListDevice
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.FileStream
import com.artifex.mupdf.fitz.Image
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Path
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Rect as FitzRect
import com.artifex.mupdf.fitz.Story
import com.artifex.mupdf.fitz.StructuredText
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import com.lunaexplorer.app.storage.ReadingDocument
import java.io.Closeable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class ReadingLink(val bounds: Rect, val target: String, val label: String)
internal data class ReadingFrame(val bitmap: Bitmap, val text: String, val links: List<ReadingLink>)
internal data class ReadingPosition(val section: Int, val page: Int, val y: Float)

internal class ReadingLayout private constructor(
    private val section: Int,
    private val document: Document?,
    private val stream: FileStream?,
    private val slide: DisplayList?,
    val pageSize: IntSize,
    val pageCount: Int,
) : Closeable {
    private var closed = false

    suspend fun render(index: Int, pixelWidth: Int): ReadingFrame = coroutineScope {
        val cookie = Cookie()
        val painting = async(Dispatchers.IO) {
            render(index, pixelWidth, cookie) { ensureActive() }
        }
        try {
            painting.await()
        } finally {
            if (!painting.isCompleted) cookie.abort()
            withContext(NonCancellable) { painting.join() }
            cookie.destroy()
        }
    }

    @Synchronized
    private fun render(index: Int, pixelWidth: Int, cookie: Cookie, checkActive: () -> Unit): ReadingFrame {
        checkActive()
        check(!closed)
        val width = pageSize.width.toFloat()
        val height = pageSize.height.toFloat()
        val scale = minOf(pixelWidth.coerceAtLeast(1) / width, 4096f / maxOf(width, height),
            sqrt(4_000_000f / (width * height)))
        val bitmap = Bitmap.createBitmap(ceil(width * scale).toInt().coerceAtLeast(1),
            ceil(height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val page = document?.loadPage(section, index)
            try {
                val device = AndroidDrawDevice(bitmap)
                try {
                    val matrix = Matrix(scale)
                    if (page != null) page.run(device, matrix, cookie) else slide!!.run(device, matrix, cookie)
                    device.close()
                } finally { device.destroy() }
                checkActive()
                val structured = page?.toStructuredText() ?: slide!!.toStructuredText()
                try {
                    val links = page?.links.orEmpty()
                    val localLinks = try {
                        links.mapNotNull { link ->
                            checkActive()
                            val bounds = link.bounds.toRect().intersect(Rect(0f, 0f, width, height))
                            if (bounds.isEmpty || !bounds.isFinite || link.isExternal || link.uri.startsWith("//")) return@mapNotNull null
                            val label = structured.copy(Point(bounds.left, bounds.center.y), Point(bounds.right, bounds.center.y)).trim()
                            ReadingLink(bounds, link.uri, label.ifEmpty { link.uri })
                        }
                    } finally { links.forEach { it.destroy() } }
                    return ReadingFrame(bitmap, structured.asText(), localLinks)
                } finally { structured.destroy() }
            } finally { page?.destroy() }
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    @Synchronized
    fun destination(link: ReadingLink): ReadingPosition? {
        check(!closed)
        val target = document?.resolveLinkDestination(link.target) ?: return null
        if (target.chapter < 0 || target.page < 0) return null
        return ReadingPosition(target.chapter, target.page, target.y.takeIf { it.isFinite() } ?: 0f)
    }

    @Synchronized
    fun select(index: Int, start: Offset, end: Offset, word: Boolean): PdfTextSelection? {
        check(!closed)
        val page = document?.loadPage(section, index)
        try {
            val text = page?.toStructuredText() ?: slide!!.toStructuredText()
            try {
                val from = Point(start.x, start.y)
                val to = Point(end.x, end.y)
                if (word) text.snapSelection(from, to, StructuredText.SELECT_WORDS)
                val selected = text.copy(from, to)
                if (selected.isBlank()) return null
                return PdfTextSelection(selected, text.highlight(from, to).map { it.toRect().toRect() },
                    PdfTextBoundary(point = Offset(from.x, from.y)), PdfTextBoundary(point = Offset(to.x, to.y)))
            } finally { text.destroy() }
        } finally { page?.destroy() }
    }

    @Synchronized
    fun copy(range: ReadingRange, checkActive: () -> Unit): String {
        check(!closed)
        require(range.first.page >= 0 && range.last.page < pageCount)
        return buildString {
            for (index in range.first.page..range.last.page) {
                checkActive()
                val (from, to) = range.points(index, pageSize)
                val page = document?.loadPage(section, index)
                try {
                    val structured = page?.toStructuredText() ?: slide!!.toStructuredText()
                    val part = try {
                        val a = Point(from.x, from.y)
                        val b = Point(to.x, to.y)
                        if (range.word) structured.snapSelection(a, b, StructuredText.SELECT_WORDS)
                        structured.copy(a, b)
                    } finally { structured.destroy() }
                    if (part.isNotEmpty()) {
                        require(length.toLong() + part.length + (if (isEmpty()) 0 else 1) <= 400_000) { "Select a smaller passage to copy." }
                        if (isNotEmpty()) append('\n')
                        append(part)
                    }
                } finally { page?.destroy() }
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { slide?.destroy(); document?.destroy() } finally { stream?.close() }
    }

    companion object {
        fun open(book: ReadingDocument, section: Int, width: Int, height: Int, textSize: Int,
            checkActive: () -> Unit): ReadingLayout {
            val slide = book.sections[section].slide
            if (slide != null) {
                val list = drawSlide(book, slide, textSize, checkActive)
                return ReadingLayout(section, null, null, list, IntSize(slide.width.roundToInt(), slide.height.roundToInt()), 1)
            }
            val stream = FileStream(book.readingPackage(section, checkActive), "r")
            var document: Document? = null
            try {
                document = Document.openDocument(stream, "application/epub+zip")
                check(document.countChapters() == book.sections.size) { "A chapter could not be read." }
                document.style(true, "")
                // Adjust the layout width as well as em so absolute sizes from publisher CSS scale too.
                val scale = 100f / textSize
                document.layout(width * scale, height * scale, 16f)
                checkActive()
                val count = document.countPages(section)
                require(count in 1..100_000) { "This section is too large to preview." }
                val page = document.loadPage(section, 0)
                val size = try { page.bounds.toSize() } finally { page.destroy() }
                return ReadingLayout(section, document, stream, null, size, count)
            } catch (error: Throwable) {
                try { document?.destroy() } finally { stream.close() }
                throw error
            }
        }
    }
}

private fun FitzRect.toRect(): Rect = Rect(x0, y0, x1, y1)
private fun FitzRect.toSize(): IntSize = IntSize((x1 - x0).roundToInt().coerceAtLeast(1), (y1 - y0).roundToInt().coerceAtLeast(1))

private fun drawSlide(book: ReadingDocument, slide: ReadingDocument.Slide, textSize: Int, checkActive: () -> Unit): DisplayList {
    val bounds = FitzRect(0f, 0f, slide.width, slide.height)
    val list = DisplayList(bounds)
    val pictures = SlidePictures(book, slide, checkActive)
    try {
        val device = DisplayListDevice(list)
        try {
            fun fill(path: Path, rgb: Int) = device.fillPath(path, false, Matrix(), ColorSpace.DeviceRGB,
                floatArrayOf((rgb shr 16 and 255) / 255f, (rgb shr 8 and 255) / 255f, (rgb and 255) / 255f), 1f, 0)
            val background = rectangle(bounds)
            try { fill(background, slide.background) } finally { background.destroy() }
            for (shape in slide.shapes) {
                checkActive()
                val box = FitzRect(shape.x, shape.y, shape.x + shape.width, shape.y + shape.height)
                val path = rectangle(box)
                try {
                    shape.fill?.let { fill(path, it) }
                    device.clipPath(path, false, Matrix())
                    try {
                        if (shape.image != null) {
                            pictures.draw(device, box, shape.image)
                        } else if (!shape.html.isNullOrEmpty()) {
                            val scale = textSize / 100f
                            val css = "body{padding:0;margin:0;font:24pt sans-serif;color:black}table{border-collapse:collapse}td{border:1pt solid #bbb;padding:.35em}"
                            val story = Story(shape.html, css, 24f)
                            try {
                                story.place(FitzRect(0f, 0f, shape.width / scale, 1_000_000f), FitzRect())
                                story.draw(device, Matrix(scale, 0f, 0f, scale, box.x0, box.y0))
                            } finally { story.destroy() }
                        }
                    } finally { device.popClip() }
                } finally { path.destroy() }
            }
            device.close()
        } finally { device.destroy() }
        return list
    } catch (error: Throwable) { list.destroy(); throw error }
    finally { pictures.close() }
}

private class SlidePictures(
    private val book: ReadingDocument,
    slide: ReadingDocument.Slide,
    private val checkActive: () -> Unit,
) : Closeable {
    private val images = mutableMapOf<String, Image?>()
    private val largestUse = mutableMapOf<String, Float>()
    private val maxScale = minOf(4096f / maxOf(slide.width, slide.height),
        sqrt(4_000_000f / (slide.width * slide.height)))
    private var retainedBytes = 0L

    init {
        for (shape in slide.shapes) {
            val path = shape.image ?: continue
            largestUse[path] = maxOf(largestUse[path] ?: 0f, shape.width, shape.height)
        }
    }

    fun draw(device: DisplayListDevice, box: FitzRect, path: String) {
        if (path !in images) images[path] = load(path)
        val image = images[path] ?: return
        val scale = minOf((box.x1 - box.x0) / image.width, (box.y1 - box.y0) / image.height)
        val width = image.width * scale
        val height = image.height * scale
        device.fillImage(image, Matrix(width, 0f, 0f, height,
            (box.x0 + box.x1 - width) / 2, (box.y0 + box.y1 - height) / 2), 1f, 0)
    }

    private fun load(path: String): Image? {
        if (!path.endsWith(".svg", ignoreCase = true)) {
            val bytes = book.image(path) ?: return null
            reserve(bytes.size.toLong())
            return try { Image(bytes) } catch (_: RuntimeException) { null }
        }
        val bytes = book.slideSvg(path, checkActive) ?: return null
        val svg = try { Document.openDocument(bytes, "image/svg+xml") } catch (_: RuntimeException) { return null }
        try {
            val page = svg.loadPage(0)
            try {
                val bounds = page.bounds
                val width = bounds.x1 - bounds.x0
                val height = bounds.y1 - bounds.y0
                if (width <= 0 || height <= 0 || !width.isFinite() || !height.isFinite()) return null
                val longest = (largestUse.getValue(path) * maxScale).coerceIn(1f, 4096f)
                val scale = minOf(longest / maxOf(width, height), sqrt(4_000_000.0 / (width.toDouble() * height)).toFloat())
                val pixels = ceil(width * scale).toLong().coerceAtLeast(1) * ceil(height * scale).toLong().coerceAtLeast(1)
                reserve(pixels * 4)
                checkActive()
                val pixmap = page.toPixmap(Matrix(scale), ColorSpace.DeviceRGB, true)
                return try { Image(pixmap) } finally { pixmap.destroy() }
            } finally { page.destroy() }
        } finally { svg.destroy() }
    }

    private fun reserve(bytes: Long) {
        retainedBytes += bytes
        require(retainedBytes <= 64L * 1024 * 1024) { "This slide is too large to preview." }
    }

    override fun close() {
        images.values.forEach { it?.destroy() }
    }
}

private fun rectangle(rect: FitzRect) = Path().apply {
    moveTo(rect.x0, rect.y0)
    lineTo(rect.x1, rect.y0)
    lineTo(rect.x1, rect.y1)
    lineTo(rect.x0, rect.y1)
    closePath()
}
