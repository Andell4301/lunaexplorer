package com.lunaexplorer.core

import kotlinx.serialization.Serializable

enum class ProcedureFilterMode(val label: String) { ALL("All"), ANY("Any"), NONE("None") }

enum class ProcedureOperator(val label: String) {
    CONTAINS("Contains"), EQUALS("Equals"), STARTS_WITH("Starts with"), ENDS_WITH("Ends with"),
    PATTERN("Matches pattern"), REGEX("Regex"), AT_LEAST("At least"), AT_MOST("At most"),
    WITHIN_DAYS("Within days"), OLDER_THAN_DAYS("Older than days"),
}

private val textOperators = listOf(ProcedureOperator.CONTAINS, ProcedureOperator.EQUALS, ProcedureOperator.STARTS_WITH,
    ProcedureOperator.ENDS_WITH, ProcedureOperator.PATTERN, ProcedureOperator.REGEX)

enum class ProcedureField(
    val label: String,
    val operators: List<ProcedureOperator> = textOperators,
    val choices: List<String> = emptyList(),
) {
    NAME("Name"),
    EXTENSION("Extension", listOf(ProcedureOperator.EQUALS) + textOperators.filterNot { it == ProcedureOperator.EQUALS }),
    FILE_TYPE("File type", listOf(ProcedureOperator.EQUALS), ProcedureEntryKind.entries.map { it.label }),
    MIME_TYPE("MIME type"), RELATIVE_PATH("Relative path"), TAG("Tag"), COMMENT("Comment"),
    SIZE("Size (bytes)", listOf(ProcedureOperator.AT_LEAST, ProcedureOperator.AT_MOST, ProcedureOperator.EQUALS)),
    MODIFIED("Modified", listOf(ProcedureOperator.WITHIN_DAYS, ProcedureOperator.OLDER_THAN_DAYS)),
    HIDDEN("Hidden", listOf(ProcedureOperator.EQUALS), listOf("Yes", "No")),
}

@Serializable
data class ProcedureRule(
    val field: ProcedureField = ProcedureField.NAME,
    val operator: ProcedureOperator = ProcedureOperator.CONTAINS,
    val value: String = "",
) {
    internal fun validate() {
        require(operator in field.operators) { "Invalid filter operator" }
        require(value.isNotEmpty()) { "Enter a filter value" }
        require(field.choices.isEmpty() || value in field.choices) { "Choose a filter value" }
        if (field == ProcedureField.SIZE || field == ProcedureField.MODIFIED) {
            val limit = if (field == ProcedureField.SIZE) Long.MAX_VALUE else Long.MAX_VALUE / DAY
            require(value.toLongOrNull()?.let { it in 0..limit } == true) { "Enter a nonnegative whole number" }
        }
        if (operator == ProcedureOperator.REGEX) Regex(value)
    }
}

private const val DAY = 86_400_000L

@Serializable
data class ProcedureFilters(
    val mode: ProcedureFilterMode = ProcedureFilterMode.ALL,
    val rules: List<ProcedureRule> = emptyList(),
    val matchCase: Boolean = false,
) {
    fun validate() = rules.forEach { it.validate() }

    internal val needsAnnotations get() = rules.any { it.field == ProcedureField.TAG || it.field == ProcedureField.COMMENT }
    internal val needsPath get() = rules.any { it.field == ProcedureField.RELATIVE_PATH }

    internal fun tagPredicates(names: ProcedureNames) = rules.filter { it.field == ProcedureField.TAG }
        .map { RuleTest(it, names, matchCase)::text }

    internal fun matcher(names: ProcedureNames): (Entry, String, FileAnnotation?) -> Boolean {
        val tests = rules.map { RuleTest(it, names, matchCase) }
        return { entry, path, annotation ->
            when (mode) {
                ProcedureFilterMode.ALL -> tests.all { it.matches(entry, path, annotation) }
                ProcedureFilterMode.ANY -> tests.any { it.matches(entry, path, annotation) }
                ProcedureFilterMode.NONE -> tests.none { it.matches(entry, path, annotation) }
            }
        }
    }
}

private class RuleTest(rule: ProcedureRule, names: ProcedureNames, matchCase: Boolean) {
    private val field = rule.field
    private val operator = rule.operator
    private val ignoreCase = !matchCase
    private val value = if (operator == ProcedureOperator.PATTERN) names.expand(rule.value) else rule.value
    private val pattern = when (operator) {
        ProcedureOperator.REGEX -> Regex(value, if (matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE))
        else -> null
    }
    private val kind = if (field == ProcedureField.FILE_TYPE) ProcedureEntryKind.entries.first { it.label == value } else null
    private val number = when (field) {
        ProcedureField.SIZE -> value.toLong()
        ProcedureField.MODIFIED -> names.timeMillis - value.toLong() * DAY
        else -> 0L
    }

    fun matches(entry: Entry, path: String, annotation: FileAnnotation?): Boolean = when (field) {
        ProcedureField.NAME -> text(entry.name)
        ProcedureField.EXTENSION -> !entry.directory && text(entry.name.substringAfterLast('.', ""))
        ProcedureField.MIME_TYPE -> !entry.directory && text(entry.mimeType)
        ProcedureField.FILE_TYPE -> checkNotNull(kind).matches(entry)
        ProcedureField.RELATIVE_PATH -> text(path)
        ProcedureField.COMMENT -> annotation?.comment?.let(::text) == true
        ProcedureField.TAG -> annotation?.tags?.any(::text) == true
        ProcedureField.HIDDEN -> entry.hidden == (value == "Yes")
        ProcedureField.SIZE -> entry.size?.let {
            when (operator) {
                ProcedureOperator.AT_LEAST -> it >= number
                ProcedureOperator.AT_MOST -> it <= number
                else -> it == number
            }
        } == true
        ProcedureField.MODIFIED -> entry.modified?.let {
            if (operator == ProcedureOperator.WITHIN_DAYS) it >= number else it < number
        } == true
    }

    fun text(text: String): Boolean = when (operator) {
        ProcedureOperator.CONTAINS -> text.contains(value, ignoreCase)
        ProcedureOperator.EQUALS -> text.equals(value, ignoreCase)
        ProcedureOperator.STARTS_WITH -> text.startsWith(value, ignoreCase)
        ProcedureOperator.ENDS_WITH -> text.endsWith(value, ignoreCase)
        ProcedureOperator.PATTERN -> matchesProcedurePattern(value, text, ignoreCase)
        ProcedureOperator.REGEX -> checkNotNull(pattern).containsMatchIn(text)
        else -> error("Invalid text filter")
    }
}
