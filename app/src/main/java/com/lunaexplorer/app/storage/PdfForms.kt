package com.lunaexplorer.app.storage

import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFWidget
import java.time.LocalDate
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

internal fun PdfEditDocument.updatePdfFormValue(changes: Map<PdfEditItemKey, String>, key: PdfEditItemKey,
    value: String): Map<PdfEditItemKey, String> {
    val field = pages.getOrNull(key.page)?.fields?.getOrNull(key.index) ?: return changes
    if (field.key != key || field.readOnly) return changes
    val button = field.button ?: return if (value == field.value) changes - key else changes + (key to value)
    val peers = pages.flatMap(PdfEditPageInfo::fields).filter { it.button?.group == button.group }
    val option = button.option.takeIf { value == "true" }
    val others = changes - peers.map(PdfEditField::key).toSet()
    if (peers.all { it.value == (option == it.button?.option).toString() }) return others
    val target = if (option == null) peers.firstOrNull { it.value == "true" && !it.readOnly }?.key ?: key else key
    return others + (target to value)
}

internal fun PdfEditDocument.pdfFormFieldValues(changes: Map<PdfEditItemKey, String>): Map<PdfEditItemKey, String> {
    val fields = pages.flatMap(PdfEditPageInfo::fields)
    val buttons = fields.mapNotNull { field -> field.button?.let { field.key to it } }.toMap()
    val picked = changes.mapNotNull { (key, value) -> buttons[key]?.let { it.group to it.option.takeIf { value == "true" } } }.toMap()
    return fields.associate { field ->
        val button = field.button
        val value = if (button != null && button.group in picked) (picked[button.group] == button.option).toString()
        else changes[field.key] ?: field.value
        field.key to value
    }
}

internal fun PdfEditDocument.pdfFormChangesForPage(page: Int, changes: Map<PdfEditItemKey, String>): Map<PdfEditItemKey, String> {
    if (changes.isEmpty()) return emptyMap()
    val groups = pages[page].fields.mapNotNullTo(hashSetOf()) { it.button?.group }
    return changes.filterKeys { key -> key.page == page || pages[key.page].fields.getOrNull(key.index)?.button?.group in groups }
}

internal fun PDFWidget.readPdfButton(): PdfEditButton? = `object`.usePdfObject { widget ->
    val group = widget.buttonGroup(0) ?: return@usePdfObject null
    val option = widget.get("AP").usePdfObject { appearance ->
        appearance.get("N").usePdfObject { it.onButtonOption() } ?: appearance.get("D").usePdfObject { it.onButtonOption() }
    }
    PdfEditButton(group, option ?: "Yes")
}

private fun PDFObject.buttonGroup(depth: Int): Int? {
    if (isNull || depth >= 32) return null
    if (get("T").usePdfObject { !it.isNull }) return asIndirect().takeIf { it > 0 }
    return get("Parent").usePdfObject { it.buttonGroup(depth + 1) }
}

private fun PDFObject.onButtonOption(): String? {
    if (!isDictionary) return null
    for (key in this) {
        val name = key.usePdfObject { it.asName() }
        if (name != null && name != "Off") return name
    }
    return null
}

private val acroDateAction = Regex("""\bAFDate_(?:Format|Keystroke)Ex\s*\(\s*['\"]([dmy ./,-]{1,32})['\"]""", RegexOption.IGNORE_CASE)
private val acroDateParts = Regex("d+|m+|y+|[ ./,-]+")
private val dateTokens = setOf("d", "dd", "m", "mm", "mmm", "mmmm", "yy", "yyyy")
private val dateNameParts = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[^a-zA-Z0-9]+")

internal fun declaredPdfDatePattern(action: String): String? {
    val pattern = acroDateAction.find(action.take(1024))?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return null
    val parts = acroDateParts.findAll(pattern).map { it.value }.filter { it.first().isLetter() }.toList()
    return pattern.takeIf { parts.size in 2..3 && parts.all { token -> token in dateTokens } && parts.distinctBy(String::first).size == parts.size }
}

internal fun PDFWidget.readPdfDatePattern(): String? = `object`.usePdfObject { widget ->
    widget.getInheritable("AA").usePdfObject { actions ->
        listOf("F", "K").firstNotNullOfOrNull { event ->
            actions.get(event).usePdfObject { action ->
                action.get("JS").usePdfObject { script ->
                    if (script.isString) declaredPdfDatePattern(script.asString().orEmpty()) else null
                }
            }
        }
    }
}

internal fun pdfDateFieldName(name: String): Boolean =
    name.split(dateNameParts).any { it.equals("date", true) || it.equals("dob", true) || it.equals("birthday", true) }

private val writtenDatePatterns = listOf("yyyy-mm-dd", "mm/dd/yyyy", "m/d/yyyy", "dd/mm/yyyy", "d/m/yyyy",
    "mm/dd/yy", "m/d/yy", "dd-mm-yyyy", "dd-mmm-yyyy", "dd.mm.yyyy", "mmmm d, yyyy", "mmm d, yyyy")

internal fun existingPdfDatePattern(value: String): String? = writtenDatePatterns.firstOrNull { parsePdfDate(value, it) != null }

internal fun formatPdfDate(date: LocalDate, pattern: String?): String = date.format(pdfDateFormatter(pattern))

internal fun parsePdfDate(value: String, pattern: String?): LocalDate? = try {
    LocalDate.parse(value, pdfDateFormatter(pattern))
} catch (_: DateTimeParseException) { null }

private fun pdfDateFormatter(pattern: String?) = DateTimeFormatterBuilder().parseCaseInsensitive().apply {
    for (part in acroDateParts.findAll(pattern ?: "yyyy-mm-dd")) {
        if (part.value == "yy") appendValueReduced(ChronoField.YEAR, 2, 2, 1950)
        else appendPattern(part.value.replace('y', 'u').replace('m', 'M'))
    }
    parseDefaulting(ChronoField.YEAR, LocalDate.now().year.toLong())
    parseDefaulting(ChronoField.MONTH_OF_YEAR, 1)
    parseDefaulting(ChronoField.DAY_OF_MONTH, 1)
}.toFormatter(Locale.US).withResolverStyle(ResolverStyle.STRICT)
