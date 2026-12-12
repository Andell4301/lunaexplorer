package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

object RichTextFormat {
    fun toHtml(bytes: ByteArray, checkActive: () -> Unit = {}): ByteArray =
        Reader(bytes, checkActive).read().encodeToByteArray()

    private enum class Destination { BODY, COLORS, IGNORE }

    private data class Style(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strike: Boolean = false,
        val size: Int? = null,
        val color: Int? = null,
        val baseline: Int = 0,
    )

    private data class Group(
        var destination: Destination = Destination.BODY,
        var style: Style = Style(),
        var fallbackLength: Int = 1,
        var charset: Charset = windows1252,
        var alignment: String = "left",
    )

    private class Reader(private val input: ByteArray, private val checkActive: () -> Unit) {
        private var index = 0
        private val groups = ArrayDeque<Group>()
        private var group = Group()
        private var fallback = 0
        private var header = false
        private val encoded = ByteArrayOutputStream()
        private val pending = StringBuilder()
        private val paragraph = StringBuilder()
        private val html = StringBuilder("<html><head><meta charset=\"utf-8\"></head><body>")
        private val colors = mutableListOf<Int?>()
        private var red: Int? = null
        private var green: Int? = null
        private var blue: Int? = null

        fun read(): String {
            while (index < input.size && peek() in whitespace) index++
            require(peek() == '{' && input.size - index >= 6 && input[index + 1].toInt() == '\\'.code &&
                input[index + 2].toInt() == 'r'.code && input[index + 3].toInt() == 't'.code &&
                input[index + 4].toInt() == 'f'.code) { "Invalid RTF document." }
            var tokens = 0
            while (index < input.size) {
                if ((tokens++ and 1023) == 0) checkActive()
                val next = take()
                when {
                    next == '{' -> {
                        flushText()
                        require(groups.size < 128) { "RTF nesting is too deep." }
                        groups.addLast(group)
                        group = group.copy()
                        fallback = 0
                    }
                    next == '}' -> {
                        flushText()
                        if (groups.size == 1) {
                            finishParagraph(allowEmpty = false)
                            while (index < input.size && peek() in whitespace) index++
                            require(index == input.size) { "Invalid RTF document." }
                        }
                        group = groups.removeLastOrNull() ?: throw IllegalArgumentException("Invalid RTF document.")
                        fallback = 0
                    }
                    next == '\\' -> control()
                    next == '\r' || next == '\n' -> Unit
                    group.destination == Destination.COLORS && next == ';' -> colorEntry()
                    else -> literal(next.code)
                }
            }
            require(groups.isEmpty() && header) { "Invalid RTF document." }
            return html.append("</body></html>").toString()
        }

        private fun control() {
            val symbol = take()
            if (symbol == '\'') {
                val high = take().digitToIntOrNull(16)
                val low = take().digitToIntOrNull(16)
                require(high != null && low != null) { "Invalid RTF escape." }
                literal(high * 16 + low)
                return
            }
            if (!symbol.isAsciiLetter()) {
                when (symbol) {
                    '*' -> {
                        flushText()
                        group.destination = Destination.IGNORE
                    }
                    '~' -> character('\u00a0')
                    '-' -> character('\u00ad')
                    '_' -> character('\u2011')
                    '{', '}', '\\' -> literal(symbol.code)
                    '\r', '\n' -> word("par", null)
                }
                return
            }
            val start = index - 1
            while (peek()?.isAsciiLetter() == true) index++
            val name = String(input, start, index - start, Charsets.US_ASCII)
            val numberStart = index
            if (peek() == '-') index++
            val digitStart = index
            while (peek()?.let { it in '0'..'9' } == true) index++
            val number = if (digitStart < index) String(input, numberStart, index - numberStart, Charsets.US_ASCII).toIntOrNull() else {
                index = numberStart
                null
            }
            if (peek() == ' ') index++
            word(name, number)
        }

        private fun word(name: String, value: Int?) {
            if (name == "bin") {
                require(value != null && value in 0..(input.size - index)) { "Invalid RTF binary data." }
                index += value
                return
            }
            if (group.destination == Destination.COLORS) {
                when (name) {
                    "red" -> red = value?.coerceIn(0, 255)
                    "green" -> green = value?.coerceIn(0, 255)
                    "blue" -> blue = value?.coerceIn(0, 255)
                }
                return
            }
            if (group.destination == Destination.IGNORE) return
            if (name in ignoredDestinations || name == "colortbl") {
                flushText()
                group.destination = if (name == "colortbl") Destination.COLORS else Destination.IGNORE
                return
            }
            val style = group.style
            when (name) {
                "rtf" -> header = groups.size == 1 && value == 1
                "ansicpg" -> {
                    flushEncoded()
                    group.charset = codePage(value)
                }
                "mac", "pc", "pca" -> {
                    flushEncoded()
                    group.charset = codePage(when (name) {
                        "mac" -> 10000
                        "pc" -> 437
                        else -> 850
                    })
                }
                "uc" -> group.fallbackLength = value?.coerceIn(0, 255) ?: 1
                "u" -> if (value != null && value in -32768..65535) {
                    flushEncoded()
                    pending.append(value.toChar())
                    fallback = group.fallbackLength
                }
                "par" -> finishParagraph()
                "line" -> {
                    flushText()
                    paragraph.append("<br>")
                }
                "tab" -> character('\t')
                "emdash" -> character('\u2014')
                "endash" -> character('\u2013')
                "emspace" -> character('\u2003')
                "enspace" -> character('\u2002')
                "bullet" -> character('\u2022')
                "lquote" -> character('\u2018')
                "rquote" -> character('\u2019')
                "ldblquote" -> character('\u201c')
                "rdblquote" -> character('\u201d')
                "ql", "qc", "qr", "qj", "pard" -> group.alignment = when (name) {
                    "qc" -> "center"
                    "qr" -> "right"
                    "qj" -> "justify"
                    else -> "left"
                }
                "plain" -> changeStyle(Style())
                "b" -> changeStyle(style.copy(bold = value != 0))
                "i" -> changeStyle(style.copy(italic = value != 0))
                "ul", "ulw", "uldb", "uld", "uldash", "ulwave" -> changeStyle(style.copy(underline = value != 0))
                "ulnone" -> changeStyle(style.copy(underline = false))
                "strike", "striked" -> changeStyle(style.copy(strike = value != 0))
                "fs" -> changeStyle(style.copy(size = value?.coerceIn(2, 288)))
                "cf" -> changeStyle(style.copy(color = value?.let(colors::getOrNull)))
                "sub" -> changeStyle(style.copy(baseline = -1))
                "super" -> changeStyle(style.copy(baseline = 1))
                "nosupersub" -> changeStyle(style.copy(baseline = 0))
            }
        }

