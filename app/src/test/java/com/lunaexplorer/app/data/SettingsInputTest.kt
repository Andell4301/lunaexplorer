package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsInputTest {
    @Test fun `the emoji font opt-in survives a selective settings import and a restart`() {
        val ids = setOf("advanced.requestEmojiFontOnStartup")
        val enabled = TransferSource(preferences = Preferences(requestEmojiFontOnStartup = true))
        val document = TransferCodec.export(enabled, ids, "test", 0)
        val previous = SessionCodec.decode("""{"preferences":{"showHidden":true}}""")
        val current = TransferSource(preferences = previous.preferences)
        val preview = SettingsPreviewer.of(document, current)

        assertFalse(SettingsPreviewer.apply(preview, current, emptySet()).source.preferences.requestEmojiFontOnStartup)
        val imported = SettingsPreviewer.apply(preview, current, ids).source.preferences
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported)))
        assertTrue(reopened.preferences.requestEmojiFontOnStartup)
        assertTrue(reopened.preferences.showHidden)
    }

    @Test fun `an import replaces existing defaults in place and appends new entries in file order`() {
        val id = "defaults.apps"
        val kept = OpenDefault("ext:md", "reader", "", "")
        val old = OpenDefault("ext:txt", "old", "", "")
        val replacement = old.copy(target = "first")
        val added = OpenDefault("ext:log", "viewer", "", "")
        val another = added.copy(target = "editor")
        val current = TransferSource(openDefaults = listOf(kept, old))
        val incoming = TransferSource(openDefaults = listOf(added, replacement, old.copy(target = "second"), another))
        val document = TransferCodec.export(incoming, setOf(id), "test", 0)

        val preview = SettingsPreviewer.of(document, current)
        val result = SettingsPreviewer.apply(preview, current, setOf(id))

        assertEquals(listOf(kept, replacement, added, another), result.source.openDefaults)
    }

    @Test fun `a malformed scalar setting does not prevent other settings from importing`() {
        val source = TransferSource()
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "files.showHidden" to JsonArray(emptyList()),
            "files.descending" to JsonPrimitive(true),
        ))

        val preview = SettingsPreviewer.of(document, source)
        val result = SettingsPreviewer.apply(preview, source, document.values.keys)

        assertEquals(TransferVerdict.UNREADABLE, preview.rows.single { it.id == "files.showHidden" }.verdict)
        assertEquals(1, result.refused.size)
        assertEquals(source.preferences.copy(descending = true), result.source.preferences)
    }

    @Test fun `nontext credentials cannot replace stored passwords or keys`() {
        val source = TransferSource(passwords = mapOf("nas" to "password"), b2Keys = mapOf("cloud" to "key"))
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "network.smbPasswords" to JsonObject(mapOf("nas" to JsonArray(emptyList()))),
            "network.b2Keys" to JsonObject(mapOf("cloud" to JsonPrimitive(false))),
        ))

        val preview = SettingsPreviewer.of(document, source)
        val result = SettingsPreviewer.apply(preview, source, document.values.keys)

        assertTrue(preview.rows.all { it.verdict == TransferVerdict.UNREADABLE })
        assertEquals(source.passwords, result.source.passwords)
        assertEquals(source.b2Keys, result.source.b2Keys)
    }

    @Test fun `a nonfinite display scale is refused without changing preferences`() {
        val source = TransferSource()
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "appearance.uiScale" to JsonPrimitive("NaN"),
        ))

        val preview = SettingsPreviewer.of(document, source)
        val result = SettingsPreviewer.apply(preview, source, document.values.keys)

        assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
        assertEquals(source.preferences, result.source.preferences)
    }

    @Test fun `a malformed folder view does not discard valid rows`() {
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "files.folderViews" to JsonArray(listOf(
                JsonObject(mapOf("folder" to JsonObject(emptyMap()))),
                JsonObject(mapOf("folder" to JsonPrimitive("/photos"), "view" to JsonPrimitive("GRID_LARGE"),
                    "sort" to JsonPrimitive("NAME"), "descending" to JsonPrimitive(false))),
            )),
        ))

        val preview = SettingsPreviewer.of(document, TransferSource())
        val result = SettingsPreviewer.apply(preview, TransferSource(), document.values.keys)

        assertEquals(setOf("/photos"), result.source.folderViews.keys)
        assertTrue(result.refused.isEmpty())
    }
}
