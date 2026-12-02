package com.lunaexplorer.app.ui

import com.lunaexplorer.core.PsdLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PsdSoloTest {
    @Test fun `solo reveals the selected branch and retains visibility inside a selected folder`() {
        val layers = listOf(
            layer(1, false, folder = true),
            layer(2, false, parent = 1, folder = true),
            layer(3, true, parent = 2),
            layer(4, false, parent = 2),
            layer(5, true, parent = 1),
            layer(6, true),
        )
        val solo = PsdSolo(layers, layers.map { it.id }.toSet())
        assertEquals(listOf(1, 2, 3), solo.isolate(2)?.filter { it.visible }?.map { it.id })
        assertEquals(listOf(1, 2, 4), solo.isolate(4)?.filter { it.visible }?.map { it.id })
        assertEquals(listOf(3, 5, 6), layers.filter { it.visible }.map { it.id })
    }

    @Test fun `solo refuses to leave a visible unsupported sibling on the canvas`() {
        val layers = listOf(layer(1, true), layer(2, true))
        assertNull(PsdSolo(layers, setOf(1)).isolate(1))
    }

    private fun layer(id: Int, visible: Boolean, parent: Int? = null, folder: Boolean = false) =
        PsdLayer(id, "Layer $id", visible, 255, parentId = parent, folderInitiallyOpen = true.takeIf { folder })
}
