package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.HomeTool
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.RECENT_LOCATION_LIMIT
import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.core.NodeRef
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SidebarSettingsTransferTest {
    private val sidebarUnits = setOf("sidebar.tools", "sidebar.categories", "sidebar.recentCount")
    private val homeUnits = setOf("home.tools", "home.categories")
    private val units = sidebarUnits + homeUnits

    @Test fun `home and sidebar selections retain their own order in sessions and settings exports`() {
        val history = listOf(Location(listOf(Crumb(NodeRef("local", "folder"), "Folder"))))
        val recipient = TransferSource()
        val selections = listOf(
            Preferences(homeTools = emptyList(), sidebarCategories = emptyList(), sidebarRecentCount = 0),
            Preferences(
                homeTools = listOf(HomeTool.VAULT_HUB, HomeTool.PROCEDURES, HomeTool.TERMINAL),
                homeCategories = listOf(MediaCategory.AUDIO, MediaCategory.IMAGES),
                sidebarTools = listOf(HomeTool.PROCEDURES, HomeTool.TERMINAL, HomeTool.VAULT_HUB),
                sidebarCategories = listOf(MediaCategory.IMAGES, MediaCategory.AUDIO),
                sidebarRecentCount = RECENT_LOCATION_LIMIT,
            ),
        )
        for (preferences in selections) {
            val state = BrowserState(preferences = preferences, recent = history)
            val restored = SessionCodec.decode(SessionCodec.encode(state))
            assertEquals(preferences, restored.preferences)
            assertEquals(history, restored.recent)

            val export = TransferCodec.export(TransferSource(preferences = preferences), units, "test", 0)
            val document = requireNotNull(TransferCodec.decode(TransferCodec.encode(export)))
            val preview = SettingsPreviewer.of(document, recipient)
            val result = SettingsPreviewer.apply(preview, recipient, units)
            assertTrue(result.refused.isEmpty())
            assertEquals(preferences, result.source.preferences)
        }
    }

    @Test fun `legacy sidebar selections still load and restore independently of home`() {
        val preferences = SessionCodec.decode("""{
            "preferences":{"sidebarTools":["TERMINAL","VAULT_HUB"],"sidebarCategories":["AUDIO"],"sidebarRecentCount":0}
        }""").preferences
        val home = Preferences(homeTools = listOf(HomeTool.RECYCLE_BIN), homeCategories = emptyList())
        val recipient = TransferSource(preferences = home)
        val document = requireNotNull(TransferCodec.decode("""{
            "luna":1,"values":{"sidebar.tools":["TERMINAL","VAULT_HUB"],"sidebar.categories":["AUDIO"],"sidebar.recentCount":0}
        }"""))
        val restored = SettingsPreviewer.apply(SettingsPreviewer.of(document, recipient), recipient, sidebarUnits)
        assertTrue(restored.refused.isEmpty())
        assertEquals(listOf(HomeTool.TERMINAL, HomeTool.VAULT_HUB), preferences.sidebarTools)
        assertEquals(listOf(MediaCategory.AUDIO), preferences.sidebarCategories)
        assertEquals(0, preferences.sidebarRecentCount)
        assertEquals(preferences.copy(homeTools = home.homeTools, homeCategories = home.homeCategories), restored.source.preferences)
    }

    @Test fun `invalid shortcut selections do not replace current settings`() {
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "home.tools" to JsonPrimitive(false),
            "home.categories" to JsonArray(listOf(JsonPrimitive("UNKNOWN"))),
            "sidebar.tools" to JsonArray(listOf(JsonPrimitive("UNKNOWN"))),
            "sidebar.categories" to JsonPrimitive(false),
            "sidebar.recentCount" to JsonPrimitive(RECENT_LOCATION_LIMIT + 1),
        ))
        val recipient = TransferSource()
        val preview = SettingsPreviewer.of(document, recipient)
        assertTrue(preview.rows.all { it.verdict == TransferVerdict.UNREADABLE })
        val result = SettingsPreviewer.apply(preview, recipient, units)
        assertEquals(units.size, result.refused.size)
        assertEquals(recipient, result.source)
    }
}
