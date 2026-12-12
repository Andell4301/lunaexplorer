package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Font
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.SeekableStream
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.Closeable
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

@Serializable
internal data class PdfOcrWord(val text: String, val bounds: PdfEditBounds)
internal data class PdfOcrResult(val text: String, val words: List<PdfOcrWord>)

internal class PdfOcr(context: Context, isActive: (() -> Boolean)? = null) : Closeable {
    private val engine = if (isActive == null) TessBaseAPI() else TessBaseAPI { if (!isActive()) stopRecognition() }
    private var closed = false

    private fun stopRecognition() { engine.stop() }

    init {
        try {
            engine.setDebug(false)
            check(engine.init(installOcrModel(context).absolutePath, "eng", TessBaseAPI.OEM_LSTM_ONLY,
                mapOf("debug_file" to "/dev/null"))) { "Could not load the OCR language model." }
            engine.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
        } catch (error: Throwable) {
            engine.recycle()
            throw error
        }
    }

    @Synchronized
    fun recognizeImage(image: Bitmap, checkActive: () -> Unit, retrySparseText: Boolean = false): String {
        check(!closed) { "OCR has closed." }
        checkActive()
        engine.setVariable("user_defined_dpi", "300")
        fun read(): String {
            checkActive()
            engine.setImage(image)
            return try { engine.getUTF8Text().orEmpty().also { checkActive() } }
            finally { engine.clear() }
        }
        val text = read()
        if (!retrySparseText || text.isNotBlank()) return text
        val previousMode = engine.pageSegMode
        engine.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
        return try { read() } finally { engine.pageSegMode = previousMode }
    }

    @Synchronized
    fun recognize(file: PdfEditReader, page: Int, checkActive: () -> Unit = {}): PdfOcrResult {
        check(!closed) { "OCR has closed." }
        require(file.canCopyText) { "This PDF restricts text copying." }
        checkActive()
        val image = file.render(page, maxSide = 3200, checkActive = checkActive)
        try {
            engine.setImage(image)
            val dpi = (72f * image.width / file.info.pages[page].width).roundToInt().coerceIn(70, 2400)
            engine.setVariable("user_defined_dpi", dpi.toString())
            val text = engine.getUTF8Text().orEmpty()
            checkActive()
            if (text.isBlank()) return PdfOcrResult(text, emptyList())
            val words = buildList {
                val iterator = engine.resultIterator ?: return@buildList
                try {
                    iterator.begin()
                    val word = TessBaseAPI.PageIteratorLevel.RIL_WORD
                    do {
                        checkActive()
                        val value = iterator.getUTF8Text(word).orEmpty()
                        if (value.isBlank()) continue
                        val box = iterator.getBoundingBox(word) ?: continue
                        if (box.size < 4) continue
                        val bounds = PdfEditBounds(
                            box[0].coerceIn(0, image.width).toFloat() / image.width,
                            box[1].coerceIn(0, image.height).toFloat() / image.height,
                            box[2].coerceIn(0, image.width).toFloat() / image.width,
                            box[3].coerceIn(0, image.height).toFloat() / image.height,
                        )
                        if (bounds.right > bounds.left && bounds.bottom > bounds.top) add(PdfOcrWord(value, bounds))
                    } while (iterator.next(word))
                } finally {
                    iterator.delete()
                }
            }
            return PdfOcrResult(text, words)
        } finally {
            try { engine.clear() } finally { image.recycle() }
        }
    }

    @Synchronized
    fun writeSearchablePdf(target: PdfOcrTarget, reader: PdfEditReader, output: PdfEditOutput,
        checkActive: () -> Unit, onPage: (Int, Int) -> Unit,
    ) {
        check(!closed) { "OCR has closed." }
        checkActive()
        val pageCount = target.pageCount
        require(pageCount == reader.info.pages.size) { "The PDF has changed." }
        require(reader.canCopyText) { "This PDF restricts text copying or editing." }
        for (index in 0 until pageCount) {
            checkActive()
            onPage(index + 1, pageCount)
            if (!target.needsText(index, checkActive)) continue
            val words = recognize(reader, index, checkActive).words
            if (words.isNotEmpty()) target.addText(index, words, checkActive)
        }
        target.writeTo(output, checkActive)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        engine.recycle()
    }
}

