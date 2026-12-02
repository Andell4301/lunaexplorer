package com.lunaexplorer.app.storage

import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import java.io.Closeable

private const val maxPdfInfoValue = 8_192

internal fun PDFDocument.readDocumentDetails(canEdit: Boolean, checkActive: () -> Unit): PdfDocumentDetails {
    val fields = readDocumentInfo()
    val outline = try { readPdfBookmarks(checkActive) } catch (_: Exception) { checkActive(); null }
    val bookmarks = outline?.use { it.nodes.values.map(BookmarkObject::bookmark) }.orEmpty()
    return PdfDocumentDetails(fields.values, fields.present, hasDocumentXmp(), bookmarks,
        canEdit && hasPermission(Document.PERMISSION_EDIT), canEdit && hasPermission(Document.PERMISSION_ASSEMBLE) && outline != null,
        invalidBookmarks = outline == null)
}

private data class PdfInfoValues(val present: Boolean, val values: Map<PdfInfoField, String>)

private fun PDFDocument.readDocumentInfo(): PdfInfoValues = trailer.usePdfObject { trailer ->
    trailer.get("Info").usePdfObject { info ->
        PdfInfoValues(!info.isNull, if (!info.isDictionary) emptyMap() else buildMap {
            for (field in PdfInfoField.entries) info.get(field.key).usePdfObject { value ->
                if (value.isString) put(field, value.asString().orEmpty().take(maxPdfInfoValue))
            }
        })
    }
}

private inline fun <T> PDFDocument.catalog(action: (PDFObject) -> T): T = trailer.usePdfObject { trailer ->
    trailer.get("Root").usePdfObject(action)
}

private fun PDFDocument.hasDocumentXmp(): Boolean = catalog { root -> root.get("Metadata").usePdfObject { !it.isNull } }

private fun PDFDocument.writeDocumentInfo(edits: PdfDocumentEdits, checkActive: () -> Unit) {
    if (edits.info.isEmpty() && !edits.clearInfo && !edits.removeXmp) return
    require(hasPermission(Document.PERMISSION_EDIT)) { "This PDF restricts document metadata editing." }
    if (edits.clearInfo) trailer.usePdfObject { it.delete("Info") }
    if (edits.removeXmp) catalog { it.delete("Metadata") }
    if (edits.info.isEmpty()) return

    fun apply(info: PDFObject) {
        for ((field, value) in edits.info) {
            checkActive()
            require(value.length <= maxPdfInfoValue && '\u0000' !in value) { "Invalid document info value." }
            if (value.isEmpty()) info.delete(field.key) else info.put(field.key, value)
        }
    }
    trailer.usePdfObject { trailer ->
        trailer.get("Info").usePdfObject { old ->
            if (old.isDictionary) apply(old)
            else if (edits.info.values.any(String::isNotEmpty)) {
                newDictionary().usePdfObject { dictionary ->
                    apply(dictionary)
                    createIndirectPdfObject(dictionary).usePdfObject { trailer.put("Info", it) }
                }
            }
        }
    }
}

private data class BookmarkObject(val bookmark: PdfDocumentBookmark, val reference: PDFObject)

private class BookmarkTree : Closeable {
    val nodes = linkedMapOf<Int, BookmarkObject>()
    override fun close() { nodes.values.forEach { it.reference.destroy() } }
}

