package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.ExplorerAction.*
import com.lunaexplorer.app.model.ExplorerMenus
import com.lunaexplorer.app.model.ExplorerSurface.*
import com.lunaexplorer.app.model.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplorerMenusTransferTest {
    private val units = setOf("explorer.locationMenu", "explorer.selectionMenu", "explorer.selectionBar", "explorer.selectionMore")

    @Test fun `a customized folder menu gains procedures on upgrade until explicitly hidden`() {
        val old = SessionCodec.decode("""{"preferences":{"explorerMenus":{"layouts":{"LOCATION_MENU":["REFRESH","NEW_TAB"]}}}}""")
        val menus = old.preferences.explorerMenus
        assertEquals(listOf(REFRESH, NEW_TAB, STORED_PROCEDURES), menus.actions(LOCATION_MENU))

        val hidden = menus.withActions(LOCATION_MENU, listOf(REFRESH, NEW_TAB))
        val restored = SessionCodec.decode(SessionCodec.encode(old.copy(preferences = old.preferences.copy(explorerMenus = hidden))))
        assertEquals(listOf(REFRESH, NEW_TAB), restored.preferences.explorerMenus.actions(LOCATION_MENU))
    }

    @Test fun `customized layouts retain order and empty lists through a session and transfer`() {
        val menus = ExplorerMenus()
            .withActions(LOCATION_MENU, listOf(STORED_PROCEDURES, VIEW_SORT, REFRESH))
            .withActions(SELECTION_MENU, listOf(PROPERTIES, OPEN))
            .withActions(SELECTION_BAR, listOf(SHARE_WITHOUT_METADATA, SHARE, COPY))
            .withActions(SELECTION_MORE, emptyList())
        val preferences = Preferences(explorerMenus = menus)

        val restored = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = preferences)))
        assertEquals(menus, restored.preferences.explorerMenus)
        assertTrue(restored.preferences.explorerMenus.isCustomized(SELECTION_MORE))
        assertTrue(restored.preferences.explorerMenus.actions(SELECTION_MORE).isEmpty())

        val export = TransferCodec.export(TransferSource(preferences = preferences), units, "test", 0)
        val document = requireNotNull(TransferCodec.decode(TransferCodec.encode(export)))
        val recipient = TransferSource()
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, recipient), recipient, units)
        assertTrue(imported.refused.isEmpty())
        assertEquals(menus, imported.source.preferences.explorerMenus)
    }

    @Test fun `an older session and an imported default use the default layout`() {
        val old = SessionCodec.decode("""{"preferences":{"showHidden":true}}""")
        assertTrue(old.preferences.showHidden)
        assertFalse(old.preferences.explorerMenus.isCustomized(SELECTION_BAR))

        val recipient = TransferSource(preferences = Preferences(explorerMenus = ExplorerMenus()
            .withActions(SELECTION_BAR, listOf(LOOK_INSIDE))
            .withActions(SELECTION_MORE, emptyList())))
        val barUnit = setOf("explorer.selectionBar")
        val document = TransferCodec.export(TransferSource(), barUnit, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, recipient), recipient, barUnit)
        assertTrue(imported.refused.isEmpty())
        val menus = imported.source.preferences.explorerMenus
        assertFalse(menus.isCustomized(SELECTION_BAR))
        assertTrue(menus.isCustomized(SELECTION_MORE))
        assertTrue(menus.actions(SELECTION_MORE).isEmpty())
    }

    @Test fun `invalid imported actions do not replace an existing layout`() {
        val recipient = TransferSource(preferences = Preferences(explorerMenus = ExplorerMenus()
            .withActions(SELECTION_BAR, listOf(COPY, SHARE))))
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "explorer.selectionBar" to JsonArray(listOf(JsonPrimitive("NEW_FOLDER"))),
            "explorer.selectionMenu" to JsonArray(listOf(JsonPrimitive("FUTURE_ACTION"))),
            "explorer.locationMenu" to JsonPrimitive(false),
        ))
        val preview = SettingsPreviewer.of(document, recipient)
        assertTrue(preview.rows.all { it.verdict == TransferVerdict.UNREADABLE })
        val imported = SettingsPreviewer.apply(preview, recipient, units)
        assertEquals(3, imported.refused.size)
        assertEquals(recipient, imported.source)
    }
}
