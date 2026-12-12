package com.lunaexplorer.core

import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.Writer
import java.nio.charset.CharacterCodingException

enum class TableConversionFormat(val label: String, val extension: String, val mimeType: String) {
    CSV("CSV", "csv", "text/csv"),
    TSV("TSV", "tsv", "text/tab-separated-values"),
    JSON("JSON", "json", "application/json");

    companion object {
        fun forEntry(entry: Entry): TableConversionFormat? {
            if (entry.directory || Capability.READ !in entry.capabilities) return null
            val extension = entry.name.substringAfterLast('.', "").lowercase()
            val mime = entry.mimeType.substringBefore(';').trim().lowercase()
            return entries.firstOrNull { it.extension == extension }
                ?: entries.firstOrNull { it.mimeType == mime }
                ?: JSON.takeIf { mime == "text/json" }
        }
    }
}

fun convertTable(source: InputStream, from: TableConversionFormat, to: TableConversionFormat, output: OutputStream,
    checkCancelled: () -> Unit = {}) {
    require(from != to)
    val reader = InputStreamReader(source, Charsets.UTF_8.newDecoder()).buffered()
    val writer = OutputStreamWriter(output, Charsets.UTF_8.newEncoder()).buffered()
    try {
        val input = TableInput(reader, from, checkCancelled)
        val target = TableOutput(writer, to)
        if (from == TableConversionFormat.JSON) input.readJson(target) else input.readDelimited(target)
        target.finish()
        checkCancelled()
    } catch (error: CharacterCodingException) {
        throw IOException("Table text contains invalid Unicode", error)
    }
}

private class TableInput(private val input: Reader, private val format: TableConversionFormat,
    private val checkCancelled: () -> Unit) {
    private var readCount = 0
    private var character: Char? = null
    private var row = 1

    init {
        advance()
        take('\uFEFF')
    }

    fun readDelimited(target: TableOutput) {
        val separator = format.separator
        while (character != null) {
            target.startRow()
            do {
                target.writeCell(delimitedCell(separator))
            } while (take(separator))
            if (take('\r')) take('\n') else if (character != null && !take('\n')) malformed()
            target.endRow()
            row++
        }
    }

    private fun delimitedCell(separator: Char): String = buildString {
        val quoted = take('"')
        while (true) {
            val value = character
            if (value == null) {
                if (quoted) malformed()
                break
            }
            if (!quoted && (value == separator || value == '\r' || value == '\n')) break
            advance()
            if (value == '"') {
                if (!quoted) malformed()
                if (!take('"')) break
            }
            appendCellCharacter(value)
        }
    }

    fun readJson(target: TableOutput) {
        expectJson('[')
        if (!takeJson(']')) {
            do {
                expectJson('[')
                target.startRow()
                if (!takeJson(']')) {
                    do {
                        target.writeCell(jsonCell())
                    } while (takeJson(','))
                    expectJson(']')
                }
                target.endRow()
                row++
            } while (takeJson(','))
            expectJson(']')
        }
        skipJsonWhitespace()
        if (character != null) malformed()
    }

    private fun jsonCell(): String = buildString {
        expectJson('"')
        while (!take('"')) {
            val value = readCharacter()
            if (value.code < 0x20) malformed()
            appendCellCharacter(if (value == '\\') jsonEscape() else value)
        }
    }

    private fun jsonEscape(): Char = when (val escaped = readCharacter()) {
        '"', '\\', '/' -> escaped
        'b' -> '\b'
        'f' -> '\u000C'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            var code = 0
            repeat(4) {
                val value = readCharacter()
                val digit = when (value) {
                    in '0'..'9' -> value - '0'
                    in 'a'..'f' -> value - 'a' + 10
                    in 'A'..'F' -> value - 'A' + 10
                    else -> malformed()
                }
                code = (code shl 4) + digit
            }
            code.toChar()
        }
        else -> malformed()
    }

    private fun StringBuilder.appendCellCharacter(value: Char) {
        if (length == 4 * 1024 * 1024) throw IOException("A table cell is too large")
        append(value)
    }

    private fun readCharacter(): Char = (character ?: malformed()).also { advance() }

    private fun skipJsonWhitespace() {
        while (character == ' ' || character == '\t' || character == '\r' || character == '\n') advance()
    }

    private fun expectJson(required: Char) {
        if (!takeJson(required)) malformed()
    }

    private fun takeJson(required: Char): Boolean {
        skipJsonWhitespace()
        return take(required)
    }

    private fun take(required: Char): Boolean {
        if (character != required) return false
        advance()
        return true
    }

    private fun advance() {
        if (readCount++ % 4096 == 0) checkCancelled()
        character = input.read().takeIf { it >= 0 }?.toChar()
    }

    private fun malformed(): Nothing {
        throw IOException(if (format == TableConversionFormat.JSON) "JSON tables must contain arrays of string cells" else
            "Invalid ${format.label} at row $row")
    }
}

private class TableOutput(private val output: Writer, private val format: TableConversionFormat) {
    private var firstRow = true
    private var firstCell = true

    init {
        if (format == TableConversionFormat.JSON) output.append('[')
    }

    fun startRow() {
        if (format == TableConversionFormat.JSON) {
            if (!firstRow) output.append(',')
            output.append('[')
        }
        firstRow = false
        firstCell = true
    }

    fun writeCell(value: String) {
        if (format == TableConversionFormat.JSON) {
            if (!firstCell) output.append(',')
            output.append(JsonPrimitive(value).toString())
        } else {
            val separator = format.separator
            if (!firstCell) output.append(separator)
            if (value.isEmpty() || value.first() == '\uFEFF' || value.any { it == separator || it == '"' || it == '\r' || it == '\n' }) {
                output.append('"')
                for (character in value) {
                    if (character == '"') output.append('"')
                    output.append(character)
                }
                output.append('"')
            } else output.append(value)
        }
        firstCell = false
    }

    fun endRow() {
        if (format == TableConversionFormat.JSON) {
            output.append(']')
        } else {
            if (firstCell) throw IOException("${format.label} rows need at least one cell")
            output.append("\r\n")
        }
    }

    fun finish() {
        if (format == TableConversionFormat.JSON) output.append("]\n")
        output.flush()
    }
}

private val TableConversionFormat.separator: Char
    get() = if (this == TableConversionFormat.CSV) ',' else '\t'
