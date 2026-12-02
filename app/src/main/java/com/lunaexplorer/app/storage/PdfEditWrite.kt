package com.lunaexplorer.app.storage

import android.os.ParcelFileDescriptor
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.PDFWidget
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.SeekableInputOutputStream
import com.artifex.mupdf.fitz.SeekableStream

internal fun writeEditedPdf(source: ParcelFileDescriptor, target: SeekableInputOutputStream, plan: PdfEditPlan,
    password: String? = null, checkActive: () -> Unit = {}) {
    try {
        source.use { descriptor ->
            val pdf = openEditablePdf(PdfEditInput(descriptor, checkActive), password, checkActive)
            try {
                val encrypted = !pdf.isUnencryptedPDF
                pdf.withDocumentEdits(plan, checkActive) { pdf.applyEditPlan(plan, checkActive) }
                if (target is PdfEditOutput) target.checkActive = checkActive
                try {
                    target.seek(0L, SeekableStream.SEEK_SET)
                    target.truncate()
                    pdf.save(target, "compress,garbage=compact,encrypt=keep")
                    checkActive()
                    target.seek(0L, SeekableStream.SEEK_SET)
                    val output = openEditablePdf(target, password, checkActive)
                    try {
                        check(output.countPages() == plan.pages.size && output.isUnencryptedPDF != encrypted && !output.wasRepaired()) {
                            "The edited PDF could not be verified."
                        }
                        output.verifyDocumentEdits(plan, checkActive)
                    } finally {
                        output.destroy()
                    }
                    checkActive()
                } finally {
                    if (target is PdfEditOutput) target.checkActive = {}
                }
            } finally {
                pdf.destroy()
            }
        }
    } catch (error: Exception) {
        checkActive()
        throw error
    }
}

private fun PDFDocument.applyEditPlan(plan: PdfEditPlan, checkActive: () -> Unit) {
    val pageCount = countPages()
    val sourceOrder = plan.pages.map(PdfEditPage::sourceIndex)
    val kept = sourceOrder.toSet()
    require(kept.isNotEmpty() && kept.size == sourceOrder.size && plan.pages.all { page ->
        if (page.blank == null) page.sourceIndex in 0 until pageCount else page.sourceIndex < 0
    }) {
        "The PDF must contain at least one page and each page can appear once."
    }
    val rearranging = sourceOrder.size != pageCount || sourceOrder.withIndex().any { (index, source) -> source != index }
    val rotating = plan.pages.any { Math.floorMod(it.quarterTurns, 4) != 0 }
    require(plan.annotations.all { it.page < pageCount } &&
        (plan.removeAnnotations + plan.annotationText.keys + plan.annotationProperties.keys + plan.fields.keys)
            .all { it.page in 0 until pageCount && it.index >= 0 }) {
        "An edit targets a missing PDF page or item."
    }
    require(plan.removeAnnotations.none { it in plan.annotationText || it in plan.annotationProperties }) {
        "An annotation cannot be removed and changed together."
    }
    val access = PdfEditingAccess.inspect(this, checkActive)
    require(access.reason == null) { access.reason ?: "This PDF restricts editing." }
    require(!(rearranging || rotating) || access.assemble) { "This PDF restricts page organization." }
    require(plan.fields.isEmpty() || access.fill) { "This PDF restricts form filling." }
    require(!plan.flatten || access.flatten) { "This PDF restricts flattening." }
    require(plan.annotations.isEmpty() && plan.removeAnnotations.isEmpty() && plan.annotationText.isEmpty() &&
        plan.annotationProperties.isEmpty() || access.annotate) {
        "This PDF restricts annotations."
    }
    val (contentChanges, annotations) = plan.annotations.filter { it.page in kept }.partition {
        it.kind == PdfEditKind.REDACTION || it.kind == PdfEditKind.REPLACE_TEXT
    }
    require(contentChanges.isEmpty() || plan.applyRedactions && access.redact) {
        "Apply redactions explicitly to remove page content."
    }
    val blankPages = appendBlankPdfPages(plan.pages, pageCount, checkActive)
    fun nativeIndex(page: Int) = if (page >= 0) page else blankPages.getValue(page)
    val additions = annotations.groupBy(PdfEditAnnotation::page)
    val removed = plan.removeAnnotations.filter { it.page in kept }.groupBy(PdfEditItemKey::page)
    val text = plan.annotationText.entries.filter { it.key.page in kept }.groupBy { it.key.page }
    val properties = plan.annotationProperties.entries.filter { it.key.page in kept }.groupBy { it.key.page }
    val fields = plan.fields.entries.groupBy { it.key.page }
    for (index in additions.keys + removed.keys + text.keys + properties.keys + fields.keys) {
        checkActive()
        withPdfPage(nativeIndex(index)) { page ->
            page.editExistingAnnotations(this, removed[index].orEmpty(), text[index].orEmpty(), properties[index].orEmpty(), checkActive)
            page.fillFields(fields[index].orEmpty(), checkActive)
            for (change in additions[index].orEmpty()) {
                checkActive()
                page.addAnnotation(change, checkActive)
            }
            page.update()
        }
    }
    if (plan.flatten) {
        checkActive()
        bake(true, true)
    }
    for ((index, regions) in contentChanges.groupBy(PdfEditAnnotation::page)) {
        checkActive()
        withPdfPage(nativeIndex(index)) { page ->
            val replacements = regions.filter { it.kind == PdfEditKind.REPLACE_TEXT }.map { mark ->
                checkActive()
                val area = page.bounds
                mark to mark.replacementTextLayout(area.x1 - area.x0, area.y1 - area.y0, checkActive)
            }
            for (change in regions) {
                checkActive()
                page.applyAreaRedaction(change, checkActive)
            }
            page.writeReplacementText(this, replacements, checkActive)
        }
    }
    for (page in plan.pages) {
        val turns = Math.floorMod(page.quarterTurns, 4)
        if (turns == 0) continue
        checkActive()
        withPdfPage(nativeIndex(page.sourceIndex)) { nativePage ->
            val rotation = Math.floorMod(nativePage.pdfRotation() + turns * 90, 360)
            nativePage.`object`.usePdfObject { it.put("Rotate", rotation) }
        }
    }
    require(!wasRepaired()) { "This PDF required repair and can only be viewed." }
    if (rearranging) {
        checkActive()
        val order = sourceOrder.map(::nativeIndex).toIntArray()
        if (kept.count { it >= 0 } == pageCount) reorderPdfPageTree(order, checkActive)
        else removeAndReorderPdfPages(order, pageCount, checkActive)
    }
    checkActive()
}

