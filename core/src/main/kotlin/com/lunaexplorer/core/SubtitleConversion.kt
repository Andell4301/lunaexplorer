package com.lunaexplorer.core

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PushbackInputStream
import java.io.Reader
import java.nio.charset.CharacterCodingException

enum class SubtitleConversionFormat(val label: String, val extension: String, val mimeType: String) {
    SRT("SRT", "srt", "application/x-subrip"),
    VTT("WebVTT", "vtt", "text/vtt");

    companion object {
        fun forEntry(entry: Entry): SubtitleConversionFormat? {
            if (entry.directory || Capability.READ !in entry.capabilities) return null
            val extension = entry.name.substringAfterLast('.', "").lowercase()
            val mime = entry.mimeType.substringBefore(';').trim().lowercase()
            return entries.firstOrNull { it.extension == extension }
                ?: entries.firstOrNull { it.mimeType == mime }
        }
    }
}

fun convertSubtitle(
    source: InputStream,
    from: SubtitleConversionFormat,
    to: SubtitleConversionFormat,
    output: OutputStream,
    checkCancelled: () -> Unit = {},
) {
    require(from != to)
    try {
        checkCancelled()
        val lines = SubtitleLines(subtitleReader(source, from), checkCancelled)
        val writer = OutputStreamWriter(output, Charsets.UTF_8.newEncoder()).buffered()
        if (from == SubtitleConversionFormat.VTT) readWebVttHeader(lines)
        if (to == SubtitleConversionFormat.VTT) writer.append("WEBVTT\n\n")
        var cue = 0
        var lastStart = 0L
        var nextNumber = 1
        val identifiers = HashSet<String>()
        while (true) {
            checkCancelled()
            val first = lines.nextBlock() ?: break
            if (from == SubtitleConversionFormat.VTT && first.isWebVttNote()) {
                while (lines.next()?.isNotEmpty() == true) Unit
                continue
            }
            if (from == SubtitleConversionFormat.VTT && first.trimEnd() in setOf("STYLE", "REGION")) {
                throw IOException("WebVTT styles and regions cannot be converted to SRT")
            }
            if (++cue > MAX_SUBTITLE_CUES) throw IOException("Too many subtitle cues")
            val identifier = first.takeUnless { "-->" in it }
            val timingLine = if (identifier == null) first else lines.next() ?: invalidSubtitleCue(cue)
            if (from == SubtitleConversionFormat.SRT && identifier != null && !identifier.isSubtitleNumber()) {
                invalidSubtitleCue(cue)
            }
            val timing = readSubtitleTiming(timingLine, from, cue)
            if (to == SubtitleConversionFormat.VTT && timing.start < lastStart) {
                throw IOException("WebVTT requires subtitle cues in time order")
            }
            lastStart = timing.start
            val targetId = if (to == SubtitleConversionFormat.VTT) {
                identifier?.let { if (identifiers.add(it)) it else "cue-$cue" }
            } else {
                val preferred = identifier?.takeIf(String::isSubtitleNumber)
                if (preferred != null && identifiers.add(preferred)) preferred
                else {
                    var number = maxOf(cue, nextNumber)
                    while (!identifiers.add(number.toString())) number++
                    nextNumber = number + 1
                    number.toString()
                }
            }
            if (targetId != null) writer.appendLine(targetId)
            val separator = if (to == SubtitleConversionFormat.VTT) '.' else ','
            writer.append(timing.start.subtitleTimestamp(separator)).append(" --> ")
                .appendLine(timing.end.subtitleTimestamp(separator))

            val formatting = SubtitleFormatting(cue)
            while (true) {
                val line = lines.next()?.takeIf(String::isNotEmpty) ?: break
                writer.appendLine(formatting.convert(line))
            }
            formatting.finish()
            writer.appendLine()
        }
        checkCancelled()
        writer.flush()
    } catch (error: CharacterCodingException) {
        throw IOException("Subtitle text is not valid Unicode", error)
    }
}

