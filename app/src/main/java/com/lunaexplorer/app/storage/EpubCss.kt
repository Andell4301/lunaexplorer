package com.lunaexplorer.app.storage

// MuPDF loads font-face sources but does not expand CSS imports.
internal fun epubCss(text: String, checkActive: () -> Unit, url: (String, Boolean) -> String?,
    importSheet: (String) -> String?): String? {
    var at = 0
    var last = 0
    var output: StringBuilder? = null
    var depth = 0
    var fontDepth = -1
    var sources = false
    fun replace(start: Int, end: Int, value: String) {
        val result = output ?: StringBuilder().also { output = it }
        if (result.length.toLong() + start - last + value.length + (text.length - end) > 8 * 1024 * 1024) return
        result.append(text, last, start).append(value)
        last = end
    }
    while (at < text.length) {
        checkActive()
        val ch = text[at]
        when {
            ch.isWhitespace() || text.startsWith("/*", at) -> at = skipCssSpace(text, at)
            ch == '"' || ch == '\'' -> at = cssStringEnd(text, at)
            ch == '{' -> { depth++; at++ }
            ch == '}' -> {
                if (depth == fontDepth) { fontDepth = -1; sources = false }
                depth--
                at++
            }
            ch == ';' -> { sources = false; at++ }
            ch == '@' && cssKeyword(text, at + 1, "import") -> {
                val start = skipCssSpace(text, at + 7)
                val ref = cssResource(text, start, allowString = true)
                if (ref == null) { at = start; continue }
                val media = skipCssSpace(text, ref.end)
                val tail = if (cssKeyword(text, media, "all")) skipCssSpace(text, media + 3)
                    else if (cssKeyword(text, media, "screen")) skipCssSpace(text, media + 6) else media
                if (tail == text.length || text[tail] == ';') {
                    val end = if (tail < text.length) tail + 1 else tail
                    val alias = url(ref.value, true)
                    val css = importSheet(ref.value)
                    if (css != null) replace(at, end, css) else if (alias != null) replace(ref.from, ref.to, alias)
                    at = end
                } else at = ref.end
            }
            ch == '@' && cssKeyword(text, at + 1, "font-face") -> {
                at = skipCssSpace(text, at + 10)
                if (text.getOrNull(at) == '{') fontDepth = depth + 1
            }
            depth == fontDepth && cssKeyword(text, at, "src") -> {
                at = skipCssSpace(text, at + 3)
                sources = text.getOrNull(at) == ':'
            }
            sources && cssKeyword(text, at, "url") -> {
                val ref = cssResource(text, at, allowString = false)
                if (ref == null) at += 3 else {
                    url(ref.value, false)?.let { replace(ref.from, ref.to, it) }
                    at = ref.end
                }
            }
            ch.isLetterOrDigit() || ch == '-' || ch == '_' -> {
                do { at++ } while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '-' || text[at] == '_'))
            }
            else -> at++
        }
    }
    return output?.append(text, last, text.length)?.toString()
}

private data class CssResource(val from: Int, val to: Int, val end: Int, val value: String)

private fun cssResource(text: String, start: Int, allowString: Boolean): CssResource? {
    var pos = start
    val function = cssKeyword(text, pos, "url") && text.getOrNull(pos + 3) == '('
    if (function) pos = skipCssSpace(text, pos + 4) else if (!allowString) return null
    val from: Int
    val to: Int
    val quote = text.getOrNull(pos)
    if (quote == '\'' || quote == '"') {
        from = pos + 1
        pos = cssStringEnd(text, pos)
        if (pos <= from || text[pos - 1] != quote) return null
        to = pos - 1
    } else {
        if (!function) return null
        from = pos
        while (pos < text.length && text[pos] != ')' && !text[pos].isWhitespace()) {
            if (text[pos] == '\\' && pos + 1 < text.length) pos++
            pos++
        }
        to = pos
    }
    if (function) {
        pos = skipCssSpace(text, pos)
        if (text.getOrNull(pos) != ')') return null
        pos++
    }
    val value = text.substring(from, to)
    return CssResource(from, to, pos, if ('\\' in value) cssUnescape(value) else value)
}

private fun cssKeyword(text: String, start: Int, keyword: String): Boolean {
    if (!text.regionMatches(start, keyword, 0, keyword.length, ignoreCase = true)) return false
    val next = text.getOrNull(start + keyword.length)
    return next == null || !next.isLetterOrDigit() && next != '-' && next != '_'
}

private fun skipCssSpace(text: String, start: Int): Int {
    var at = start
    while (at < text.length) {
        if (text[at].isWhitespace()) at++ else if (text.startsWith("/*", at)) {
            val end = text.indexOf("*/", at + 2)
            if (end < 0) return text.length
            at = end + 2
        } else break
    }
    return at
}

private fun cssStringEnd(text: String, from: Int): Int {
    var at = from + 1
    while (at < text.length) {
        val ch = text[at++]
        if (ch == text[from]) break
        if (ch == '\\' && at < text.length) at++
    }
    return at
}

private fun cssUnescape(value: String): String = buildString {
    var at = 0
    while (at < value.length) {
        val ch = value[at++]
        if (ch != '\\' || at == value.length) { append(ch); continue }
        val start = at
        while (at < value.length && at - start < 6 && value[at].digitToIntOrNull(16) != null) at++
        if (at == start) {
            val next = value[at++]
            if (next != '\r' && next != '\n' && next != '\u000c') append(next)
        } else {
            val code = value.substring(start, at).toInt(16)
            appendCodePoint(if (code in 1..0x10ffff && code !in 0xd800..0xdfff) code else 0xfffd)
            if (value.getOrNull(at)?.isWhitespace() == true) at++
        }
    }
}