internal fun PDFPage.editExistingAnnotations(document: PDFDocument, removed: List<PdfEditItemKey>,
    changed: List<Map.Entry<PdfEditItemKey, String>>, properties: List<Map.Entry<PdfEditItemKey, PdfEditMarkChanges>>,
    checkActive: () -> Unit) {
    if (removed.isEmpty() && changed.isEmpty() && properties.isEmpty()) return
    val annotations = annotations.orEmpty()
    try {
        fun editable(key: PdfEditItemKey): PDFAnnotation =
            requireNotNull(annotations.getOrNull(key.index)) { "The PDF annotation no longer exists." }.also {
                require(annotationKind(it) != null && !it.pdfExternallyLocked()) { "This PDF annotation is read-only." }
            }
        for ((key, value) in changed) {
            checkActive()
            val annotation = editable(key)
            annotation.contents = value
            annotation.update()
        }
        for ((key, changes) in properties) {
            checkActive()
            val annotation = editable(key)
            val kind = checkNotNull(annotationKind(annotation))
            changes.comment?.let { comment ->
                require(kind.supportsMarkComment && comment.length <= 12_000) { "Invalid PDF annotation comment." }
                if ((kind == PdfEditKind.LINE || kind == PdfEditKind.ARROW) && annotation.lineCaption) {
                    annotation.contents = comment
                } else annotation.`object`.usePdfObject { dictionary ->
                    dictionary.put("Contents", comment)
                    dictionary.delete("RC")
                }
            }
            changes.opacity?.let { opacity ->
                require(kind.supportsMarkOpacity && opacity in 0f..1f) { "Invalid PDF annotation opacity." }
                annotation.opacity = opacity
            }
            changes.color?.let { color ->
                require(annotation.canSetMarkColor(kind)) { "This PDF annotation cannot be recolored." }
                val rgb = color.toAnnotationRgb()
                if (kind == PdfEditKind.FREE_TEXT) {
                    val appearance = annotation.defaultAppearance
                    annotation.setDefaultAppearance(appearance.font, appearance.size, rgb)
                } else annotation.color = rgb
            }
            annotation.update()
            changes.move?.let { moveMark(document, annotation, it, checkActive) }
            changes.textBounds?.let { region ->
                require(kind == PdfEditKind.FREE_TEXT && annotation.freeTextSizeForRefit(pdfRotation()) != null) {
                    "This PDF annotation cannot be resized."
                }
                annotation.rect = bounds.mapRegion(region)
                annotation.update()
            }
            changes.group?.let { annotation.setLunaMarkGroup(it.groupId) }
            changes.locked?.let(annotation::setLunaMarkLock)
        }
        for (key in removed) {
            checkActive()
            deleteAnnotation(editable(key))
        }
    } finally {
        annotations.forEach(PDFAnnotation::destroy)
    }
}