internal interface PdfOcrTarget : Closeable {
    val pageCount: Int
    fun needsText(page: Int, checkActive: () -> Unit): Boolean
    fun addText(page: Int, words: List<PdfOcrWord>, checkActive: () -> Unit)
    fun writeTo(output: PdfEditOutput, checkActive: () -> Unit)
}

internal class NativePdfOcrTarget(private val source: ParcelFileDescriptor, private val password: String?,
    checkActive: () -> Unit) : PdfOcrTarget {
    private val input = PdfEditInput(source, checkActive)
    private val pdf: PDFDocument
    private val recognized = mutableListOf<Int>()
    private val helvetica = lazy { Font("Helvetica") }
    private var closed = false
    override val pageCount: Int

    init {
        try {
            pdf = openEditablePdf(input, password, checkActive)
            try {
                val access = PdfEditingAccess.inspect(pdf, checkActive)
                require(access.reason == null) { access.reason ?: "This PDF restricts editing." }
                require(pdf.hasPermission(Document.PERMISSION_EDIT) && pdf.hasPermission(Document.PERMISSION_COPY)) {
                    "This PDF restricts text copying or editing."
                }
                pageCount = pdf.countPages()
            } catch (error: Throwable) {
                pdf.destroy()
                throw error
            }
        } catch (error: Throwable) {
            source.close()
            throw error
        } finally { input.checkActive = {} }
    }

    private val font = lazy { pdf.newHelveticaResource() }

    override fun needsText(page: Int, checkActive: () -> Unit): Boolean = withActiveInput(checkActive) {
        pdf.withPdfPage(page) { !it.hasOcrText() }
    }

    override fun addText(page: Int, words: List<PdfOcrWord>, checkActive: () -> Unit) = withActiveInput(checkActive) {
        pdf.withPdfPage(page) { it.appendOcrText(pdf, font.value, helvetica.value, words, checkActive) }
        recognized += page
    }

    override fun writeTo(output: PdfEditOutput, checkActive: () -> Unit) = withActiveInput(checkActive) {
        require(recognized.isNotEmpty()) { "No new text was recognized." }
        verifyOcrOutput(pdf, output, password, pageCount, recognized, checkActive)
    }

    private fun <T> withActiveInput(checkActive: () -> Unit, action: () -> T): T {
        check(!closed) { "The PDF has been closed." }
        checkActive()
        input.checkActive = checkActive
        try {
            return action()
        } finally {
            input.checkActive = {}
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            try { if (font.isInitialized()) font.value.destroy() }
            finally { if (helvetica.isInitialized()) helvetica.value.destroy() }
        } finally {
            try { pdf.destroy() } finally { source.close() }
        }
    }
}

private val ocrInstallLock = Any()

private fun installOcrModel(context: Context): File = synchronized(ocrInstallLock) {
    val root = File(context.noBackupFilesDir, "pdf-ocr-v1")
    val folder = File(root, "tessdata")
    check(folder.isDirectory || folder.mkdirs()) { "Could not set up OCR storage." }
    val model = File(folder, "eng.traineddata")
    if (!model.isFile || model.length() == 0L) {
        val temporary = File.createTempFile("eng-", ".model", folder)
        try {
            context.assets.open("ocr/eng.traineddata").use { input -> temporary.outputStream().use { input.copyTo(it) } }
            check(temporary.renameTo(model)) { "Could not install the OCR language model." }
        } finally { temporary.delete() }
    }
    root
}

private fun PDFPage.hasOcrText(): Boolean {
    val text = toStructuredText()
    try { return text.asText().isNotBlank() } finally { text.destroy() }
}

internal fun PDFDocument.newHelveticaResource(): PDFObject = newDictionary().usePdfObject { dictionary ->
    for ((key, value) in listOf("Type" to "Font", "Subtype" to "Type1", "BaseFont" to "Helvetica", "Encoding" to "WinAnsiEncoding")) {
        newName(value).usePdfObject { dictionary.put(key, it) }
    }
    createIndirectPdfObject(dictionary)
}

internal fun PDFObject.copyDictionaryInto(destination: PDFObject) {
    if (isNull) return
    require(isDictionary) { "Invalid PDF page resources." }
    for (key in this) key.usePdfObject { name -> get(name).usePdfObject { destination.put(name, it) } }
}

