package com.lunaexplorer.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.lunaexplorer.app.storage.pdfworker.PDF_READER
import com.lunaexplorer.app.storage.pdfworker.PDF_THUMBNAIL
import com.lunaexplorer.app.storage.pdfworker.PdfWorkerBackend
import com.lunaexplorer.app.storage.pdfworker.PdfWorkerConnection
import com.lunaexplorer.app.storage.pdfworker.openPdfWorker
import com.lunaexplorer.app.storage.pdfworker.readPdfBitmap
import com.lunaexplorer.app.storage.pdfworker.readPdfString
import com.lunaexplorer.app.storage.pdfworker.writePdfBitmap
import com.lunaexplorer.app.storage.pdfworker.writePdfString
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val INFO = 1
private const val RENDER = 2
private const val TILE = 3
private const val FIND = 4
private const val SELECT = 5
internal const val PDF_OPEN_SECURITY_ERROR = "This PDF requires a password or cannot be opened by this device’s PDF renderer."

internal suspend fun openWorkerPdfReader(context: Context, source: ParcelFileDescriptor): PdfReader {
    val worker = openPdfWorker(context, PDF_READER, source)
    try {
        val coroutine = currentCoroutineContext()
        return worker.call(INFO, checkActive = coroutine::ensureActive, read = {
            val canFind = it.readBoolean()
            val pages = it.readPdfList { IntSize(readInt(), readInt()) }
            require(pages.isNotEmpty() && pages.all { page -> page.width > 0 && page.height > 0 }) {
                "This PDF has invalid page sizes."
            }
            WorkerPdfReader(worker, pages, canFind)
        })
    } catch (error: Throwable) {
        worker.close()
        throw error
    }
}

private class WorkerPdfReader(
    private val worker: PdfWorkerConnection,
    override val pageSizes: List<IntSize>,
    override val canFindText: Boolean,
) : PdfReader {
    override fun render(index: Int, checkActive: () -> Unit): PdfPageFrame =
        worker.call(RENDER, checkActive = checkActive, write = { it.writeInt(index) }, read = { input ->
            val width = input.readInt()
            val height = input.readInt()
            val text = input.readOptionalText()
            val failure = input.readOptionalText()
            val bitmap = input.readPdfBitmap()
            PdfPageFrame(bitmap.asImageBitmap(), width, height, text, failure, text?.let(::pdfTextChunks).orEmpty())
        })

    override fun renderTile(index: Int, source: IntSize, region: IntRect, sample: Int, checkActive: () -> Unit): ImageBitmap =
        worker.call(TILE, checkActive = checkActive, write = {
            it.writeInt(index)
            it.writeInt(source.width)
            it.writeInt(source.height)
            it.writeInt(region.left)
            it.writeInt(region.top)
            it.writeInt(region.right)
            it.writeInt(region.bottom)
            it.writeInt(sample)
        }, read = { it.readPdfBitmap().asImageBitmap() })

    override fun findOnPage(index: Int, query: String, checkActive: () -> Unit): List<PdfFindMatch> =
        worker.call(FIND, checkActive = checkActive, write = { it.writeInt(index); it.writePdfString(query) }, read = {
            it.readPdfList { PdfFindMatch(index, readPdfList { readRect() }) }
        })

    override fun select(index: Int, request: PdfSelectionRequest, checkActive: () -> Unit): PdfTextSelection? =
        worker.call(SELECT, checkActive = checkActive, write = {
            it.writeInt(index)
            it.writeBoundary(request.start)
            it.writeBoundary(request.end)
            it.writeLong(request.serial)
        }, read = {
            if (!it.readBoolean()) null
            else PdfTextSelection(it.readPdfString(), it.readPdfList { readRect() }, it.readBoundary(), it.readBoundary())
        })

    override fun close() = worker.close()
}