internal fun PDFPage.fillFields(changes: List<Map.Entry<PdfEditItemKey, String>>, checkActive: () -> Unit) {
    if (changes.isEmpty()) return
    val widgets = widgets.orEmpty()
    try {
        for ((key, value) in changes.sortedBy { it.value == "false" }) {
            checkActive()
            val widget = requireNotNull(widgets.getOrNull(key.index)) { "The PDF form field no longer exists." }
            val kind = widget.editFieldKind()
            require(!widget.isReadOnly && kind != PdfEditFieldKind.OTHER) { "This PDF form field is read-only." }
            if (widget.editFieldValue(kind) == value) continue
            val accepted = when (kind) {
                PdfEditFieldKind.TEXT -> widget.setTextValue(value)
                PdfEditFieldKind.CHOICE -> widget.setChoiceValue(value)
                PdfEditFieldKind.CHECKBOX, PdfEditFieldKind.RADIO ->
                    value in setOf("true", "false") && widget.toggle() && widget.editFieldValue(kind) == value
                PdfEditFieldKind.OTHER -> false
            }
            require(accepted) { "This value is not accepted by the PDF form field." }
            widget.update()
        }
    } finally {
        widgets.forEach(PDFWidget::destroy)
    }
}

private const val pdfAppearanceNumber = "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
private val plainPdfTextAppearance = Regex(
    """\s*/(?:Cour|Helv|TiRo|Symb|ZaDb)\s+$pdfAppearanceNumber\s+Tf""" +
        """(?:\s+(?:$pdfAppearanceNumber\s+g|(?:$pdfAppearanceNumber\s+){3}rg|(?:$pdfAppearanceNumber\s+){4}k))?\s*""",
)

internal fun PDFAnnotation.canSetMarkColor(kind: PdfEditKind): Boolean = kind.supportsMarkColor &&
    (kind != PdfEditKind.FREE_TEXT || `object`.usePdfObject { dictionary ->
        // Fitz's text appearance setter clears rich styles and only preserves its built-in fonts.
        dictionary.get("DS").usePdfObject { it.isNull } && dictionary.get("DA").usePdfObject {
            val appearance = it.asString().orEmpty()
            appearance.length < 100 && plainPdfTextAppearance.matches(appearance)
        }
    })

private fun Int.toAnnotationRgb(): FloatArray =
    floatArrayOf((this ushr 16 and 255) / 255f, (this ushr 8 and 255) / 255f, (this and 255) / 255f)

private fun PDFPage.addAnnotation(change: PdfEditAnnotation, checkActive: () -> Unit) {
    val kind = change.kind
    require(change.opacity in 0f..1f && change.width in .1f..200f) { "Invalid PDF annotation style." }
    val crop = bounds
    val rgb = change.color.toAnnotationRgb()
    val annotation = createAnnotation(kind.nativeAnnotationType())
    try {
        annotation.flags = annotation.flags or PDFAnnotation.IS_PRINT
        annotation.color = rgb
        annotation.opacity = change.opacity
        require(change.comment.length <= 12_000) { "Invalid PDF annotation comment." }
        val contents = if (kind.supportsMarkComment && change.comment.isNotEmpty()) change.comment else change.text
        if (contents.isNotEmpty()) annotation.contents = contents
        when (kind) {
            PdfEditKind.INK -> {
                require(change.points.size >= 2) { "Draw a line before saving the annotation." }
                annotation.borderWidth = change.width
                annotation.setInkList(arrayOf(change.points.map { checkActive(); crop.mapPoint(it) }.toTypedArray()))
            }
            PdfEditKind.HIGHLIGHT, PdfEditKind.UNDERLINE, PdfEditKind.STRIKEOUT, PdfEditKind.SQUIGGLY -> {
                val regions = change.quads.ifEmpty { listOf(change.bounds) }
                annotation.quadPoints = regions.map { checkActive(); Quad(crop.mapRegion(it)) }.toTypedArray()
            }
            PdfEditKind.NOTE -> {
                annotation.rect = crop.mapRegion(change.bounds)
                annotation.icon = "Comment"
            }
            PdfEditKind.FREE_TEXT -> {
                val rect = crop.mapRegion(change.bounds)
                annotation.rect = rect
                annotation.borderWidth = 0f
                annotation.setDefaultAppearance("Helv", change.width.coerceIn(4f, 42f), rgb)
            }
            PdfEditKind.RECTANGLE, PdfEditKind.ELLIPSE -> {
                annotation.rect = crop.mapRegion(change.bounds)
                annotation.borderWidth = change.width
            }
            PdfEditKind.LINE, PdfEditKind.ARROW -> {
                val (start, end) = crop.linePoints(change)
                annotation.setLine(start, end)
                annotation.borderWidth = change.width
                if (kind == PdfEditKind.ARROW) {
                    annotation.setLineEndingStyles(PDFAnnotation.LINE_ENDING_NONE, PDFAnnotation.LINE_ENDING_CLOSED_ARROW)
                }
            }
            PdfEditKind.REDACTION, PdfEditKind.REPLACE_TEXT -> error("Apply this edit to the page content.")
        }
        annotation.update()
        change.groupId?.let(annotation::setLunaMarkGroup)
        if (change.locked) annotation.setLunaMarkLock(true)
    } finally {
        annotation.destroy()
    }
}