private fun PDFDocument.readPdfBookmarks(checkActive: () -> Unit): BookmarkTree {
    val result = BookmarkTree()
    val sourcePages by lazy {
        buildMap {
            repeat(countPages()) { index ->
                checkActive()
                findPage(index).usePdfObject { put(it.asIndirect(), index) }
            }
        }
    }
    fun readSiblings(first: PDFObject, parent: Int?, depth: Int) {
        var current: PDFObject? = first
        try {
            while (true) {
                val node = current ?: break
                if (node.isNull) break
                checkActive()
                val id = node.asIndirect()
                require(node.isDictionary && id > 0 && id !in result.nodes && result.nodes.size < maxPdfBookmarks &&
                    depth < maxPdfBookmarkDepth) { "Invalid PDF bookmark tree." }
                val title = node.get("Title").usePdfObject { it.asString().orEmpty().take(maxPdfInfoValue) }
                val expanded = node.get("Count").usePdfObject { it.asInteger() >= 0 }
                val bookmark = PdfDocumentBookmark(id, title, readBookmarkPage(node) { sourcePages[it] }, parent, expanded)
                result.nodes[id] = BookmarkObject(bookmark, node)
                current = null
                readSiblings(node.get("First"), id, depth + 1)
                current = node.get("Next")
            }
        } finally { current?.destroy() }
    }
    try {
        catalog { root -> root.get("Outlines").usePdfObject { readSiblings(it.get("First"), null, 0) } }
        return result
    } catch (failure: Throwable) {
        result.close()
        throw failure
    }
}

private fun PDFDocument.readBookmarkPage(bookmark: PDFObject, resolve: (Int) -> Int?): Int? {
    bookmark.get("Dest").usePdfObject { dest ->
        if (!dest.isNull) return readDestinationPage(dest, resolve)
    }
    return bookmark.get("A").usePdfObject { action ->
        if (action.get("S").usePdfObject { it.asName() } != "GoTo") null
        else action.get("D").usePdfObject { readDestinationPage(it, resolve) }
    }
}

private fun PDFDocument.readDestinationPage(destination: PDFObject, resolve: (Int) -> Int?): Int? {
    fun readArray(array: PDFObject): Int? = if (!array.isArray) null else array.get(0).usePdfObject { page ->
        if (page.isIndirect) resolve(page.asIndirect()) else if (page.isInteger) page.asInteger().takeIf { it in 0 until countPages() } else null
    }
    return when {
        destination.isArray -> readArray(destination)
        destination.isDictionary -> destination.get("D").usePdfObject(::readArray)
        destination.isName || destination.isString -> lookupDest(destination).usePdfObject { resolved ->
            if (resolved.isDictionary) resolved.get("D").usePdfObject(::readArray) else readArray(resolved)
        }
        else -> null
    }
}

internal fun PDFDocument.withDocumentEdits(plan: PdfEditPlan, checkActive: () -> Unit, applyPageChanges: () -> Unit) {
    val edits = plan.documentEdits
    fun applyKeepingMetadata() {
        val changingPageOrder = plan.pages.size != countPages() || plan.pages.withIndex().any { (index, page) -> index != page.sourceIndex }
        if (!changingPageOrder || edits.removeXmp) {
            applyPageChanges()
        } else catalog { root ->
            // MuPDF's page rearrangement replaces the catalog and omits the metadata stream.
            root.get("Metadata").usePdfObject { xmp ->
                applyPageChanges()
                if (!xmp.isNull) catalog { it.put("Metadata", xmp) }
            }
        }
    }
    val bookmarks = edits.bookmarks
    if (bookmarks == null) applyKeepingMetadata()
    else {
        require(hasPermission(Document.PERMISSION_ASSEMBLE)) { "This PDF restricts bookmark editing." }
        readPdfBookmarks(checkActive).use { original ->
            applyKeepingMetadata()
            writePdfBookmarks(bookmarks, original, plan.pages, checkActive)
        }
    }
    writeDocumentInfo(edits, checkActive)
}