private fun PDFPage.appendOcrText(pdf: PDFDocument, font: PDFObject, helvetica: Font, words: List<PdfOcrWord>,
    checkActive: () -> Unit,
) = `object`.usePdfObject { page ->
    val fontName = pdf.newDictionary().usePdfObject { resources ->
        page.getInheritable("Resources").usePdfObject { it.copyDictionaryInto(resources) }
        pdf.newDictionary().usePdfObject { fonts ->
            resources.get("Font").usePdfObject { it.copyDictionaryInto(fonts) }
            var name = "LunaOCR"
            while (!fonts.get(name).usePdfObject { it.isNull }) {
                checkActive()
                name += "_"
                require(name.length < 128) { "Could not name the OCR font." }
            }
            fonts.put(name, font)
            resources.put("Font", fonts)
            page.put("Resources", resources)
            name
        }
    }
    val text = ocrTextStream(fontName, helvetica, words, checkActive)
    page.get("Contents").usePdfObject { previous ->
        if (previous.isNull) {
            pdf.addStream(text).usePdfObject { page.put("Contents", it) }
        } else pdf.newArray().usePdfObject { streams ->
            // Place the text before the existing streams so it uses the page's initial graphics state.
            pdf.addStream(text).usePdfObject(streams::appendPdfObject)
            if (previous.isArray) {
                for (stream in previous) stream.usePdfObject(streams::appendPdfObject)
            } else streams.appendPdfObject(previous)
            page.put("Contents", streams)
        }
    }
}

private val ocrCharset = charset("windows-1252")

private fun PDFPage.ocrTextStream(fontName: String, helvetica: Font, words: List<PdfOcrWord>,
    checkActive: () -> Unit,
): String {
    val inverse = transform.invert()
    val crop = bounds
    val width = crop.x1 - crop.x0
    val height = crop.y1 - crop.y0
    return buildString {
        append("q\nBT\n/").append(fontName).append(" 1 Tf\n3 Tr\n")
        for (word in words) {
            checkActive()
            val box = word.bounds
            val data = word.text.toByteArray(ocrCharset)
            val glyphWidth = String(data, ocrCharset).sumOf { c ->
                helvetica.advanceGlyph(helvetica.encodeCharacter(c.code), false).toDouble()
            }
            if (!glyphWidth.isFinite() || glyphWidth <= 0.0) continue
            val left = crop.x0 + box.left * width
            val fontHeight = (box.bottom - box.top) * height
            val baseline = crop.y0 + box.bottom * height - fontHeight * .18f
            val unitWidth = ((box.right - box.left) * width / glyphWidth).toFloat()
            val origin = Point(left, baseline).transform(inverse)
            val x = Point(left + unitWidth, baseline).transform(inverse)
            val y = Point(left, baseline - fontHeight).transform(inverse)
            for (part in listOf(x.x - origin.x, x.y - origin.y, y.x - origin.x, y.y - origin.y, origin.x, origin.y)) {
                require(part.isFinite()) { "Invalid OCR text position." }
                append(BigDecimal.valueOf(part.toDouble()).setScale(5, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()).append(' ')
            }
            append("Tm\n<").append(data.toHexString()).append("> Tj\n")
        }
        append("ET\nQ\n")
    }
}

private fun verifyOcrOutput(pdf: PDFDocument, output: PdfEditOutput, password: String?, pageCount: Int,
    recognized: List<Int>, checkActive: () -> Unit,
) {
    output.checkActive = checkActive
    try {
        output.seek(0, SeekableStream.SEEK_SET)
        output.truncate()
        pdf.save(output, "compress,garbage=compact,encrypt=keep")
        checkActive()
        output.seek(0, SeekableStream.SEEK_SET)
        val verified = openEditablePdf(output, password, checkActive)
        try {
            check(verified.countPages() == pageCount && verified.isUnencryptedPDF == pdf.isUnencryptedPDF &&
                !verified.wasRepaired() && recognized.all { page ->
                    checkActive()
                    verified.withPdfPage(page) { it.hasOcrText() }
                }) { "Could not verify recognized text in the PDF." }
        } finally { verified.destroy() }
        checkActive()
    } finally { output.checkActive = {} }
}
