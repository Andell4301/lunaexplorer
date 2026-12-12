package com.lunaexplorer.app.storage.pdfworker

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import com.lunaexplorer.app.storage.PdfDocumentDetails
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditDocument
import com.lunaexplorer.app.storage.PdfEditFile
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditMarkChanges
import com.lunaexplorer.app.storage.PdfEditOutput
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfEditPoint
import com.lunaexplorer.app.storage.PdfEditReader
import com.lunaexplorer.app.storage.PdfEditTextSelection
import com.lunaexplorer.app.storage.PdfMergeWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

private const val EDITOR_INFO = 1
private const val EDITOR_DETAILS = 2
private const val EDITOR_RENDER = 3
private const val EDITOR_PREVIEW = 4
private const val EDITOR_SELECT_TEXT = 5
private const val EDITOR_SAVE = 6
private const val MERGER_APPEND = 1
private const val MERGER_SAVE = 2

private val editorJson = Json { allowStructuredMapKeys = true }

internal inline fun <reified T> DataOutputStream.writeEditorData(value: T) = writePdfString(editorJson.encodeToString(value))
internal inline fun <reified T> DataInputStream.readEditorData(): T = editorJson.decodeFromString(readPdfString())

internal class WorkerPdfEditReader private constructor(private val connection: PdfWorkerConnection,
    override val info: PdfEditDocument, override val canCopyText: Boolean) : PdfEditReader {
    override fun documentDetails(checkActive: () -> Unit): PdfDocumentDetails =
        connection.call(EDITOR_DETAILS, checkActive = checkActive, read = { it.readEditorData() })

    override fun renderRegion(page: Int, region: PdfEditBounds, maxSide: Int, checkActive: () -> Unit): Bitmap =
        connection.call(EDITOR_RENDER, checkActive = checkActive, write = {
            it.writeInt(page)
            it.writeInt(maxSide)
            it.writeEditorData(region)
        }, read = DataInputStream::readPdfBitmap)

    override fun renderPreview(page: Int, maxSide: Int, removeAnnotations: Set<PdfEditItemKey>,
        annotationText: Map<PdfEditItemKey, String>, fields: Map<PdfEditItemKey, String>, region: PdfEditBounds?,
        replacedText: List<PdfEditAnnotation>, annotationProperties: Map<PdfEditItemKey, PdfEditMarkChanges>,
        checkActive: () -> Unit): Bitmap = connection.call(EDITOR_PREVIEW, checkActive = checkActive, write = {
        it.writeInt(page)
        it.writeInt(maxSide)
        it.writeEditorData(region)
        it.writeEditorData(PdfEditPlan(emptyList(), replacedText, removeAnnotations, annotationText, fields,
            annotationProperties = annotationProperties))
    }, read = DataInputStream::readPdfBitmap)

    override fun selectMarkupText(page: Int, start: PdfEditPoint, end: PdfEditPoint, word: Boolean,
        replacement: Boolean, checkActive: () -> Unit): PdfEditTextSelection? =
        connection.call(EDITOR_SELECT_TEXT, checkActive = checkActive, write = {
            it.writeInt(page)
            it.writeEditorData(start)
            it.writeEditorData(end)
            it.writeBoolean(word)
            it.writeBoolean(replacement)
        }, read = { it.readEditorData() })

    fun writeTo(output: PdfEditOutput, plan: PdfEditPlan, checkActive: () -> Unit) {
        connection.call(EDITOR_SAVE, output.descriptor, checkActive, write = {
            it.writeLong(output.maxBytes)
            it.writeEditorData(plan)
        }, read = {})
    }

    override fun close() = connection.close()

    companion object {
        suspend fun open(context: Context, source: ParcelFileDescriptor, password: String?): WorkerPdfEditReader {
            val connection = openPdfWorker(context, PDF_EDITOR, source, password)
            try {
                return connection.call(EDITOR_INFO, checkActive = currentCoroutineContext()::ensureActive, read = {
                    WorkerPdfEditReader(connection, it.readEditorData(), it.readBoolean())
                })
            } catch (error: Throwable) {
                connection.close()
                throw error
            }
        }
    }
}

