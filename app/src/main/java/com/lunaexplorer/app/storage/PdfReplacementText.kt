package com.lunaexplorer.app.storage

import com.artifex.mupdf.fitz.Font
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Quad
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs

internal const val PDF_REPLACEMENT_MAX_LINES = 64
internal const val PDF_REPLACEMENT_MAX_CHARS = 4_000
private const val PDF_REPLACEMENT_BASELINE = .8f
private const val PDF_REPLACEMENT_INSET = 1f

internal data class PdfReplacementLine(val bounds: PdfEditBounds, val text: String)
internal data class PdfReplacementLayout(val fontSize: Float, val lines: List<PdfReplacementLine>)

internal fun Quad.supportsTextReplacement(): Boolean {
    val width = ur_x - ul_x
    return width > 0f && ll_y > ul_y && lr_y > ur_y && abs(ul_y - ur_y) <= .5f && abs(ll_y - lr_y) <= .5f
}

internal fun List<PdfEditBounds>.supportsTextReplacement(): Boolean = size in 1..PDF_REPLACEMENT_MAX_LINES && all {
    it.left in 0f..1f && it.top in 0f..1f && it.right in it.left..1f && it.bottom in it.top..1f &&
        it.right > it.left && it.bottom > it.top
} && zipWithNext().all { (a, b) -> (b.bottom + b.top) / 2f >= a.top }

private val replacementCharset = charset("windows-1252")
private val replacementAdvances by lazy {
    val font = Font("Helvetica")
    try {
        (0..255).mapNotNull { byte ->
            val character = String(byteArrayOf(byte.toByte()), replacementCharset).single()
            if (character == '\ufffd' || character.isISOControl()) return@mapNotNull null
            val glyph = font.encodeCharacter(character.code)
            character to if (glyph > 0) font.advanceGlyph(glyph) else 0f
        }.toMap()
    } finally { font.destroy() }
}

internal fun PdfEditAnnotation.replacementTextSize(pageWidth: Float, pageHeight: Float, checkActive: () -> Unit): Float =
    replacementTextLayout(pageWidth, pageHeight, checkActive).fontSize

internal fun PdfEditAnnotation.replacementTextLayout(pageWidth: Float, pageHeight: Float,
    checkActive: () -> Unit): PdfReplacementLayout = fitPdfReplacement(text, quads, pageWidth, pageHeight, width,
    advance = { replacementAdvances[it] ?: 0f }, checkActive = checkActive)

internal fun fitPdfReplacement(source: String, bands: List<PdfEditBounds>, pageWidth: Float, pageHeight: Float,
    requestedSize: Float, advance: (Char) -> Float, checkActive: () -> Unit = {}): PdfReplacementLayout {
    require(bands.supportsTextReplacement()) { "Select horizontal text in one column." }
    val text = source.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
    require(text.length <= PDF_REPLACEMENT_MAX_CHARS && text.none { it != '\n' && it.isISOControl() }) {
        "Enter replacement text up to $PDF_REPLACEMENT_MAX_CHARS characters."
    }
    require(pageWidth.isFinite() && pageHeight.isFinite() && pageWidth > 0f && pageHeight > 0f)
    if (text.isBlank()) return PdfReplacementLayout(4f, emptyList())
    val typed = text.split('\n')
    val widths = typed.map { line ->
        FloatArray(line.length) { index ->
            checkActive()
            advance(line[index]).also { require(it.isFinite() && it > 0f) { "The replacement font does not support all of these characters." } }
        }
    }
    val maxSize = minOf(requestedSize, bands.minOf { (it.bottom - it.top) * pageHeight * .8f }, 42f)
    val capacities = bands.map { (it.right - it.left) * pageWidth - PDF_REPLACEMENT_INSET * 2f }

    fun atSize(size: Float): PdfReplacementLayout? {
        val lines = ArrayList<PdfReplacementLine>()
        var row = 0
        for ((index, line) in typed.withIndex()) {
            checkActive()
            if (row >= bands.size) return null
            if (line.isBlank()) {
                row++
                continue
            }
            var start = 0
            val letters = widths[index]
            while (start < line.length) {
                checkActive()
                if (row >= bands.size) return null
                val region = bands[row]
                val capacity = capacities[row++] / size
                var end = start
                var used = 0f
                while (end < letters.size && used + letters[end] <= capacity) used += letters[end++]
                if (end < line.length) {
                    end = line.lastIndexOf(' ', end)
                    if (end <= start) continue
                }
                val fragment = line.substring(start, end).trimEnd(' ')
                if (fragment.isNotEmpty()) lines += PdfReplacementLine(region, fragment)
                start = end
                while (start < line.length && line[start] == ' ') start++
            }
        }
        return PdfReplacementLayout(size, lines)
    }

    val tooLong = "The replacement does not fit. Shorten the text or select more lines."
    require(maxSize.isFinite() && maxSize >= 4f) { tooLong }
    atSize(maxSize)?.let { return it }
    var best = requireNotNull(atSize(4f)) { tooLong }
    var high = maxSize
    repeat(12) {
        val size = (best.fontSize + high) / 2f
        val attempt = atSize(size)
        if (attempt == null) high = size else best = attempt
    }
    return best
}

