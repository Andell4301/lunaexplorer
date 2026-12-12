package com.lunaexplorer.app.storage.pdfworker

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFPage
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.VirtualIndexContentFailure
import com.lunaexplorer.app.storage.renderPdfRegion
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

internal const val PDF_INDEX_MAX_BYTES = 32 * 1024 * 1024
internal const val INDEX_TEXT_LIMIT_ERROR = "Document text exceeds the indexing limit"
private const val INDEX_OPEN = 1
private const val INDEX_PAGE = 2
private const val INDEX_TRANSFER_CHUNK = 64 * 1024
private const val INDEX_MAX_OCR_PAGES = 256
private const val INDEX_OCR_LIMIT_ERROR = "PDF exceeds the $INDEX_MAX_OCR_PAGES-page OCR limit"
private const val INDEX_PASSWORD_ERROR = "PDF requires a password"
private const val INDEX_COPY_ERROR = "PDF restricts text copying"

internal suspend fun <T> withPdfIndex(
    context: Context, ocr: Boolean, checkActive: () -> Unit,
    load: suspend () -> ByteArray, read: (PdfIndexReader) -> T,
): T = openPdfWorker(context, PDF_INDEX).use { connection ->
    val pages = indexRequest {
        val bytes = load()
        try {
            connection.call(INDEX_OPEN, checkActive = checkActive, write = { output ->
                output.writeBoolean(ocr)
                output.writeInt(bytes.size)
                for (offset in bytes.indices step INDEX_TRANSFER_CHUNK) {
                    checkActive()
                    output.write(bytes, offset, minOf(INDEX_TRANSFER_CHUNK, bytes.size - offset))
                }
            }, read = DataInputStream::readInt)
        } finally { bytes.fill(0) }
    }
    read(PdfIndexReader(connection, pages))
}

internal class PdfIndexReader(private val connection: PdfWorkerConnection, val pages: Int) {
    fun page(index: Int, remaining: Int, checkActive: () -> Unit, recognize: (Bitmap) -> String): String =
        indexRequest {
            connection.call(INDEX_PAGE, checkActive = checkActive, write = {
                it.writeInt(index)
                it.writeInt(remaining)
            }, read = {
                if (it.readBoolean()) {
                    val bitmap = it.readPdfBitmap()
                    try { recognize(bitmap) } finally { bitmap.recycle() }
                } else it.readPdfString()
            })
        }
}

private inline fun <T> indexRequest(block: () -> T): T = try {
    block()
} catch (error: IOException) {
    when (val message = error.message ?: throw error) {
        INDEX_PASSWORD_ERROR, INDEX_COPY_ERROR, INDEX_OCR_LIMIT_ERROR, INDEX_TEXT_LIMIT_ERROR ->
            throw VirtualIndexContentFailure(message)
        else -> throw error
    }
}

internal fun createPdfIndexBackend(
    source: ParcelFileDescriptor?, checkActive: () -> Unit,
): PdfWorkerBackend {
    require(source == null)
    checkActive()
    return PdfIndexBackend()
}

private class PdfIndexBackend : PdfWorkerBackend {
    private var document: Document? = null
    private var bytes: ByteArray? = null
    private var ocr = false
    private var recognized = 0

    override fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
        resource: ParcelFileDescriptor?): (DataOutputStream) -> Unit = when (command) {
        INDEX_OPEN -> open(input, checkActive)
        INDEX_PAGE -> page(input, checkActive)
        else -> throw IOException("Unknown PDF index request.")
    }

    private fun open(input: DataInputStream, checkActive: () -> Unit): (DataOutputStream) -> Unit {
        check(document == null)
        ocr = input.readBoolean()
        val length = input.readInt()
        require(length in 0..PDF_INDEX_MAX_BYTES)
        val source = ByteArray(length)
        try {
            input.readFully(source)
            checkActive()
            val opened = Document.openDocument(source, "application/pdf")
            try {
                if (opened.needsPassword()) throw IOException(INDEX_PASSWORD_ERROR)
                if (!opened.hasPermission(Document.PERMISSION_COPY)) throw IOException(INDEX_COPY_ERROR)
                val pages = opened.countPages()
                document = opened
                bytes = source
                return { it.writeInt(pages) }
            } catch (failure: Throwable) {
                opened.destroy()
                throw failure
            }
        } catch (failure: Throwable) {
            source.fill(0)
            throw failure
        }
    }

    private fun page(input: DataInputStream, checkActive: () -> Unit): (DataOutputStream) -> Unit {
        val index = input.readInt()
        val remaining = input.readInt()
        val page = checkNotNull(document).loadPage(index)
        try {
            val pdfPage = page as PDFPage
            val text = pdfPage.toStructuredText()
            val value = try { text.asText().orEmpty() } finally { text.destroy() }
            checkActive()
            if (!ocr || value.isNotBlank()) {
                val indexed = if (ocr) "" else value
                if (indexed.length > remaining) throw IOException(INDEX_TEXT_LIMIT_ERROR)
                return { output ->
                    output.writeBoolean(false)
                    output.writePdfString(indexed)
                }
            }
            if (recognized++ >= INDEX_MAX_OCR_PAGES) throw IOException(INDEX_OCR_LIMIT_ERROR)
            val bitmap = pdfPage.renderPdfRegion(PdfEditBounds(0f, 0f, 1f, 1f), 2400, checkActive)
            return { output ->
                try {
                    output.writeBoolean(true)
                    output.writePdfBitmap(bitmap)
                } finally { bitmap.recycle() }
            }
        } finally { page.destroy() }
    }

    override fun close() {
        try { document?.destroy() } finally { bytes?.fill(0) }
    }
}