internal fun createPdfEditorBackend(source: ParcelFileDescriptor, password: String?, checkActive: () -> Unit): PdfWorkerBackend =
    PdfEditorBackend(PdfEditFile(source, password, checkActive))

private class PdfEditorBackend(private val file: PdfEditFile) : PdfWorkerBackend {
    override fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
        resource: ParcelFileDescriptor?): (DataOutputStream) -> Unit = when (command) {
        EDITOR_INFO -> response { writeEditorData(file.info); writeBoolean(file.canCopyText) }
        EDITOR_DETAILS -> {
            val details = file.documentDetails(checkActive)
            response { writeEditorData(details) }
        }
        EDITOR_RENDER -> {
            val page = input.readInt()
            val maxSide = input.readInt()
            val region = input.readEditorData<PdfEditBounds>()
            bitmapResponse(file.renderRegion(page, region, maxSide, checkActive))
        }
        EDITOR_PREVIEW -> {
            val page = input.readInt()
            val maxSide = input.readInt()
            val region = input.readEditorData<PdfEditBounds?>()
            val changes = input.readEditorData<PdfEditPlan>()
            bitmapResponse(file.renderPreview(page, maxSide, changes.removeAnnotations, changes.annotationText,
                changes.fields, region, changes.annotations, changes.annotationProperties, checkActive))
        }
        EDITOR_SELECT_TEXT -> {
            val page = input.readInt()
            val start = input.readEditorData<PdfEditPoint>()
            val end = input.readEditorData<PdfEditPoint>()
            val selection = file.selectMarkupText(page, start, end, input.readBoolean(), input.readBoolean(), checkActive)
            response { writeEditorData(selection) }
        }
        EDITOR_SAVE -> {
            val output = PdfEditOutput(requireNotNull(resource), input.readLong())
            file.writeTo(output, input.readEditorData(), checkActive)
            response {}
        }
        else -> throw IllegalArgumentException("Unknown PDF edit request.")
    }

    override fun close() = file.close()
}

internal class WorkerPdfMerger(private val connection: PdfWorkerConnection) : AutoCloseable {
    fun append(source: ParcelFileDescriptor, checkActive: () -> Unit) {
        source.use { connection.call(MERGER_APPEND, it, checkActive, read = {}) }
    }

    fun writeTo(output: PdfEditOutput, checkActive: () -> Unit) {
        connection.call(MERGER_SAVE, output.descriptor, checkActive, write = { it.writeLong(output.maxBytes) }, read = {})
    }

    override fun close() = connection.close()
}

internal fun createPdfMergerBackend(): PdfWorkerBackend = PdfMergerBackend()

private class PdfMergerBackend : PdfWorkerBackend {
    private var checkRequest: () -> Unit = {}
    private val merger = PdfMergeWriter { checkRequest() }

    override fun request(command: Int, input: DataInputStream, checkActive: () -> Unit,
        resource: ParcelFileDescriptor?): (DataOutputStream) -> Unit {
        checkRequest = checkActive
        try {
            val descriptor = requireNotNull(resource)
            when (command) {
                MERGER_APPEND -> merger.append(ParcelFileDescriptor.dup(descriptor.fileDescriptor))
                MERGER_SAVE -> merger.writeTo(PdfEditOutput(descriptor, input.readLong()))
                else -> throw IllegalArgumentException("Unknown PDF merge request.")
            }
            return {}
        } finally { checkRequest = {} }
    }

    override fun close() = merger.close()
}

private inline fun response(crossinline write: DataOutputStream.() -> Unit): (DataOutputStream) -> Unit = { it.write() }

private fun bitmapResponse(bitmap: Bitmap): (DataOutputStream) -> Unit = response {
    try { writePdfBitmap(bitmap) } finally { bitmap.recycle() }
}