internal fun PDFPage.applyAreaRedaction(mark: PdfEditAnnotation, checkActive: () -> Unit) {
    val crop = bounds
    val region = crop.mapRegion(mark.bounds)
    val areas = if (mark.quads.isEmpty()) listOf(region) else mark.quads.map { checkActive(); crop.mapRegion(it) }
    fun overlaps(rect: Rect) = areas.any { area ->
        checkActive()
        rect.x0 < area.x1 && rect.x1 > area.x0 && rect.y0 < area.y1 && rect.y1 > area.y0
    }
    val fields = widgets.orEmpty()
    try {
        require(fields.none { overlaps(it.bounds) }) { "Flatten form fields before redacting this area." }
    } finally {
        fields.forEach(PDFWidget::destroy)
    }
    val marks = annotations.orEmpty()
    try {
        require(marks.none { overlaps(it.bounds) }) { "Remove or flatten overlapping annotations before applying redactions." }
    } finally {
        marks.forEach(PDFAnnotation::destroy)
    }
    val annotation = createAnnotation(PDFAnnotation.TYPE_REDACT)
    try {
        annotation.rect = region
        if (mark.quads.isNotEmpty()) annotation.quadPoints = areas.map(::Quad).toTypedArray()
        val textOnly = mark.kind == PdfEditKind.REPLACE_TEXT
        require(annotation.applyRedaction(!textOnly,
            if (textOnly) PDFPage.REDACT_IMAGE_NONE else PDFPage.REDACT_IMAGE_PIXELS,
            if (textOnly) PDFPage.REDACT_LINE_ART_NONE else PDFPage.REDACT_LINE_ART_REMOVE_IF_TOUCHED,
            PDFPage.REDACT_TEXT_REMOVE)) {
            "This PDF area could not be redacted."
        }
    } finally {
        annotation.destroy()
    }
}

private fun Rect.linePoints(change: PdfEditAnnotation): Pair<Point, Point> {
    val first = change.points.firstOrNull() ?: PdfEditPoint(change.bounds.left, change.bounds.top)
    val last = change.points.lastOrNull() ?: PdfEditPoint(change.bounds.right, change.bounds.bottom)
    require(first != last) { "Draw a line before saving the annotation." }
    return mapPoint(first) to mapPoint(last)
}

private fun PdfEditKind.nativeAnnotationType(): Int = when (this) {
    PdfEditKind.INK -> PDFAnnotation.TYPE_INK
    PdfEditKind.HIGHLIGHT -> PDFAnnotation.TYPE_HIGHLIGHT
    PdfEditKind.UNDERLINE -> PDFAnnotation.TYPE_UNDERLINE
    PdfEditKind.STRIKEOUT -> PDFAnnotation.TYPE_STRIKE_OUT
    PdfEditKind.SQUIGGLY -> PDFAnnotation.TYPE_SQUIGGLY
    PdfEditKind.NOTE -> PDFAnnotation.TYPE_TEXT
    PdfEditKind.FREE_TEXT, PdfEditKind.REPLACE_TEXT -> PDFAnnotation.TYPE_FREE_TEXT
    PdfEditKind.RECTANGLE -> PDFAnnotation.TYPE_SQUARE
    PdfEditKind.ELLIPSE -> PDFAnnotation.TYPE_CIRCLE
    PdfEditKind.LINE, PdfEditKind.ARROW -> PDFAnnotation.TYPE_LINE
    PdfEditKind.REDACTION -> PDFAnnotation.TYPE_REDACT
}
