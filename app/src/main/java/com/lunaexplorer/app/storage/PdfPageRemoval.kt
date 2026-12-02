package com.lunaexplorer.app.storage

import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject

private val survivingCatalogEntries = listOf("AcroForm", "AF", "Collection", "Extensions", "Lang", "OutputIntents", "PageLayout",
    "PageMode", "Version", "ViewerPreferences")

internal fun PDFDocument.removeAndReorderPdfPages(order: IntArray, originalCount: Int, checkActive: () -> Unit) {
    newDictionary().usePdfObject { retained ->
        val kept = order.toHashSet()
        withPdfCatalogForPageEdits { catalog ->
            catalog.get("AcroForm").usePdfObject { form ->
                if (form.isDictionary) pruneRemovedFormWidgets(form, (0 until originalCount).filterNot { it in kept }, checkActive)
            }
            catalog.copyRetainedEntries(retained)
            catalog.get("Names").usePdfObject { names ->
                names.get("EmbeddedFiles").usePdfObject { files -> if (!files.isNull) retained.put("EmbeddedFiles", files) }
            }
        }
        checkActive()
        rearrangePages(order)
        withPdfCatalogForPageEdits { catalog ->
            retained.copyRetainedEntries(catalog)
            retained.get("EmbeddedFiles").usePdfObject { files ->
                if (!files.isNull) catalog.get("Names").usePdfObject { names ->
                    if (names.isDictionary) names.put("EmbeddedFiles", files)
                    else newDictionary().usePdfObject { fresh ->
                        fresh.put("EmbeddedFiles", files)
                        catalog.put("Names", fresh)
                    }
                }
            }
        }
    }
}

private inline fun PDFDocument.withPdfCatalogForPageEdits(action: (PDFObject) -> Unit) {
    trailer.usePdfObject { trailer -> trailer.get("Root").usePdfObject(action) }
}

private fun PDFObject.copyRetainedEntries(target: PDFObject) {
    for (key in survivingCatalogEntries) get(key).usePdfObject { entry -> if (!entry.isNull) target.put(key, entry) }
}

private fun PDFDocument.pruneRemovedFormWidgets(form: PDFObject, removedPages: List<Int>, checkActive: () -> Unit) {
    val removedWidgets = buildSet {
        for (index in removedPages) {
            checkActive()
            findPage(index).usePdfObject { page -> page.get("Annots").usePdfObject { annotations ->
                if (annotations.isArray) for (value in annotations) value.usePdfObject { annotation ->
                    checkActive()
                    if (annotation.get("Subtype").usePdfObject { it.asName() } == "Widget") {
                        val id = annotation.asIndirect()
                        require(id > 0) { "A form widget cannot be removed from this PDF." }
                        add(id)
                    }
                }
            } }
        }
    }
    if (removedWidgets.isEmpty()) return
    val removedFields = removedWidgets.toMutableSet()
    form.get("Fields").usePdfObject { fields ->
        if (fields.isArray) newArray().usePdfObject { kept ->
            copyRemainingFields(fields, kept, removedFields, HashSet(), checkActive)
            form.put("Fields", kept)
        }
    }
    form.get("CO").usePdfObject { order ->
        if (order.isArray) newArray().usePdfObject { kept ->
            for (field in order) field.usePdfObject { if (it.asIndirect() !in removedFields) kept.appendPdfObject(it) }
            form.put("CO", kept)
        }
    }
}

private fun PDFDocument.copyRemainingFields(fields: PDFObject, destination: PDFObject, removed: MutableSet<Int>,
    parents: MutableSet<Int>, checkActive: () -> Unit,
) {
    for (entry in fields) entry.usePdfObject { field ->
        checkActive()
        val id = field.asIndirect()
        if (id in removed) return@usePdfObject
        require(id > 0 && parents.size < 64 && parents.add(id)) { "Invalid PDF form tree." }
        val survives = try {
            field.get("Kids").usePdfObject { children ->
                if (!children.isArray || children.size() == 0) true
                else newArray().usePdfObject { kept ->
                    copyRemainingFields(children, kept, removed, parents, checkActive)
                    val nonempty = kept.size() > 0
                    if (nonempty) field.put("Kids", kept)
                    nonempty
                }
            }
        } finally { parents.remove(id) }
        if (survives) destination.appendPdfObject(field) else removed += id
    }
}
