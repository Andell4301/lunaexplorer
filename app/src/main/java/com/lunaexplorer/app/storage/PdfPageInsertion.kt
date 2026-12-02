package com.lunaexplorer.app.storage

import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.Rect

internal fun PDFDocument.appendBlankPdfPages(pages: List<PdfEditPage>, originalCount: Int,
    checkActive: () -> Unit,
): Map<Int, Int> = buildMap {
    var index = originalCount
    for (page in pages) {
        checkActive()
        val size = page.blank ?: continue
        require(size.width.isFinite() && size.height.isFinite() && size.width >= 1f && size.height >= 1f) {
            "Invalid blank PDF page size."
        }
        newDictionary().usePdfObject { resources ->
            addPage(Rect(0f, 0f, size.width, size.height), 0, resources, "").usePdfObject { inserted ->
                insertPage(index, inserted)
            }
        }
        put(page.sourceIndex, index++)
    }
}

internal fun PDFDocument.reorderPdfPageTree(order: IntArray, checkActive: () -> Unit) {
    trailer.usePdfObject { trailer ->
        trailer.get("Root").usePdfObject { catalog ->
            catalog.get("Pages").usePdfObject { tree ->
                require(tree.isDictionary && tree.asIndirect() > 0) { "Invalid PDF page tree." }
                newArray().usePdfObject { children ->
                    for (index in order) {
                        checkActive()
                        findPage(index).usePdfObject { page ->
                            require(page.isDictionary && page.asIndirect() > 0) { "Invalid PDF page." }
                            page.moveIntoPageTree(tree)
                            children.appendPdfObject(page)
                        }
                    }
                    tree.put("Kids", children)
                    tree.put("Count", order.size)
                }
            }
        }
    }
}

private fun PDFObject.moveIntoPageTree(tree: PDFObject) {
    for (key in listOf("Resources", "MediaBox", "CropBox", "Rotate")) {
        getInheritable(key).usePdfObject { value -> if (!value.isNull) put(key, value) }
    }
    put("Parent", tree)
}