private fun PDFDocument.writePdfBookmarks(bookmarks: List<PdfDocumentBookmark>, original: BookmarkTree,
    pages: List<PdfEditPage>, checkActive: () -> Unit) {
    val rows = bookmarks.bookmarkRows()
    if (rows.isEmpty()) {
        catalog { it.delete("Outlines") }
        return
    }
    val pageIndices = pages.mapIndexed { index, page -> page.sourceIndex to index }.toMap()
    val pageObjects by lazy {
        buildMap {
            repeat(countPages()) { index ->
                checkActive()
                findPage(index).usePdfObject { put(it.asIndirect(), index) }
            }
        }
    }
    val children = bookmarks.groupBy(PdfDocumentBookmark::parent)
    val created = mutableListOf<PDFObject>()
    fun newEntry(): PDFObject = newDictionary().usePdfObject { createIndirectPdfObject(it).also(created::add) }
    try {
        val references = rows.associate { (bookmark) ->
            checkActive()
            val previous = original.nodes[bookmark.id]
            require(previous != null || bookmark.id < 0) { "A PDF bookmark no longer exists." }
            val node = previous?.reference ?: newEntry()
            if (previous?.bookmark?.title != bookmark.title) {
                require(bookmark.title.isNotBlank() && bookmark.title.length <= maxPdfInfoValue && '\u0000' !in bookmark.title) {
                    "Invalid bookmark title."
                }
                node.put("Title", bookmark.title)
            }
            val page = pageIndices[bookmark.sourcePage]
            val retarget = previous?.bookmark?.sourcePage != bookmark.sourcePage || bookmark.sourcePage != null &&
                (page == null || readBookmarkPage(node) { pageObjects[it] } != page)
            if (retarget) {
                node.delete("A")
                node.delete("Dest")
                if (page != null) newArray().usePdfObject { dest ->
                    findPage(page).usePdfObject(dest::appendPdfObject)
                    newName("Fit").usePdfObject(dest::appendPdfObject)
                    node.put("Dest", dest)
                }
            }
            bookmark.id to node
        }

        fun writeChildren(parent: PDFObject, id: Int?): Int {
            val entries = children[id].orEmpty()
            if (entries.isEmpty()) {
                parent.delete("First")
                parent.delete("Last")
                parent.delete("Count")
                return 0
            }
            parent.put("First", references.getValue(entries.first().id))
            parent.put("Last", references.getValue(entries.last().id))
            var visibleChildren = 0
            for ((i, entry) in entries.withIndex()) {
                checkActive()
                val node = references.getValue(entry.id)
                node.put("Parent", parent)
                if (i > 0) node.put("Prev", references.getValue(entries[i - 1].id)) else node.delete("Prev")
                if (i < entries.lastIndex) node.put("Next", references.getValue(entries[i + 1].id)) else node.delete("Next")
                val nested = writeChildren(node, entry.id)
                if (nested > 0) node.put("Count", if (entry.expanded) nested else -nested)
                visibleChildren += 1 + if (entry.expanded) nested else 0
            }
            return visibleChildren
        }

        catalog { root ->
            root.get("Outlines").usePdfObject { existing ->
                val outline = if (existing.isIndirect && existing.isDictionary) existing else newEntry()
                newName("Outlines").usePdfObject { outline.put("Type", it) }
                outline.put("Count", writeChildren(outline, null))
                root.put("Outlines", outline)
            }
        }
    } finally { created.forEach(PDFObject::destroy) }
}

internal fun PDFDocument.verifyDocumentEdits(plan: PdfEditPlan, checkActive: () -> Unit) {
    val edits = plan.documentEdits
    if (!edits.modified) return
    if (edits.info.isNotEmpty() || edits.clearInfo) {
        val fields = readDocumentInfo()
        check(edits.info.all { (field, value) -> fields.values[field].orEmpty() == value } &&
            (!edits.clearInfo || edits.info.values.any(String::isNotEmpty) || !fields.present)) {
            "The saved document info could not be verified."
        }
    }
    check(!edits.removeXmp || !hasDocumentXmp()) { "The embedded metadata could not be removed." }
    edits.bookmarks?.let { bookmarks ->
        val pageIndices = plan.pages.mapIndexed { index, page -> page.sourceIndex to index }.toMap()
        val expected = bookmarks.bookmarkRows().map { (bookmark, depth) -> Triple(bookmark.title, pageIndices[bookmark.sourcePage], depth) }
        val actual = readPdfBookmarks(checkActive).use { outline ->
            outline.nodes.values.map(BookmarkObject::bookmark).bookmarkRows().map { (bookmark, depth) ->
                Triple(bookmark.title, bookmark.sourcePage, depth)
            }
        }
        check(actual == expected) { "The saved bookmarks could not be verified." }
    }
}
