package com.lunaexplorer.app.storage

import kotlinx.serialization.Serializable

@Serializable
internal enum class PdfInfoField(val key: String, val label: String) {
    TITLE("Title", "Title"), AUTHOR("Author", "Author"), SUBJECT("Subject", "Subject"),
    KEYWORDS("Keywords", "Keywords"), CREATOR("Creator", "Creator"), PRODUCER("Producer", "Producer"),
}

@Serializable
internal data class PdfDocumentBookmark(
    val id: Int,
    val title: String,
    val sourcePage: Int?,
    val parent: Int? = null,
    val expanded: Boolean = true,
)

@Serializable
internal data class PdfDocumentEdits(
    val info: Map<PdfInfoField, String> = emptyMap(),
    val clearInfo: Boolean = false,
    val removeXmp: Boolean = false,
    val bookmarks: List<PdfDocumentBookmark>? = null,
) {
    val modified get() = info.isNotEmpty() || clearInfo || removeXmp || bookmarks != null
}

@Serializable
internal data class PdfDocumentDetails(
    val info: Map<PdfInfoField, String>,
    val hasInfo: Boolean,
    val hasXmp: Boolean,
    val bookmarks: List<PdfDocumentBookmark>,
    val canEditInfo: Boolean,
    val canEditBookmarks: Boolean,
    val invalidBookmarks: Boolean,
)

internal data class PdfBookmarkRow(val bookmark: PdfDocumentBookmark, val depth: Int)

internal const val maxPdfBookmarkDepth = 32
internal const val maxPdfBookmarks = 5_000

internal fun List<PdfDocumentBookmark>.bookmarkRows(): List<PdfBookmarkRow> = buildList {
    require(this@bookmarkRows.size <= maxPdfBookmarks) { "Too many PDF bookmarks." }
    val children = this@bookmarkRows.groupBy(PdfDocumentBookmark::parent)
    val visited = hashSetOf<Int>()
    fun append(parent: Int?, depth: Int) {
        for (bookmark in children[parent].orEmpty()) {
            require(depth < maxPdfBookmarkDepth && bookmark.id != 0 && visited.add(bookmark.id)) { "Invalid PDF bookmark tree." }
            add(PdfBookmarkRow(bookmark, depth))
            append(bookmark.id, depth + 1)
        }
    }
    append(null, 0)
    require(visited.size == this@bookmarkRows.size) { "Invalid PDF bookmark tree." }
}

internal fun List<PdfDocumentBookmark>.removeBookmark(id: Int): List<PdfDocumentBookmark> {
    val rows = bookmarkRows()
    val start = rows.indexOfFirst { it.bookmark.id == id }
    if (start < 0) return this
    val removed = rows.drop(start + 1).takeWhile { it.depth > rows[start].depth }.mapTo(hashSetOf(id)) { it.bookmark.id }
    return filterNot { it.id in removed }
}

internal fun List<PdfDocumentBookmark>.moveBookmark(id: Int, offset: Int): List<PdfDocumentBookmark> {
    val source = indexOfFirst { it.id == id }
    if (source < 0) return this
    val siblings = indices.filter { this[it].parent == this[source].parent }
    val target = siblings.getOrNull(siblings.indexOf(source) + offset) ?: return this
    return toMutableList().apply {
        this[source] = this[target]
        this[target] = this@moveBookmark[source]
    }
}
