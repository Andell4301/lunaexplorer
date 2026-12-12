package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import androidx.annotation.Keep
import com.artifex.mupdf.fitz.Context
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.PDFWidget
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.SeekableInputOutputStream
import com.artifex.mupdf.fitz.SeekableInputStream
import com.artifex.mupdf.fitz.SeekableStream
import com.artifex.mupdf.fitz.StructuredText
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val EDIT_PDF_MIME = "application/pdf"
private val wholePage = PdfEditBounds(0f, 0f, 1f, 1f)

@Serializable
internal data class PdfEditTextSelection(val start: PdfEditPoint, val end: PdfEditPoint,
    val startHandle: PdfEditPoint, val endHandle: PdfEditPoint, val quads: List<PdfEditBounds>, val replacementText: String? = null)

private data class PdfMarkupText(val page: Int, val bounds: Rect, val text: StructuredText)

internal class PdfEditFile(private val source: ParcelFileDescriptor, private val password: String? = null,
    checkActive: () -> Unit = {}) : PdfEditReader {
    private val input = PdfEditInput(source, checkActive)
    private val pdf: PDFDocument
    private var markupText: PdfMarkupText? = null
    private var closed = false
    override val info: PdfEditDocument
    override val canCopyText: Boolean

    init {
        try {
            pdf = openEditablePdf(input, password, checkActive)
            try {
                val count = pdf.countPages()
                require(count > 0) { "This PDF has no pages." }
                val pages = List(count) { index ->
                    checkActive()
                    pdf.withPdfPage(index) { page -> page.editInfo(index, checkActive) }
                }
                val access = PdfEditingAccess.inspect(pdf, checkActive)
                info = PdfEditDocument(pages, access.annotate, access.assemble, access.fill, access.reason,
                    access.redact, access.flatten)
                canCopyText = pdf.hasPermission(Document.PERMISSION_COPY)
            } catch (error: Throwable) {
                pdf.destroy()
                throw error
            }
        } catch (error: Throwable) {
            source.close()
            if (error is Exception) checkActive()
            throw error
        } finally {
            input.checkActive = {}
        }
    }

    @Synchronized
    override fun documentDetails(checkActive: () -> Unit): PdfDocumentDetails {
        check(!closed) { "The PDF has been closed." }
        input.checkActive = checkActive
        try {
            checkActive()
            return pdf.readDocumentDetails(info.blockedReason == null, checkActive)
        } finally { input.checkActive = {} }
    }

    @Synchronized
    override fun renderRegion(page: Int, region: PdfEditBounds, maxSide: Int,
        checkActive: () -> Unit): Bitmap = pageOperation(page, checkActive) { pdfPage ->
        pdfPage.renderPdfRegion(region, maxSide, checkActive)
    }

    @Synchronized
    override fun renderPreview(page: Int, maxSide: Int,
        removeAnnotations: Set<PdfEditItemKey>, annotationText: Map<PdfEditItemKey, String>,
        fields: Map<PdfEditItemKey, String>, region: PdfEditBounds?, replacedText: List<PdfEditAnnotation>,
        annotationProperties: Map<PdfEditItemKey, PdfEditMarkChanges>, checkActive: () -> Unit): Bitmap {
        val removed = removeAnnotations.filter { it.page == page }
        val text = annotationText.entries.filter { it.key.page == page }
        val properties = annotationProperties.entries.filter { it.key.page == page && !it.value.isEmpty }
        val filled = fields.entries.groupBy { it.key.page }
        val clip = region ?: wholePage
        if (removed.isEmpty() && text.isEmpty() && properties.isEmpty() && filled.isEmpty() && replacedText.isEmpty()) {
            return renderRegion(page, clip, maxSide, checkActive)
        }
        check(!closed) { "The PDF has been closed." }
        require(page in info.pages.indices) { "Invalid PDF page." }
        require(info.canAnnotate || removed.isEmpty() && text.isEmpty() && properties.isEmpty()) { "This PDF restricts annotations." }
        require(info.canFillForms || filled.isEmpty()) { "This PDF restricts form filling." }
        require(replacedText.isEmpty() || info.canRedact && replacedText.all { it.page == page && it.kind == PdfEditKind.REPLACE_TEXT }) {
            "This PDF restricts changing page text."
        }
        val preview = openEditablePdf(PdfEditInput(source, checkActive), password, checkActive)
        try {
            for ((number, changes) in filled) {
                checkActive()
                preview.withPdfPage(number) { it.fillFields(changes, checkActive) }
            }
            return preview.withPdfPage(page) { pdfPage ->
                pdfPage.editExistingAnnotations(preview, removed, text, properties, checkActive)
                val size = info.pages[page]
                val replacements = replacedText.mapNotNull { mark ->
                    try {
                        mark to mark.replacementTextLayout(size.width, size.height, checkActive)
                    } catch (_: IllegalArgumentException) {
                        checkActive()
                        null
                    }
                }
                replacements.forEach { (mark) -> checkActive(); pdfPage.applyAreaRedaction(mark, checkActive) }
                pdfPage.writeReplacementText(preview, replacements, checkActive)
                pdfPage.update()
                pdfPage.renderPdfRegion(clip, maxSide, checkActive)
            }
        } catch (error: Exception) {
            checkActive()
            throw error
        } finally {
            preview.destroy()
        }
    }

    @Synchronized
    override fun selectMarkupText(page: Int, start: PdfEditPoint, end: PdfEditPoint, word: Boolean,
        replacement: Boolean, checkActive: () -> Unit): PdfEditTextSelection? {
        check(!closed) { "The PDF has been closed." }
        checkActive()
        val current = markupText?.takeIf { it.page == page } ?: pageOperation(page, checkActive) { native ->
            PdfMarkupText(page, native.bounds, native.toStructuredText()).also { ready ->
                markupText?.text?.destroy()
                markupText = ready
            }
        }
        val bounds = current.bounds
        val text = current.text
        val from = bounds.mapPoint(start)
        val to = bounds.mapPoint(end)
        val touched = Point(from)
        val handles = text.snapSelection(from, to, if (word) StructuredText.SELECT_WORDS else StructuredText.SELECT_CHARS)
            ?: return null
        var horizontal = true
        val quads = text.highlight(from, to).orEmpty().mapNotNull { quad ->
            checkActive()
            val rect = quad.toRect()
            if (word && (touched.x < rect.x0 - 6f || touched.x > rect.x1 + 6f ||
                    touched.y < rect.y0 - 6f || touched.y > rect.y1 + 6f)) return@mapNotNull null
            bounds.normalize(rect).takeIf { it.right > it.left && it.bottom > it.top }?.also {
                if (replacement && !quad.supportsTextReplacement()) horizontal = false
            }
        }
        val replacementText = if (replacement && horizontal && quads.supportsTextReplacement()) {
            if (canCopyText) text.copy(from, to).orEmpty().takeIf { it.length <= PDF_REPLACEMENT_MAX_CHARS } else ""
        } else null
        return if (quads.isEmpty()) null else PdfEditTextSelection(bounds.normalize(from), bounds.normalize(to),
            bounds.normalize(Point(handles.ll_x, handles.ll_y)), bounds.normalize(Point(handles.lr_x, handles.lr_y)), quads, replacementText)
    }

    @Synchronized
    fun writeTo(output: PdfEditOutput, plan: PdfEditPlan, checkActive: () -> Unit) {
        check(!closed) { "The PDF has been closed." }
        checkActive()
        writeEditedPdf(ParcelFileDescriptor.dup(source.fileDescriptor), output, plan, password, checkActive)
    }

    private fun <T> pageOperation(index: Int, checkActive: () -> Unit, action: (PDFPage) -> T): T {
        check(!closed) { "The PDF has been closed." }
        require(index in info.pages.indices) { "Invalid PDF page." }
        checkActive()
        input.checkActive = checkActive
        try {
            return pdf.withPdfPage(index, action)
        } catch (error: Exception) {
            checkActive()
            throw error
        } finally {
            input.checkActive = {}
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { markupText?.text?.destroy() }
        finally {
            try { pdf.destroy() }
            finally { source.close() }
        }
    }
}

internal fun PDFPage.renderPdfRegion(region: PdfEditBounds, maxSide: Int, checkActive: () -> Unit): Bitmap {
    val clip = bounds.mapRegion(region)
    val width = (clip.x1 - clip.x0).toDouble()
    val height = (clip.y1 - clip.y0).toDouble()
    val fit = minOf(maxSide.coerceAtLeast(1) / maxOf(width, height), sqrt(12_000_000 / (width * height)))
    require(fit.isFinite() && fit > 0) { "Invalid PDF render region." }
    val scale = fit.toFloat()
    val bitmap = Bitmap.createBitmap((width * fit).roundToInt().coerceAtLeast(1),
        (height * fit).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    try {
        val device = AndroidDrawDevice(bitmap)
        try {
            run(device, Matrix(scale, 0f, 0f, scale, -clip.x0 * scale, -clip.y0 * scale))
            device.close()
        } finally {
            device.destroy()
        }
        checkActive()
        return bitmap
    } catch (error: Throwable) {
        bitmap.recycle()
        throw error
    }
}

internal data class PdfEditingAccess(
    val annotate: Boolean,
    val assemble: Boolean,
    val fill: Boolean,
    val redact: Boolean,
    val flatten: Boolean,
    val reason: String?,
) {
    companion object {
        fun inspect(pdf: PDFDocument, checkActive: () -> Unit): PdfEditingAccess {
            val reason = when {
                pdf.hasDocumentCertification() || pdf.hasSignedWidget(checkActive) -> "This PDF is digitally signed."
                pdf.hasXFAForm() -> "This PDF uses an XFA form."
                pdf.wasRepaired() -> "This PDF required repair and can only be viewed."
                else -> null
            }
            val annotate = reason == null && pdf.hasPermission(Document.PERMISSION_ANNOTATE)
            val assemble = reason == null && pdf.hasPermission(Document.PERMISSION_ASSEMBLE)
            val fill = reason == null && pdf.hasPermission(Document.PERMISSION_FORM)
            val edit = reason == null && pdf.hasPermission(Document.PERMISSION_EDIT)
            return PdfEditingAccess(annotate, assemble, fill, annotate && edit, annotate && edit && fill,
                reason ?: "This PDF restricts editing.".takeUnless { annotate || assemble || fill })
        }
    }
}

private fun PDFDocument.hasDocumentCertification(): Boolean = trailer.usePdfObject { trailer ->
    trailer.get("Root").usePdfObject { root ->
        root.get("Perms").usePdfObject { permissions ->
            listOf("DocMDP", "UR3", "UR").any { key ->
                permissions.get(key).usePdfObject { signature ->
                    signature.get("ByteRange").usePdfObject { ranges -> ranges.isArray && ranges.size() >= 4 }
                }
            }
        }
    }
}

private fun PDFDocument.hasSignedWidget(checkActive: () -> Unit): Boolean {
    if (countSignatures() == 0) return false
    return (0 until countPages()).any { index ->
        checkActive()
        withPdfPage(index) { page ->
            val widgets = page.widgets.orEmpty()
            try { widgets.any { it.fieldType == PDFWidget.TYPE_SIGNATURE && it.isSigned } }
            finally { widgets.forEach(PDFWidget::destroy) }
        }
    }
}

@Keep
private object PdfEditQuietLog : Context.Log {
    override fun error(message: String) = Unit
    override fun warning(message: String) = Unit
}

internal fun openEditablePdf(source: SeekableInputStream, password: String?, checkActive: () -> Unit): PDFDocument {
    checkActive()
    Context.setLog(PdfEditQuietLog)
    val document = Document.openDocument(source, EDIT_PDF_MIME)
    try {
        val pdf = document as? PDFDocument ?: throw IllegalArgumentException("This file is not a PDF.")
        val needsPassword = pdf.needsPassword()
        if (needsPassword && password == null) throw PdfEditPasswordRequired(false)
        if (password != null && !pdf.isUnencryptedPDF && !pdf.authenticatePassword(password)) {
            throw PdfEditPasswordRequired(true)
        }
        pdf.disableJs()
        checkActive()
        return pdf
    } catch (error: Throwable) {
        document.destroy()
        throw error
    }
}

internal inline fun <T> PDFDocument.withPdfPage(index: Int, action: (PDFPage) -> T): T {
    val page = loadPage(index)
    try { return action(page as PDFPage) }
    finally { page.destroy() }
}

private fun PDFPage.editInfo(index: Int, checkActive: () -> Unit): PdfEditPageInfo {
    val crop = bounds
    val width = crop.x1 - crop.x0
    val height = crop.y1 - crop.y0
    require(width.isFinite() && height.isFinite() && width > 0f && height > 0f) { "Invalid PDF page size." }
    val rotation = pdfRotation()
    val annotations = annotations.orEmpty()
    val annotationInfo = try {
        annotations.mapIndexed { item, annotation ->
            checkActive()
            val kind = annotationKind(annotation)
            val readOnly = kind == null || annotation.pdfExternallyLocked()
            val contents = annotation.contents.orEmpty()
            val color = if (kind == PdfEditKind.FREE_TEXT) {
                annotation.defaultAppearance?.color?.takeIf { it.isNotEmpty() } ?: floatArrayOf(0f)
            } else annotation.color
            PdfEditExistingAnnotation(PdfEditItemKey(index, item), kind, crop.normalize(annotation.bounds),
                pdfColor(color), contents, readOnly, locked = annotation.lunaLocked(), groupId = annotation.lunaGroup(),
                opacity = annotation.opacity.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1f,
                comment = contents.takeIf { kind?.supportsMarkComment == true }.orEmpty(), canMove = !readOnly,
                textSize = if (!readOnly && kind == PdfEditKind.FREE_TEXT) annotation.freeTextSizeForRefit(rotation) else null,
                canRecolor = !readOnly && kind != null && annotation.canSetMarkColor(kind))
        }
    } finally {
        annotations.forEach(PDFAnnotation::destroy)
    }
    val fields = widgets.orEmpty()
    val fieldInfo = try {
        fields.mapIndexed { item, widget ->
            checkActive()
            val kind = widget.editFieldKind()
            PdfEditField(PdfEditItemKey(index, item), kind, crop.normalize(widget.bounds),
                widget.label.orEmpty().ifEmpty { widget.name.orEmpty() },
                widget.editFieldValue(kind), widget.options.orEmpty().toList(),
                widget.isReadOnly || kind == PdfEditFieldKind.OTHER, widget.isMultiline,
                button = when (kind) {
                    PdfEditFieldKind.CHECKBOX, PdfEditFieldKind.RADIO -> widget.readPdfButton()
                    else -> null
                },
                datePattern = if (kind == PdfEditFieldKind.TEXT) widget.readPdfDatePattern() else null)
        }
    } finally {
        fields.forEach(PDFWidget::destroy)
    }
    return PdfEditPageInfo(width, height, rotation, annotationInfo, fieldInfo)
}

internal fun PDFPage.pdfRotation(): Int = `object`.usePdfObject { page ->
    page.getInheritable("Rotate").usePdfObject { Math.floorMod(it.asInteger(), 360) }
}

internal inline fun <T> PDFObject.usePdfObject(action: (PDFObject) -> T): T {
    try { return action(this) }
    finally { if (this !== PDFObject.Null) destroy() }
}

// Fitz 1.28.5's object push consumes a reference still owned by its Java wrapper.
internal fun PDFObject.appendPdfObject(value: PDFObject) = put(size(), value)

// Fitz 1.28.5's addObject consumes its argument and returns the same Java wrapper.
internal fun PDFDocument.createIndirectPdfObject(value: PDFObject): PDFObject {
    val reference = createObject()
    try {
        reference.writeObject(value)
        return reference
    } catch (error: Throwable) {
        reference.destroy()
        throw error
    }
}

internal fun PDFWidget.editFieldKind(): PdfEditFieldKind = when {
    isText && isPassword || isChoice && fieldFlags and PDFWidget.CH_FIELD_IS_MULTI_SELECT != 0 -> PdfEditFieldKind.OTHER
    isCheckbox -> PdfEditFieldKind.CHECKBOX
    isRadioButton -> PdfEditFieldKind.RADIO
    isText -> PdfEditFieldKind.TEXT
    isChoice -> PdfEditFieldKind.CHOICE
    else -> PdfEditFieldKind.OTHER
}

internal fun PDFWidget.editFieldValue(kind: PdfEditFieldKind): String = when (kind) {
    PdfEditFieldKind.CHECKBOX, PdfEditFieldKind.RADIO -> `object`.usePdfObject { dictionary ->
        dictionary.get("AS").usePdfObject { it.asName().let { state -> state != null && state != "Off" }.toString() }
    }
    PdfEditFieldKind.TEXT, PdfEditFieldKind.CHOICE -> value.orEmpty()
    PdfEditFieldKind.OTHER -> ""
}

internal fun annotationKind(annotation: PDFAnnotation): PdfEditKind? = when (annotation.type) {
    PDFAnnotation.TYPE_INK -> PdfEditKind.INK
    PDFAnnotation.TYPE_HIGHLIGHT -> PdfEditKind.HIGHLIGHT
    PDFAnnotation.TYPE_UNDERLINE -> PdfEditKind.UNDERLINE
    PDFAnnotation.TYPE_STRIKE_OUT -> PdfEditKind.STRIKEOUT
    PDFAnnotation.TYPE_SQUIGGLY -> PdfEditKind.SQUIGGLY
    PDFAnnotation.TYPE_TEXT -> PdfEditKind.NOTE
    PDFAnnotation.TYPE_FREE_TEXT -> PdfEditKind.FREE_TEXT
    PDFAnnotation.TYPE_SQUARE -> PdfEditKind.RECTANGLE
    PDFAnnotation.TYPE_CIRCLE -> PdfEditKind.ELLIPSE
    PDFAnnotation.TYPE_LINE -> if (annotation.lineEndingStyles?.lastOrNull() == PDFAnnotation.LINE_ENDING_CLOSED_ARROW)
        PdfEditKind.ARROW else PdfEditKind.LINE
    PDFAnnotation.TYPE_REDACT -> PdfEditKind.REDACTION
    else -> null
}

private fun pdfColor(components: FloatArray?): Int {
    fun byte(value: Float): Int = (value.takeIf(Float::isFinite)?.coerceIn(0f, 1f)?.times(255f) ?: 0f).roundToInt()
    val rgb = when (components?.size) {
        1 -> IntArray(3) { byte(components[0]) }
        3 -> IntArray(3) { byte(components[it]) }
        4 -> IntArray(3) { byte((1f - components[it]) * (1f - components[3])) }
        else -> intArrayOf(255, 204, 0)
    }
    return (0xff shl 24) or (rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2]
}

internal fun Rect.mapRegion(region: PdfEditBounds): Rect {
    val first = mapPoint(PdfEditPoint(region.left, region.top))
    val last = mapPoint(PdfEditPoint(region.right, region.bottom))
    require(last.x > first.x && last.y > first.y) { "Select a non-empty area." }
    return Rect(first.x, first.y, last.x, last.y)
}

internal fun Rect.mapPoint(point: PdfEditPoint): Point {
    require(point.x in 0f..1f && point.y in 0f..1f) { "The edit is outside the page." }
    return Point(x0 + (x1 - x0) * point.x, y0 + (y1 - y0) * point.y)
}

private fun Rect.normalize(target: Point): PdfEditPoint {
    fun ratio(point: Float, min: Float, max: Float): Float =
        ((point - min) / (max - min)).takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
    return PdfEditPoint(ratio(target.x, x0, x1), ratio(target.y, y0, y1))
}

private fun Rect.normalize(target: Rect): PdfEditBounds {
    val first = normalize(Point(target.x0, target.y0))
    val last = normalize(Point(target.x1, target.y1))
    return PdfEditBounds(first.x, first.y, last.x, last.y)
}

@Keep
internal class PdfEditInput(descriptor: ParcelFileDescriptor, var checkActive: () -> Unit = {}) : SeekableInputStream {
    private val file = PdfEditCursor(descriptor)

    override fun read(buffer: ByteArray): Int {
        checkActive()
        return file.read(buffer)
    }

    override fun seek(offset: Long, whence: Int): Long {
        checkActive()
        return file.seek(offset, whence)
    }

    override fun position(): Long = file.position
}

@Keep
internal class PdfEditOutput(val descriptor: ParcelFileDescriptor, val maxBytes: Long = Long.MAX_VALUE) :
    SeekableInputOutputStream {
    private val file = PdfEditCursor(descriptor)
    internal var checkActive: () -> Unit = {}

    init { require(maxBytes > 0L) }

    override fun read(buffer: ByteArray): Int {
        checkActive()
        return file.read(buffer)
    }

    override fun seek(offset: Long, whence: Int): Long {
        checkActive()
        return file.seek(offset, whence)
    }

    override fun position(): Long = file.position

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        checkActive()
        if (file.position > maxBytes - length) throw IOException("The edited PDF is too large.")
        file.write(buffer, offset, length)
    }

    override fun truncate() {
        checkActive()
        if (file.position > maxBytes) throw IOException("The edited PDF is too large.")
        file.truncate()
    }
}

private class PdfEditCursor(descriptor: ParcelFileDescriptor) {
    private val fd = descriptor.fileDescriptor
    var position = 0L
        private set

    fun read(buffer: ByteArray): Int = io {
        if (buffer.isEmpty()) return@io 0
        val count = Os.pread(fd, buffer, 0, buffer.size, position)
        position += count
        if (count == 0) -1 else count
    }

    fun write(buffer: ByteArray, offset: Int, length: Int) = io {
        var start = offset
        var remaining = length
        while (remaining != 0) {
            val count = Os.pwrite(fd, buffer, start, remaining, position)
            if (count <= 0) throw IOException("Could not write the edited PDF.")
            position += count
            start += count
            remaining -= count
        }
    }

    fun seek(offset: Long, whence: Int): Long = io {
        val base = when (whence) {
            SeekableStream.SEEK_SET -> 0L
            SeekableStream.SEEK_CUR -> position
            SeekableStream.SEEK_END -> Os.fstat(fd).st_size
            else -> throw IOException("Invalid PDF seek.")
        }
        val target = try { Math.addExact(base, offset) }
        catch (_: ArithmeticException) { throw IOException("Invalid PDF seek.") }
        if (target < 0L) throw IOException("Invalid PDF seek.")
        position = target
        target
    }

    fun truncate() = io { Os.ftruncate(fd, position) }

    private inline fun <T> io(action: () -> T): T {
        try { return action() }
        catch (error: ErrnoException) { throw IOException("Could not access the PDF.", error) }
    }
}
