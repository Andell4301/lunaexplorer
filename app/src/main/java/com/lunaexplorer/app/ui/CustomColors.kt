package com.lunaexplorer.app.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.lunaexplorer.app.model.CustomTheme
import dev.snipme.highlights.model.SyntaxTheme

// Black and white have equal contrast at this relative luminance.
internal fun Color.usesLightInk() = luminance() < .17913f

private fun Color.ink() = if (usesLightInk()) Color.White else Color.Black
private fun Color.mix(other: Color, amount: Float) = other.copy(alpha = amount).compositeOver(this)
private fun contrast(a: Float, b: Float) = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)

// Check the rounded sRGB result at each step, keeping the closest readable mix.
private inline fun Color.adjust(towards: Color, accepts: (Float) -> Boolean): Color {
    if (accepts(luminance())) return this
    var low = 0f
    var high = 1f
    repeat(10) {
        val mid = (low + high) / 2
        if (accepts(mix(towards, mid).luminance())) high = mid else low = mid
    }
    return mix(towards, high)
}

// Code can appear directly on the background or inside a dialog. Resolve once per
// palette so scrolling a JSON tree never recalculates contrast for each row.
internal fun SyntaxTheme.readableOn(colors: ColorScheme): SyntaxTheme {
    val ink = colors.background.ink()
    val levels = listOf(colors.surface, colors.surfaceContainer, colors.surfaceContainerHigh).map { it.luminance() }
    fun token(rgb: Int, minimum: Float = 4.5f) = Color(rgb or 0xff000000.toInt()).adjust(ink) { level ->
        levels.all { contrast(level, it) >= minimum }
    }.toArgb() and 0xffffff
    return copy(
        code = token(code), keyword = token(keyword), string = token(string), literal = token(literal),
        comment = token(comment, 3f), multilineComment = token(multilineComment, 3f),
        metadata = token(metadata), punctuation = token(punctuation), mark = token(mark),
    )
}

internal fun ColorScheme.customColors(theme: CustomTheme): ColorScheme {
    val background = Color(theme.background)
    val ink = background.ink()
    val inkLevel = ink.luminance()
    fun surface(value: Color) = value.adjust(background) { contrast(it, inkLevel) >= 4.5f }

    val cards = surface(theme.cards?.let(::Color) ?: background.mix(ink, .06f))
    val low = surface(background.mix(cards, .55f))
    val high = surface(cards.mix(ink, .035f))
    val highest = surface(cards.mix(ink, .08f))
    val levels = listOf(background, low, cards, high, highest).map { it.luminance() }
    fun foreground(value: Color, minimum: Float = 4.5f) = value.adjust(ink) { level ->
        levels.all { contrast(it, level) >= minimum }
    }

    val text = foreground(theme.text?.let(::Color) ?: onSurface)
    val detail = foreground(text.mix(background, .25f))
    val accent = foreground(theme.accent?.let(::Color) ?: primary)
    val secondary = foreground(accent.mix(text, .35f))
    val tertiary = foreground(accent.mix(text, .65f))
    val danger = foreground(error)

    // Selected and hovered files keep their normal filename, detail and icon colors.
    val rowColors = listOf(text, detail, accent).map { it.luminance() }
    fun rowFill(tint: Color, amount: Float): Color {
        val fill = background.mix(tint, amount).adjust(background) { level ->
            rowColors.all { contrast(it, level) >= 4.5f }
        }
        // On mid-tone backgrounds a tint can lose all visible contrast. Move
        // away from the text instead, preserving a distinguishable selection.
        val separation = contrast(fill.luminance(), background.luminance())
        if (separation >= 1.15f) return fill
        val alternative = background.mix(if (ink == Color.White) Color.Black else Color.White, amount)
        return if (contrast(alternative.luminance(), background.luminance()) > separation) alternative else fill
    }

    val primaryFill = background.mix(accent, .28f)
    val selected = rowFill(secondary, .22f)
    val hovered = rowFill(accent, .32f)
    val dangerFill = background.mix(danger, .22f)
    return copy(
        background = background, onBackground = text, surface = background, onSurface = text,
        surfaceContainerLowest = background, surfaceContainerLow = low, surfaceContainer = cards,
        surfaceContainerHigh = high, surfaceContainerHighest = highest,
        surfaceBright = if (ink == Color.White) highest else background,
        surfaceDim = if (ink == Color.White) background else highest,
        surfaceVariant = high, onSurfaceVariant = detail,
        outline = foreground(text.mix(background, .48f), 3f), outlineVariant = background.mix(text, .21f),
        primary = accent, onPrimary = accent.ink(), surfaceTint = accent,
        primaryContainer = primaryFill, onPrimaryContainer = primaryFill.ink(),
        secondary = secondary, onSecondary = secondary.ink(),
        secondaryContainer = selected, onSecondaryContainer = text,
        tertiary = tertiary, onTertiary = tertiary.ink(),
        tertiaryContainer = hovered, onTertiaryContainer = text,
        error = danger, onError = danger.ink(), errorContainer = dangerFill, onErrorContainer = dangerFill.ink(),
        inverseSurface = text, inverseOnSurface = background,
        inversePrimary = accent.adjust(background) { contrast(it, text.luminance()) >= 4.5f },
    )
}
