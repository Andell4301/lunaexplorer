package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import java.io.Closeable

internal interface PdfEditReader : Closeable {
    val info: PdfEditDocument
    val canCopyText: Boolean

    fun documentDetails(checkActive: () -> Unit = {}): PdfDocumentDetails

    fun render(page: Int, maxSide: Int = 1800, checkActive: () -> Unit = {}): Bitmap =
        renderRegion(page, PdfEditBounds(0f, 0f, 1f, 1f), maxSide, checkActive)

    fun renderRegion(page: Int, region: PdfEditBounds, maxSide: Int = 1800, checkActive: () -> Unit = {}): Bitmap

    fun renderPreview(page: Int, maxSide: Int = 1800,
        removeAnnotations: Set<PdfEditItemKey> = emptySet(), annotationText: Map<PdfEditItemKey, String> = emptyMap(),
        fields: Map<PdfEditItemKey, String> = emptyMap(), region: PdfEditBounds? = null,
        replacedText: List<PdfEditAnnotation> = emptyList(),
        annotationProperties: Map<PdfEditItemKey, PdfEditMarkChanges> = emptyMap(),
        checkActive: () -> Unit = {}): Bitmap

    fun selectMarkupText(page: Int, start: PdfEditPoint, end: PdfEditPoint, word: Boolean,
        replacement: Boolean = false, checkActive: () -> Unit = {}): PdfEditTextSelection?
}