internal fun openPdfWorkerReader(source: ParcelFileDescriptor, checkActive: () -> Unit = {}): PdfWorkerBackend {
    val reader = try { PdfReadingFile(source, checkActive) }
    catch (error: SecurityException) { throw IOException(PDF_OPEN_SECURITY_ERROR, error) }
    return object : PdfWorkerBackend {
        override fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
            resource: ParcelFileDescriptor?): (DataOutputStream) -> Unit = when (command) {
            INFO -> { output ->
                output.writeBoolean(reader.canFindText)
                output.writeInt(reader.pageCount)
                for (size in reader.pageSizes) {
                    checkActive()
                    output.writeInt(size.width)
                    output.writeInt(size.height)
                }
            }
            RENDER -> {
                val index = input.readInt()
                val frame = reader.render(index, checkActive)
                val bitmap = frame.image.asAndroidBitmap()
                val render: (DataOutputStream) -> Unit = { output ->
                    try {
                        output.writeInt(frame.width)
                        output.writeInt(frame.height)
                        output.writeOptionalText(frame.text)
                        output.writeOptionalText(frame.textFailure)
                        output.writePdfBitmap(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
                render
            }
            TILE -> {
                val index = input.readInt()
                val size = IntSize(input.readInt(), input.readInt())
                val region = IntRect(input.readInt(), input.readInt(), input.readInt(), input.readInt())
                val sample = input.readInt()
                require(size.width > 0 && size.height > 0 && region.width > 0 && region.height > 0 && sample > 0)
                val bitmap = reader.renderTile(index, size, region, sample, checkActive).asAndroidBitmap()
                val render: (DataOutputStream) -> Unit = { output ->
                    try { output.writePdfBitmap(bitmap) } finally { bitmap.recycle() }
                }
                render
            }
            FIND -> {
                val index = input.readInt()
                val query = input.readPdfString()
                val matches = reader.findOnPage(index, query, checkActive)
                val find: (DataOutputStream) -> Unit = { output ->
                    output.writeInt(matches.size)
                    for (match in matches) {
                        checkActive()
                        output.writeRects(match.bounds)
                    }
                }
                find
            }
            SELECT -> {
                val index = input.readInt()
                val selection = PdfSelectionRequest(input.readBoundary(), input.readBoundary(), input.readLong())
                val result = reader.select(index, selection, checkActive)
                val select: (DataOutputStream) -> Unit = { output ->
                    output.writeBoolean(result != null)
                    if (result != null) {
                        output.writePdfString(result.text)
                        output.writeRects(result.bounds)
                        output.writeBoundary(result.start)
                        output.writeBoundary(result.end)
                    }
                }
                select
            }
            else -> error("Unknown PDF reader request")
        }

        override fun close() = reader.close()
    }
}

internal suspend fun renderWorkerPdfThumbnail(
    context: Context, source: ParcelFileDescriptor, sizePx: Int, checkActive: () -> Unit,
): Bitmap? = openPdfWorker(context, PDF_THUMBNAIL, source).use { worker ->
    worker.call(RENDER, checkActive = checkActive, write = { it.writeInt(sizePx) }, read = {
        if (it.readBoolean()) it.readPdfBitmap() else null
    })
}

internal fun openPdfWorkerThumbnail(source: ParcelFileDescriptor): PdfWorkerBackend {
    val renderer = try { PdfRenderer(source) } catch (error: Throwable) { source.close(); throw error }
    return object : PdfWorkerBackend {
        override fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
            resource: ParcelFileDescriptor?): (DataOutputStream) -> Unit {
            require(command == RENDER)
            val size = input.readInt()
            require(size > 0)
            checkActive()
            val bitmap = if (renderer.pageCount == 0) null else renderer.openPage(0).use { page ->
                val scale = (size.toFloat() / maxOf(page.width, page.height, 1)).coerceAtMost(1f)
                val rendered = Bitmap.createBitmap(
                    (page.width * scale).toInt().coerceAtLeast(1),
                    (page.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                try {
                    rendered.eraseColor(Color.WHITE)
                    page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    checkActive()
                    rendered
                } catch (error: Throwable) {
                    rendered.recycle()
                    throw error
                }
            }
            return { output ->
                try {
                    output.writeBoolean(bitmap != null)
                    if (bitmap != null) output.writePdfBitmap(bitmap)
                } finally {
                    bitmap?.recycle()
                }
            }
        }

        override fun close() = renderer.close()
    }
}

private inline fun <T> DataInputStream.readPdfList(read: DataInputStream.() -> T): List<T> {
    val count = readInt()
    require(count in 0..1_000_000) { "Invalid PDF worker response." }
    return buildList {
        repeat(count) { add(read(this@readPdfList)) }
    }
}

private fun DataOutputStream.writeOptionalText(text: String?) {
    writeBoolean(text != null)
    if (text != null) writePdfString(text)
}

private fun DataInputStream.readOptionalText(): String? = if (readBoolean()) readPdfString() else null

private fun DataOutputStream.writeRects(rects: List<Rect>) {
    writeInt(rects.size)
    for (rect in rects) {
        writeFloat(rect.left)
        writeFloat(rect.top)
        writeFloat(rect.right)
        writeFloat(rect.bottom)
    }
}

private fun DataInputStream.readRect() = Rect(readFloat(), readFloat(), readFloat(), readFloat())

private fun DataOutputStream.writeBoundary(boundary: PdfTextBoundary) {
    writeInt(boundary.index)
    writeBoolean(boundary.rtl)
    val point = boundary.point
    writeBoolean(point != null)
    if (point != null) {
        writeFloat(point.x)
        writeFloat(point.y)
    }
}

private fun DataInputStream.readBoundary(): PdfTextBoundary {
    val index = readInt()
    val rtl = readBoolean()
    val point = if (readBoolean()) Offset(readFloat(), readFloat()) else null
    return PdfTextBoundary(index, point, rtl)
}
