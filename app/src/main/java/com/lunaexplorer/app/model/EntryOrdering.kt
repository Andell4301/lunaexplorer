package com.lunaexplorer.app.model

import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NaturalOrder
import com.lunaexplorer.core.SectionRun

internal fun Preferences.entryOrdering(filter: String = "", extensions: Set<String> = emptySet()) =
    EntryOrdering(sort, descending, showHidden, sections, filter, extensions)

internal val BrowserState.entryOrdering: EntryOrdering
    get() = folderPreferences.entryOrdering(filter, extensions)

internal data class EntryOrdering(
    val sort: SortOrder,
    val descending: Boolean,
    val showHidden: Boolean,
    val sections: Boolean,
    val filter: String,
    val extensions: Set<String>,
) {
    fun rows(entries: List<Entry>, presorted: Boolean, category: Boolean): Pair<List<Entry>, List<SectionRun>> {
        val visible = if (presorted) entries else filterAndSort(entries)
        // The media index supplies category results in modification-date order.
        val sectionSort = if (category) SortOrder.MODIFIED else sort
        val runs = if (sections && visible.isNotEmpty()) sectionsOf(visible, sectionSort) else emptyList()
        return visible to runs
    }

    private fun filterAndSort(entries: List<Entry>): List<Entry> {
        val comparator = when (sort) {
            SortOrder.NAME -> compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
            SortOrder.SIZE -> compareBy<Entry> { it.size ?: -1L }
            SortOrder.MODIFIED -> compareBy<Entry> { it.modified ?: -1L }
            SortOrder.TYPE -> compareBy<Entry> { it.mimeType }
            SortOrder.EXTENSION -> compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) {
                it.name.substringAfterLast('.', "")
            }
            SortOrder.NATURAL -> NaturalOrder
        }.thenBy { it.name }.let { if (descending) it.reversed() else it }
        val term = filter.trim()
        return entries.asSequence()
            .filter { showHidden || !it.hidden }
            .filter { term.isEmpty() || it.name.contains(term, ignoreCase = true) }
            .filter { extensions.isEmpty() || it.name.substringAfterLast('.', "").lowercase() in extensions }
            .sortedWith(compareByDescending<Entry> { it.directory }.then(comparator))
            .toList()
    }
}
