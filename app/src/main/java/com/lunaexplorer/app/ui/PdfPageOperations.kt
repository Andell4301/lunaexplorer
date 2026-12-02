package com.lunaexplorer.app.ui

import com.lunaexplorer.app.storage.PdfBlankPageSize
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPlan

internal fun parsePdfPageRange(value: String, pageCount: Int): Set<Int>? {
    if (value.length > 256 || value.isBlank()) return null
    val pages = linkedSetOf<Int>()
    for (item in value.split(',')) {
        val bounds = item.trim().split('-', '–')
        if (bounds.size !in 1..2) return null
        val first = bounds[0].trim().toIntOrNull() ?: return null
        val last = if (bounds.size == 1) first else bounds[1].trim().toIntOrNull() ?: return null
        if (first !in 1..pageCount || last !in first..pageCount) return null
        for (number in first..last) pages += number - 1
    }
    return pages
}

internal fun movePdfPageBlock(pages: List<PdfEditPage>, ids: Set<Int>, boundary: Int): List<PdfEditPage> {
    val selected = pages.filter { it.sourceIndex in ids }
    val before = pages.take(boundary).count { it.sourceIndex !in ids }
    val rest = pages.filterNot { it.sourceIndex in ids }
    return rest.take(before) + selected + rest.drop(before)
}

internal fun PdfEditPlan.withBlankPdfPage(index: Int, size: PdfBlankPageSize): List<PdfEditPage> {
    val pageIds = pages.minOf(PdfEditPage::sourceIndex)
    val annotationIds = annotations.minOfOrNull { it.page } ?: 0
    val id = minOf(pageIds, annotationIds, 0) - 1
    return pages.toMutableList().apply { add(index, PdfEditPage(id, blank = size)) }
}
