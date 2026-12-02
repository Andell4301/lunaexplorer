package com.lunaexplorer.app.storage

internal data class PdfEditPoint(val x: Float, val y: Float)

internal data class PdfEditBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal enum class PdfEditKind {
    INK, HIGHLIGHT, UNDERLINE, STRIKEOUT, SQUIGGLY, NOTE, FREE_TEXT, REPLACE_TEXT, RECTANGLE, ELLIPSE, LINE, ARROW, REDACTION,
}

internal val PdfEditKind.supportsMarkComment: Boolean
    get() = this != PdfEditKind.FREE_TEXT && this != PdfEditKind.REPLACE_TEXT && this != PdfEditKind.REDACTION

internal val PdfEditKind.supportsMarkOpacity: Boolean
    get() = this != PdfEditKind.REDACTION

internal val PdfEditKind.supportsMarkColor: Boolean
    get() = this != PdfEditKind.REDACTION

internal data class PdfEditAnnotation(
    val page: Int,
    val kind: PdfEditKind,
    val bounds: PdfEditBounds,
    val color: Int = 0xffffcc00.toInt(),
    val opacity: Float = 1f,
    val width: Float = 2f,
    val text: String = "",
    val points: List<PdfEditPoint> = emptyList(),
    val quads: List<PdfEditBounds> = emptyList(),
    val locked: Boolean = false,
    val groupId: String? = null,
    val comment: String = "",
)

internal data class PdfBlankPageSize(val width: Float, val height: Float)

internal data class PdfEditPage(val sourceIndex: Int, val quarterTurns: Int = 0, val blank: PdfBlankPageSize? = null)

internal data class PdfEditItemKey(val page: Int, val index: Int)

internal data class PdfEditGroupChange(val groupId: String?)

internal data class PdfEditMarkChanges(
    val locked: Boolean? = null,
    val group: PdfEditGroupChange? = null,
    val opacity: Float? = null,
    val comment: String? = null,
    val move: PdfEditPoint? = null,
    val textBounds: PdfEditBounds? = null,
    val color: Int? = null,
) {
    val isEmpty get() = locked == null && group == null && opacity == null && comment == null &&
        move == null && textBounds == null && color == null
}

internal data class PdfEditPlan(
    val pages: List<PdfEditPage>,
    val annotations: List<PdfEditAnnotation> = emptyList(),
    val removeAnnotations: Set<PdfEditItemKey> = emptySet(),
    val annotationText: Map<PdfEditItemKey, String> = emptyMap(),
    val fields: Map<PdfEditItemKey, String> = emptyMap(),
    val flatten: Boolean = false,
    val applyRedactions: Boolean = false,
    val annotationProperties: Map<PdfEditItemKey, PdfEditMarkChanges> = emptyMap(),
    val documentEdits: PdfDocumentEdits = PdfDocumentEdits(),
)

internal data class PdfEditDocument(
    val pages: List<PdfEditPageInfo>,
    val canAnnotate: Boolean,
    val canAssemble: Boolean,
    val canFillForms: Boolean,
    val blockedReason: String?,
    val canRedact: Boolean = canAnnotate,
    val canFlatten: Boolean = canAnnotate && canFillForms,
)

internal data class PdfEditPageInfo(
    val width: Float,
    val height: Float,
    val rotation: Int,
    val annotations: List<PdfEditExistingAnnotation>,
    val fields: List<PdfEditField>,
)

internal fun PdfEditDocument.editPageInfo(page: PdfEditPage): PdfEditPageInfo = page.blank?.let { size ->
    PdfEditPageInfo(size.width, size.height, 0, emptyList(), emptyList())
} ?: pages[page.sourceIndex]

internal fun PdfEditFile.editPageInfo(page: PdfEditPage): PdfEditPageInfo = info.editPageInfo(page)

internal data class PdfEditExistingAnnotation(
    val key: PdfEditItemKey,
    val kind: PdfEditKind?,
    val bounds: PdfEditBounds,
    val color: Int,
    val text: String,
    val readOnly: Boolean,
    val locked: Boolean = false,
    val groupId: String? = null,
    val opacity: Float = 1f,
    val comment: String = "",
    val canMove: Boolean = false,
    val textSize: Float? = null,
    val canRecolor: Boolean = false,
)

internal enum class PdfEditFieldKind { TEXT, CHECKBOX, RADIO, CHOICE, OTHER }

internal data class PdfEditButton(val group: Int, val option: String)

internal data class PdfEditField(
    val key: PdfEditItemKey,
    val kind: PdfEditFieldKind,
    val bounds: PdfEditBounds,
    val name: String,
    val value: String,
    val options: List<String>,
    val readOnly: Boolean,
    val multiLine: Boolean = false,
    val button: PdfEditButton? = null,
    val datePattern: String? = null,
)

internal class PdfEditPasswordRequired(val incorrect: Boolean) :
    IllegalArgumentException(if (incorrect) "Incorrect PDF password" else "Enter the PDF password")
