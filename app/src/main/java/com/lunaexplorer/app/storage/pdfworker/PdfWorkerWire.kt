package com.lunaexplorer.app.storage.pdfworker

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlinx.coroutines.CancellationException

internal const val PDF_READER = 1
internal const val PDF_THUMBNAIL = 2
internal const val PDF_EDITOR = 3
internal const val PDF_MERGER = 4
internal const val PDF_INDEX = 5
internal const val PDF_ERROR_CODE = "code"
internal const val PDF_ERROR_MESSAGE = "message"
internal const val PDF_PASSWORD_REQUIRED = 2
internal const val PDF_PASSWORD_INCORRECT = 3

private const val MAX_PDF_STRING_BYTES = 32 * 1024 * 1024
private const val MAX_PDF_BITMAP_PIXELS = 12_000_000L
private const val PDF_STREAM_BUFFER = 64 * 1024

internal interface PdfWorkerBackend : Closeable {
    fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
        resource: ParcelFileDescriptor? = null): (DataOutputStream) -> Unit
}

internal fun ParcelFileDescriptor.pdfInput(checkActive: () -> Unit): DataInputStream {
    val poll = arrayOf(StructPollfd().apply {
        fd = fileDescriptor
        events = OsConstants.POLLIN.toShort()
    })
    val raw = object : FileInputStream(fileDescriptor) {
        override fun read(): Int {
            waitForInput()
            return super.read()
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            waitForInput()
            return super.read(bytes, offset, length)
        }

        private fun waitForInput() {
            do {
                checkActive()
            } while (Os.poll(poll, 200) == 0)
        }
    }
    return DataInputStream(BufferedInputStream(raw, PDF_STREAM_BUFFER))
}

internal fun ParcelFileDescriptor.pdfOutput(): DataOutputStream =
    DataOutputStream(BufferedOutputStream(FileOutputStream(fileDescriptor), PDF_STREAM_BUFFER))

internal fun ParcelFileDescriptor.checkPdfPeer() {
    val poll = StructPollfd().apply { fd = fileDescriptor }
    Os.poll(arrayOf(poll), 0)
    if (poll.revents.toInt() and (OsConstants.POLLHUP or OsConstants.POLLERR or OsConstants.POLLNVAL) != 0) {
        throw CancellationException("The PDF request was closed.")
    }
}

internal fun DataOutputStream.writePdfString(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    try {
        require(bytes.size <= MAX_PDF_STRING_BYTES) { "The PDF data is too large." }
        writeInt(bytes.size)
        write(bytes)
    } finally {
        bytes.fill(0)
    }
}

internal fun DataInputStream.readPdfString(): String {
    val size = readInt()
    require(size in 0..MAX_PDF_STRING_BYTES) { "The PDF data is too large." }
    val bytes = ByteArray(size)
    try {
        readFully(bytes)
        return bytes.toString(Charsets.UTF_8)
    } finally {
        bytes.fill(0)
    }
}

internal fun DataOutputStream.writePdfBitmap(bitmap: Bitmap) {
    val width = bitmap.width
    val height = bitmap.height
    checkPdfBitmapSize(width, height)
    writeInt(width)
    writeInt(height)
    pdfBitmapStrips(width, height) { y, rows, pixels, bytes, buffer ->
        val count = width * rows
        bitmap.getPixels(pixels, 0, width, 0, y, width, rows)
        buffer.put(pixels, 0, count)
        write(bytes, 0, count * 4)
    }
}

internal fun DataInputStream.readPdfBitmap(): Bitmap {
    val width = readInt()
    val height = readInt()
    checkPdfBitmapSize(width, height)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        pdfBitmapStrips(width, height) { y, rows, pixels, bytes, buffer ->
            val count = width * rows
            readFully(bytes, 0, count * 4)
            buffer.get(pixels, 0, count)
            bitmap.setPixels(pixels, 0, width, 0, y, width, rows)
        }
        return bitmap
    } catch (error: Throwable) {
        bitmap.recycle()
        throw error
    }
}

private fun checkPdfBitmapSize(width: Int, height: Int) {
    require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= MAX_PDF_BITMAP_PIXELS) {
        "The PDF image is too large."
    }
}

private inline fun pdfBitmapStrips(width: Int, height: Int,
    transfer: (Int, Int, IntArray, ByteArray, IntBuffer) -> Unit) {
    val rowsPerStrip = (PDF_STREAM_BUFFER / (4 * width)).coerceAtLeast(1).coerceAtMost(height)
    val pixels = IntArray(width * rowsPerStrip)
    val bytes = ByteArray(pixels.size * 4)
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    try {
        for (y in 0 until height step rowsPerStrip) {
            buffer.clear()
            transfer(y, minOf(rowsPerStrip, height - y), pixels, bytes, buffer)
        }
    } finally {
        pixels.fill(0)
        bytes.fill(0)
    }
}
