package com.lunaexplorer.app.ui

import android.text.Annotation
import android.text.Spanned
import androidx.media3.common.text.Cue

internal const val AUTHORED_ASS_CUE = "luna.subtitle.authoredAss"
internal val assOverrideBlocks = Regex("""\{[^}]*\}""")

private val authoredTag = Regex(
    """\\(?:pos|move|org|clip|iclip|fad|fade|t)\s*\(|\\(?:pbo|k[oft]?|K|fr[xyz]?|fa[xy])\s*[+-]?\d|\\p\s*[1-9]|\\an\s*[4-9](?!\d)|\\a\s*(?:[4-9]|1[01])(?!\d)|\\fn\s*@""",
)
private val transitionEffects = setOf("banner", "scroll up", "scroll down")
private val standardEventFields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")

internal class AssCaptionLayout {
    private val positionedStyles = mutableSetOf<String>()

    fun readStyles(header: String) {
        positionedStyles.clear()
        var inStyles = false
        var format = emptyList<String>()
        for (raw in header.lineSequence()) {
            val line = raw.removePrefix("\uFEFF").trimStart()
            when {
                line.startsWith('[') -> {
                    inStyles = line.trim().lowercase() in setOf("[v4+ styles]", "[v4 styles]")
                    format = emptyList()
                }
                inStyles && line.startsWith("Format:", ignoreCase = true) -> format = assFields(line)
                inStyles && line.startsWith("Style:", ignoreCase = true) -> {
                    val fields = line.substringAfter(':').split(',')
                    val name = fields.getOrNull(format.indexOf("name"))?.trim()?.lowercase() ?: continue
                    val alignment = fields.getOrNull(format.indexOf("alignment"))?.trim()?.toIntOrNull()
                    val font = fields.getOrNull(format.indexOf("fontname"))?.trimStart()
                    if (alignment != null && alignment > 3 || font?.startsWith('@') == true) positionedStyles += name
                }
            }
        }
    }

    fun isAuthored(text: String, style: String?, effect: String?): Boolean =
        style?.trim()?.lowercase() in positionedStyles ||
            effect?.substringBefore(';')?.trim()?.lowercase() in transitionEffects ||
            assOverrideBlocks.findAll(text).any { authoredTag.containsMatchIn(it.value) }
}

internal fun assFields(line: String): List<String> = line.substringAfter(':').split(',').map { it.trim().lowercase() }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun Cue.isAuthoredAssCue(): Boolean {
    val styled = text as? Spanned ?: return false
    return styled.getSpans(0, styled.length, Annotation::class.java).any { it.key == AUTHORED_ASS_CUE }
}

internal fun AssSubtitleData.authoredOnly(): AssSubtitleData? {
    val layout = AssCaptionLayout()
    val external = script
    if (external != null) {
        val original = external.decodeToString()
        layout.readStyles(original)
        var format = standardEventFields
        var inEvents = false
        var hasAuthored = false
        val filtered = buildString(original.length) {
            for (line in original.lineSequence()) {
                val trimmed = line.removePrefix("\uFEFF").trimStart()
                if (trimmed.startsWith('[')) {
                    inEvents = trimmed.trim().equals("[Events]", ignoreCase = true)
                } else if (inEvents && trimmed.startsWith("Format:", ignoreCase = true)) {
                    format = assFields(trimmed)
                } else if (inEvents && trimmed.startsWith("Dialogue:", ignoreCase = true)) {
                    val fields = trimmed.substringAfter(':').split(',', limit = format.size)
                    val text = fields.getOrNull(format.indexOf("text"))
                    if (line.startsWith("Dialogue:") && text != null && fields.size == format.size &&
                        !layout.isAuthored(text, fields.getOrNull(format.indexOf("style")), fields.getOrNull(format.indexOf("effect")))) continue
                    hasAuthored = true
                }
                appendLine(line)
            }
        }
        return if (hasAuthored) copy(script = filtered.encodeToByteArray()) else null
    }

    layout.readStyles(requireNotNull(codecPrivate).decodeToString())
    val authored = events.filter { event ->
        val fields = event.bytes.decodeToString().split(',', limit = 9)
        fields.size != 9 || layout.isAuthored(fields[8], fields[2], fields[7])
    }
    return if (authored.isEmpty()) null else copy(events = authored)
}
