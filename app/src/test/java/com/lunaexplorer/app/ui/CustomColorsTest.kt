package com.lunaexplorer.app.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.lunaexplorer.app.model.CustomTheme
import com.lunaexplorer.app.model.SyntaxScheme
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CustomColorsTest {
    @Test fun `readable choices retain all four colors and automatic accent uses the base scheme`() {
        val custom = CustomTheme(0xff132123.toInt(), 0xff193133.toInt(), 0xff9bdcc1.toInt(), 0xfff7f1e3.toInt())
        val base = darkColorScheme(primary = Color(0xffffddaa))
        val colors = base.customColors(custom)
        assertEquals(custom.background, colors.background.toArgb())
        assertEquals(custom.cards, colors.surfaceContainer.toArgb())
        assertEquals(custom.text, colors.onSurface.toArgb())
        assertEquals(custom.accent, colors.primary.toArgb())
        assertEquals(base.primary, base.customColors(custom.copy(accent = null)).primary)
    }

    @Test fun `selection and syntax colors stand out on medium backgrounds`() {
        for (gray in listOf(0x74, 0x75, 0x76, 0x77, 0x90)) {
            val bg = Color(gray, gray, gray)
            val dark = bg.usesLightInk()
            val colors = (if (dark) darkColorScheme() else lightColorScheme())
                .customColors(CustomTheme(background = bg.toArgb()))
            readable(bg, colors.secondaryContainer, minimum = 1.15f)
            readable(bg, colors.tertiaryContainer, minimum = 1.15f)
            for (scheme in SyntaxScheme.entries) {
                val tokens = scheme.theme(dark).readableOn(colors)
                for (surface in listOf(bg, colors.surfaceContainerHigh)) {
                    for (rgb in listOf(tokens.code, tokens.keyword, tokens.literal, tokens.mark,
                        tokens.metadata, tokens.punctuation, tokens.string)) {
                        readable(surface, Color(rgb or 0xff000000.toInt()))
                    }
                    readable(surface, Color(tokens.comment or 0xff000000.toInt()), minimum = 3f)
                }
            }
        }
    }

    @Test fun `mixed and extreme colors keep file rows and controls readable across all surfaces`() {
        val light = lightColorScheme()
        val dark = darkColorScheme()
        val random = Random(61)
        fun color() = random.nextInt() or 0xff000000.toInt()
        val examples = (0..255).map {
            val gray = Color(it, it, it).toArgb()
            CustomTheme(gray, gray.inv() or 0xff000000.toInt(), gray, gray)
        } + List(200) { CustomTheme(color(), color(), color(), color()) }
        for (theme in examples) {
            val base = if (Color(theme.background).usesLightInk()) dark else light
            val palette = base.customColors(theme)
            with(palette) {
                assertEquals(theme.background, surface.toArgb())
                assertEquals(theme.background, background.toArgb())
                for (fill in listOf(background, surfaceContainerLow, surfaceContainer, surfaceContainerHigh,
                    surfaceContainerHighest, secondaryContainer, tertiaryContainer)) {
                    readable(fill, onSurface)
                    readable(fill, onSurfaceVariant)
                    readable(fill, primary)
                }
                readable(surface, error)
                readable(surfaceContainer, outline, minimum = 3f)
                readable(primary, onPrimary)
                readable(primaryContainer, onPrimaryContainer)
                readable(secondaryContainer, onSecondaryContainer)
                readable(tertiaryContainer, onTertiaryContainer)
                readable(errorContainer, onErrorContainer)
                readable(inverseSurface, inversePrimary)
            }
        }
    }

    private fun readable(fill: Color, text: Color, minimum: Float = 4.5f) {
        val a = fill.luminance()
        val b = text.luminance()
        val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
        assertTrue("$text on $fill has contrast $ratio", ratio >= minimum)
    }
}
