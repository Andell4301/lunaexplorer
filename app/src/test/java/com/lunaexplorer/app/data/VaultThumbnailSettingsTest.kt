package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Preferences
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class VaultThumbnailSettingsTest {
    private val privateVault = "gocryptfs:" + "ab".repeat(32)
    private val mediaVault = "gocryptfs:" + "bc".repeat(32)
    private val unit = "vaults.thumbnailOverrides"

    @Test fun `only selected vault limits replace the receiving vault settings`() {
        val prefs = Preferences(vaultThumbnailsMaxMb = 99, vaultThumbnailOverrides = mapOf(privateVault to 0, mediaVault to 23))
        val document = TransferCodec.export(TransferSource(preferences = prefs), setOf(unit), "test", 0)
        val target = TransferSource(preferences = Preferences(vaultThumbnailsMaxMb = 10, vaultThumbnailOverrides = mapOf(mediaVault to 1)))
        val preview = SettingsPreviewer.of(requireNotNull(TransferCodec.decode(TransferCodec.encode(document))), target)
        val result = SettingsPreviewer.apply(preview, target, preview.suggested, mapOf(unit to setOf(privateVault)))
        assertTrue(result.refused.isEmpty())
        val restored = result.source.preferences
        assertEquals(0L, restored.vaultThumbnailBytes(privateVault))
        assertEquals(1L shl 20, restored.vaultThumbnailBytes(mediaVault))
        assertEquals(10L shl 20, restored.vaultThumbnailBytes("other vault"))
    }

    @Test fun `invalid vault limits and nonopaque vault identifiers are refused as a unit`() {
        val here = TransferSource()
        for (bad in listOf("/private/folder" to 1, mediaVault to -1)) {
            val values = JsonObject(mapOf(privateVault to JsonPrimitive(0), bad.first to JsonPrimitive(bad.second)))
            val preview = SettingsPreviewer.of(TransferDocument(luna = 1, values = mapOf(unit to values)), here)
            val row = preview.rows.single()
            assertFalse(row.usable)
            assertTrue(row.items.isEmpty())
            assertTrue(SettingsPreviewer.apply(preview, here, setOf(unit)).source.preferences.vaultThumbnailOverrides.isEmpty())
        }
    }

    @Test fun `the thumbnail memory budget transfers without changing file size limits`() {
        val budget = "vaults.vaultThumbnailCacheMiB"
        val from = TransferSource(preferences = Preferences(vaultThumbnailCacheMiB = 16))
        val here = TransferSource(preferences = Preferences(vaultThumbnailsMaxMb = 25))
        val document = TransferCodec.export(from, setOf(budget), "test", 0)
        val preview = SettingsPreviewer.of(requireNotNull(TransferCodec.decode(TransferCodec.encode(document))), here)
        val result = SettingsPreviewer.apply(preview, here, preview.suggested)
        assertTrue(result.refused.isEmpty())
        assertEquals(16 shl 20, result.source.preferences.vaultThumbnailCacheBytes)
        assertEquals(25L shl 20, result.source.preferences.vaultThumbnailBytes(privateVault))

        val unsupported = TransferDocument(luna = 1, values = mapOf(budget to JsonPrimitive(1024)))
        assertFalse(SettingsPreviewer.of(unsupported, here).rows.single().usable)
    }
}