internal fun PDFPage.writeReplacementText(document: PDFDocument, layouts: List<Pair<PdfEditAnnotation, PdfReplacementLayout>>,
    checkActive: () -> Unit) {
    val changes = layouts.filter { it.second.lines.isNotEmpty() }
    if (changes.isEmpty()) return
    val crop = bounds
    val inverse = transform.invert()
    `object`.usePdfObject { dictionary ->
        val (font, opacityNames) = document.newDictionary().usePdfObject { resources ->
            dictionary.getInheritable("Resources").usePdfObject { it.copyDictionaryInto(resources) }
            val fontName = document.newHelveticaResource().usePdfObject {
                resources.withAddedResource(document, "Font", "LunaEditFont", it, checkActive)
            }
            val opacityNames = changes.map { it.first.opacity }.distinct().associateWith { opacity ->
                require(opacity.isFinite() && opacity in 0f..1f) { "Invalid replacement opacity." }
                document.newDictionary().usePdfObject { state ->
                    state.put("ca", opacity)
                    resources.withAddedResource(document, "ExtGState", "LunaEditAlpha", state, checkActive)
                }
            }
            dictionary.put("Resources", resources)
            fontName to opacityNames
        }
        val text = buildString {
            for ((mark, layout) in changes) {
                checkActive()
                append("q\n/").append(opacityNames.getValue(mark.opacity)).append(" gs\n")
                for (channel in listOf(16, 8, 0)) append(pdfCoordinate((mark.color ushr channel and 255) / 255f)).append(' ')
                append("rg\nBT\n/").append(font).append(" 1 Tf\n")
                for (line in layout.lines) {
                    checkActive()
                    val area = crop.mapRegion(line.bounds)
                    val baseline = area.y0 + (area.y1 - area.y0) * PDF_REPLACEMENT_BASELINE
                    val left = area.x0 + PDF_REPLACEMENT_INSET
                    val origin = Point(left, baseline).transform(inverse)
                    val x = Point(left + layout.fontSize, baseline).transform(inverse)
                    val y = Point(left, baseline - layout.fontSize).transform(inverse)
                    for (value in listOf(x.x - origin.x, x.y - origin.y, y.x - origin.x, y.y - origin.y, origin.x, origin.y)) {
                        append(pdfCoordinate(value)).append(' ')
                    }
                    append("Tm\n<").append(line.text.toByteArray(replacementCharset).toHexString()).append("> Tj\n")
                }
                append("ET\nQ\n")
            }
        }
        dictionary.get("Contents").usePdfObject { previous ->
            document.newArray().usePdfObject { streams ->
                if (!previous.isNull) {
                    // Preserve the original graphics state before painting visible replacement text.
                    document.addStream("q\n").usePdfObject(streams::appendPdfObject)
                    if (previous.isArray) {
                        for (stream in previous) stream.usePdfObject(streams::appendPdfObject)
                    } else streams.appendPdfObject(previous)
                    document.addStream("Q\n").usePdfObject(streams::appendPdfObject)
                }
                document.addStream(text).usePdfObject(streams::appendPdfObject)
                dictionary.put("Contents", streams)
            }
        }
    }
}

private fun PDFObject.withAddedResource(document: PDFDocument, kind: String, prefix: String, value: PDFObject,
    checkActive: () -> Unit): String = document.newDictionary().usePdfObject { updated ->
    get(kind).usePdfObject { it.copyDictionaryInto(updated) }
    var name = prefix
    while (!updated.get(name).usePdfObject { it.isNull }) {
        checkActive()
        name += "_"
        require(name.length < 128) { "Could not name the replacement PDF resource." }
    }
    updated.put(name, value)
    put(kind, updated)
    name
}

private fun pdfCoordinate(value: Float): String {
    require(value.isFinite()) { "Invalid replacement text position." }
    return BigDecimal.valueOf(value.toDouble()).setScale(5, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}
