package com.lunaexplorer.app.storage.pdfworker

import android.content.Context
import android.os.ParcelFileDescriptor
import com.lunaexplorer.app.storage.NativePdfOcrTarget
import com.lunaexplorer.app.storage.PdfEditOutput
import com.lunaexplorer.app.storage.PdfOcrTarget
import com.lunaexplorer.app.storage.PdfOcrWord
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PDF_OCR_WRITER = 6

private const val OCR_PAGE_COUNT = 1
private const val OCR_NEEDS_TEXT = 2
private const val OCR_ADD_TEXT = 3
private const val OCR_SAVE = 4

internal class WorkerPdfOcrTarget private constructor(private val connection: PdfWorkerConnection,
    override val pageCount: Int) : PdfOcrTarget {
    override fun needsText(page: Int, checkActive: () -> Unit): Boolean =
        connection.call(OCR_NEEDS_TEXT, checkActive = checkActive, write = { it.writeInt(page) }, read = { it.readBoolean() })

    override fun addText(page: Int, words: List<PdfOcrWord>, checkActive: () -> Unit) {
        connection.call(OCR_ADD_TEXT, checkActive = checkActive, write = { it.writeInt(page); it.writeEditorData(words) }, read = {})
    }

    override fun writeTo(output: PdfEditOutput, checkActive: () -> Unit) {
        connection.call(OCR_SAVE, output.descriptor, checkActive, write = { it.writeLong(output.maxBytes) }, read = {})
    }

    override fun close() = connection.close()

    companion object {
        suspend fun open(context: Context, source: ParcelFileDescriptor, password: String?): WorkerPdfOcrTarget {
            val connection = openPdfWorker(context, PDF_OCR_WRITER, source, password)
            try {
                val pages = connection.call(OCR_PAGE_COUNT, checkActive = currentCoroutineContext()::ensureActive, read = { it.readInt() })
                return WorkerPdfOcrTarget(connection, pages)
            } catch (error: Throwable) {
                connection.close()
                throw error
            }
        }
    }
}

internal fun createPdfOcrWriterBackend(source: ParcelFileDescriptor, password: String?, checkActive: () -> Unit): PdfWorkerBackend =
    PdfOcrBackend(NativePdfOcrTarget(source, password, checkActive))

private class PdfOcrBackend(private val target: PdfOcrTarget) : PdfWorkerBackend {
    override fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
        resource: ParcelFileDescriptor?): (DataOutputStream) -> Unit = when (command) {
        OCR_PAGE_COUNT -> { output -> output.writeInt(target.pageCount) }
        OCR_NEEDS_TEXT -> {
            val needed = target.needsText(input.readInt(), checkActive)
            val response: (DataOutputStream) -> Unit = { it.writeBoolean(needed) }
            response
        }
        OCR_ADD_TEXT -> {
            target.addText(input.readInt(), input.readEditorData(), checkActive)
            noResponse
        }
        OCR_SAVE -> {
            target.writeTo(PdfEditOutput(requireNotNull(resource), input.readLong()), checkActive)
            noResponse
        }
        else -> throw IllegalArgumentException("Unknown PDF OCR request.")
    }

    override fun close() = target.close()
}

private val noResponse: (DataOutputStream) -> Unit = {}