        private fun colorEntry() {
            require(colors.size < 4096) { "The RTF color table is too large." }
            colors += if (red == null && green == null && blue == null) null
                else ((red ?: 0) shl 16) or ((green ?: 0) shl 8) or (blue ?: 0)
            red = null
            green = null
            blue = null
        }

        private fun changeStyle(style: Style) {
            if (style == group.style) return
            flushText()
            group.style = style
        }

        private fun literal(value: Int) {
            if (group.destination != Destination.BODY) return
            if (fallback > 0) fallback-- else encoded.write(value)
        }

        private fun character(value: Char) {
            if (group.destination != Destination.BODY) return
            if (fallback > 0) fallback-- else {
                flushEncoded()
                pending.append(value)
            }
        }

        private fun flushEncoded() {
            if (encoded.size() == 0) return
            pending.append(encoded.toString(group.charset.name()))
            encoded.reset()
        }

        private fun flushText() {
            flushEncoded()
            if (pending.isEmpty()) return
            val style = group.style
            if (style.size != null || style.color != null) {
                paragraph.append("<span style=\"")
                style.size?.let { paragraph.append("font-size:").append(it / 2.0).append("pt;") }
                style.color?.let { paragraph.append("color:#").append(it.toString(16).padStart(6, '0')).append(';') }
                paragraph.append("\">")
            }
            if (style.bold) paragraph.append("<b>")
            if (style.italic) paragraph.append("<i>")
            if (style.underline) paragraph.append("<u>")
            if (style.strike) paragraph.append("<s>")
            if (style.baseline == 1) paragraph.append("<sup>")
            if (style.baseline == -1) paragraph.append("<sub>")
            for (char in pending) {
                when (char) {
                    '&' -> paragraph.append("&amp;")
                    '<' -> paragraph.append("&lt;")
                    '>' -> paragraph.append("&gt;")
                    '\t' -> paragraph.append("&nbsp;&nbsp;&nbsp;&nbsp;")
                    else -> if (char >= ' ') paragraph.append(char) else Unit
                }
            }
            if (style.baseline == -1) paragraph.append("</sub>")
            if (style.baseline == 1) paragraph.append("</sup>")
            if (style.strike) paragraph.append("</s>")
            if (style.underline) paragraph.append("</u>")
            if (style.italic) paragraph.append("</i>")
            if (style.bold) paragraph.append("</b>")
            if (style.size != null || style.color != null) paragraph.append("</span>")
            pending.clear()
            checkOutput()
        }

        private fun finishParagraph(allowEmpty: Boolean = true) {
            flushText()
            if (paragraph.isEmpty() && !allowEmpty) return
            html.append("<p style=\"text-align:").append(group.alignment).append("\">")
            if (paragraph.isEmpty()) html.append("<br>") else html.append(paragraph)
            html.append("</p>")
            paragraph.clear()
            checkOutput()
        }

        private fun checkOutput() {
            require(html.length + paragraph.length <= 16 * 1024 * 1024) { "This document is too large to preview." }
        }

        private fun peek(): Char? = input.getOrNull(index)?.let { (it.toInt() and 255).toChar() }

        private fun take(): Char = (peek() ?: throw IllegalArgumentException("Incomplete RTF document.")).also { index++ }
    }

    private val windows1252 = Charset.forName("windows-1252")
    private val whitespace = setOf(' ', '\t', '\r', '\n')
    private val ignoredDestinations = setOf(
        "fonttbl", "filetbl", "stylesheet", "info", "pict", "object", "objdata", "nonshppict", "shppict",
        "header", "headerf", "headerl", "headerr", "footer", "footerf", "footerl", "footerr", "annotation",
        "footnote", "listtable", "listoverridetable", "revtbl", "generator", "fldinst", "xmlnstbl",
    )

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    private fun codePage(number: Int?): Charset {
        val name = when (number) {
            65001 -> "UTF-8"
            10000 -> "MacRoman"
            932 -> "windows-31j"
            936 -> "GBK"
            949 -> "x-windows-949"
            950 -> "Big5"
            in 1250..1258 -> "windows-$number"
            437, 850 -> "IBM$number"
            else -> return windows1252
        }
        return if (Charset.isSupported(name)) Charset.forName(name) else windows1252
    }
}