private fun subtitleReader(source: InputStream, from: SubtitleConversionFormat): Reader {
    val input = PushbackInputStream(source, 3)
    val header = ByteArray(3)
    var length = 0
    while (length < header.size) {
        val byte = input.read()
        if (byte < 0) break
        header[length++] = byte.toByte()
    }
    val utf8Bom = length == 3 && header.contentEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
    val utf16LeBom = length >= 2 && header[0] == 0xFF.toByte() && header[1] == 0xFE.toByte()
    val utf16BeBom = length >= 2 && header[0] == 0xFE.toByte() && header[1] == 0xFF.toByte()
    if (from == SubtitleConversionFormat.VTT && (utf16LeBom || utf16BeBom)) throw IOException("WebVTT requires UTF-8 text")
    val skip = when {
        utf8Bom -> 3
        utf16LeBom || utf16BeBom -> 2
        else -> 0
    }
    input.unread(header, skip, length - skip)
    val charset = when {
        utf16LeBom -> Charsets.UTF_16LE
        utf16BeBom -> Charsets.UTF_16BE
        else -> Charsets.UTF_8
    }
    return InputStreamReader(input, charset.newDecoder()).buffered()
}

private class SubtitleLines(private val reader: Reader, private val checkCancelled: () -> Unit) {
    private var readCount = 0
    private var character = read()

    fun nextBlock(): String? {
        while (true) {
            val line = next() ?: return null
            if (line.isNotEmpty()) return line
        }
    }

    fun next(): String? {
        if (character == -1) return null
        return buildString {
            while (character != -1 && character != '\r'.code && character != '\n'.code) {
                if (length == MAX_SUBTITLE_LINE) throw IOException("A subtitle line is too long")
                append(character.toChar())
                character = read()
            }
            if (character == '\r'.code) character = read()
            if (character == '\n'.code) character = read()
        }
    }

    private fun read(): Int {
        if (readCount++ % 4096 == 0) checkCancelled()
        return reader.read()
    }
}

private fun readWebVttHeader(lines: SubtitleLines) {
    val signature = lines.next().orEmpty()
    if ((signature != "WEBVTT" && !signature.startsWith("WEBVTT ") && !signature.startsWith("WEBVTT\t")) ||
        "-->" in signature) {
        throw IOException("Missing WebVTT header")
    }
    if (lines.next()?.isNotEmpty() == true) throw IOException("WebVTT header instructions cannot be converted to SRT")
}

private fun String.isWebVttNote(): Boolean = this == "NOTE" || startsWith("NOTE ") || startsWith("NOTE\t")

private fun String.isSubtitleNumber(): Boolean =
    length in 1..10 && all { it in '0'..'9' } && toIntOrNull() != null

private data class SubtitleTiming(val start: Long, val end: Long)

private fun readSubtitleTiming(line: String, format: SubtitleConversionFormat, cue: Int): SubtitleTiming {
    val pattern = if (format == SubtitleConversionFormat.SRT) SRT_TIMING else VTT_TIMING
    val parts = pattern.matchEntire(line)?.groupValues ?: invalidSubtitleCue(cue)
    if (parts[3].any { it != ' ' && it != '\t' }) {
        throw IOException("Subtitle cue $cue has positioning or timing settings that cannot be converted")
    }
    val start = parseSubtitleTimestamp(parts[1], cue)
    val end = parseSubtitleTimestamp(parts[2], cue)
    if (end <= start) invalidSubtitleCue(cue)
    return SubtitleTiming(start, end)
}

private fun parseSubtitleTimestamp(timestamp: String, cue: Int): Long {
    val parts = timestamp.split(':', '.', ',')
    val hours = if (parts.size == 4) parts[0].toLongOrNull() ?: invalidSubtitleCue(cue) else 0
    val withinHour = (parts[parts.size - 3].toInt() * 60 + parts[parts.size - 2].toInt()) * 1000 +
        parts.last().toInt()
    if (hours > (Long.MAX_VALUE - withinHour) / 3_600_000) invalidSubtitleCue(cue)
    return hours * 3_600_000 + withinHour
}

