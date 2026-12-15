package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Accent
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.CustomTheme
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.ThemeMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class CustomThemeSettingsTransferTest {
    private val colors = CustomTheme(background = 0xFF07151D.toInt(), cards = 0xFF16323F.toInt(),
        accent = 0xFF72DDA1.toInt(), text = 0xFFE6F4FC.toInt())
    private val preferences = Preferences(theme = ThemeMode.CUSTOM, customTheme = colors,
        accent = Accent.CUSTOM, accentSeed = 0xFF8D3761.toInt())

    @Test fun `custom theme colors and the separate accent seed survive sessions and transfer`() {
        val units = setOf("appearance.theme", "appearance.customTheme", "appearance.accent", "appearance.accentSeed")
        for (mode in listOf(ThemeMode.CUSTOM, ThemeMode.LIGHT)) {
            val saved = preferences.copy(theme = mode)
            val session = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = saved)))
            assertEquals(saved, session.preferences)

            val document = TransferCodec.export(TransferSource(preferences = saved), units, "test", 0)
            val decoded = requireNotNull(TransferCodec.decode(TransferCodec.encode(document)))
            val current = TransferSource()
            val result = SettingsPreviewer.apply(SettingsPreviewer.of(decoded, current), current, units)
            assertEquals(saved, result.source.preferences)
        }
    }

    @Test fun `importing only the palette restores automatic colors without switching modes or accents`() {
        val automatic = CustomTheme(background = 0xFF082742.toInt())
        val units = setOf("appearance.customTheme")
        val document = TransferCodec.export(TransferSource(preferences = Preferences(customTheme = automatic)), units, "test", 0)
        val current = TransferSource(preferences = preferences.copy(theme = ThemeMode.DARK))
        val result = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, units)
        assertEquals(current.preferences.copy(customTheme = automatic), result.source.preferences)
    }

    @Test fun `missing and translucent colors cannot replace a saved palette`() {
        val current = TransferSource(preferences = preferences)
        val key = "appearance.customTheme"
        for (invalid in listOf(
            JsonObject(emptyMap()),
            JsonObject(mapOf("background" to JsonPrimitive(0x00446622))),
            JsonObject(mapOf("background" to JsonPrimitive(colors.background), "text" to JsonPrimitive(0x33663300))),
        )) {
            val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(key to invalid))
            val preview = SettingsPreviewer.of(document, current)
            assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
            assertEquals(current, SettingsPreviewer.apply(preview, current, setOf(key)).source)
        }
    }
}