private fun Long.subtitleTimestamp(separator: Char): String {
    val hours = (this / 3_600_000).toString().padStart(2, '0')
    val minutes = (this / 60_000 % 60).toString().padStart(2, '0')
    val seconds = (this / 1000 % 60).toString().padStart(2, '0')
    val milliseconds = (this % 1000).toString().padStart(3, '0')
    return "$hours:$minutes:$seconds$separator$milliseconds"
}

private class SubtitleFormatting(private val cue: Int) {
    private val tags = ArrayDeque<String>()

    fun convert(line: String): String = buildString {
        var index = 0
        while (index < line.length) {
            val character = line[index]
            val next = line.getOrNull(index + 1)
            when {
                character == '<' && next != null && (next.isLetter() || next in "/!?" ||
                    next in '0'..'9' && VTT_CUE_TIMESTAMP.matchAt(line, index) != null) -> {
                    val end = line.indexOf('>', index + 1)
                    if (end < 0) unsupported()
                    val tag = line.substring(index + 1, end).lowercase()
                    val name = tag.removePrefix("/")
                    if (name !in SHARED_SUBTITLE_TAGS) unsupported()
                    if (tag.startsWith('/')) {
                        if (tags.removeLastOrNull() != name) unsupported()
                    } else {
                        if (tags.size == 128) unsupported()
                        tags.addLast(name)
                    }
                    append('<').append(tag).append('>')
                    index = end
                }
                character == '<' -> append("&lt;")
                character == '>' -> append("&gt;")
                character == '&' -> {
                    val entity = SUBTITLE_ENTITY.matchAt(line, index)?.value
                    if (entity == null) append("&amp;") else {
                        if (!sharedSubtitleEntity(entity)) unsupported()
                        append(entity)
                        index += entity.length - 1
                    }
                }
                character == '{' && next == '\\' -> unsupported()
                character.code < 32 && character != '\t' -> invalidSubtitleCue(cue)
                else -> append(character)
            }
            index++
        }
    }

    fun finish() {
        if (tags.isNotEmpty()) unsupported()
    }

    private fun unsupported(): Nothing = throw IOException("Subtitle cue $cue contains formatting that cannot be converted")
}

private fun sharedSubtitleEntity(entity: String): Boolean {
    if (entity in SHARED_SUBTITLE_ENTITIES) return true
    if (!entity.startsWith("&#")) return false
    val number = entity.substring(2, entity.lastIndex)
    val value = if (number.startsWith('x', ignoreCase = true)) number.substring(1).toIntOrNull(16) else number.toIntOrNull()
    return value != null && value in 0x20..0x10FFFF && value !in 0x7F..0x9F && value !in 0xD800..0xDFFF
}

private fun invalidSubtitleCue(cue: Int): Nothing = throw IOException("Invalid subtitle cue $cue")

private const val MAX_SUBTITLE_LINE = 128 * 1024
private const val MAX_SUBTITLE_CUES = 250_000
private const val SRT_TIME = "[0-9]{2,}:[0-5][0-9]:[0-5][0-9][,.][0-9]{3}"
private const val VTT_TIME = "(?:[0-9]{2,}:)?[0-5][0-9]:[0-5][0-9]\\.[0-9]{3}"
private val SRT_TIMING = Regex("[ \t]*($SRT_TIME)[ \t]*-->[ \t]*($SRT_TIME)(.*)")
private val VTT_TIMING = Regex("($VTT_TIME)[ \t]+-->[ \t]+($VTT_TIME)(.*)")
private val VTT_CUE_TIMESTAMP = Regex("<$VTT_TIME>")
private val SHARED_SUBTITLE_TAGS = setOf("b", "i", "u")
private val SHARED_SUBTITLE_ENTITIES = setOf("&amp;", "&lt;", "&gt;", "&nbsp;", "&lrm;", "&rlm;", "&quot;", "&apos;")
private val SUBTITLE_ENTITY = Regex("&(?:#[0-9]{1,8}|#[xX][0-9a-fA-F]{1,8}|[a-zA-Z][a-zA-Z0-9]{0,31});")
