package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.BrowserTab
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderConfig
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.core.NodeRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VirtualFolderConfigurationTest {
    @Test
    fun `session and settings export preserve local views and omit vault dependent rules`() {
        val local = NodeRef("local", "notes")
        val vault = NodeRef("vault-open", "private-folder-key")
        val saved = VirtualFolder(title = "Notes", roots = listOf(local), pinSidebar = true)
        val mixed = VirtualFolder(title = "Private title", roots = listOf(local, vault))
        val detached = VirtualFolder(title = "Previously private", roots = listOf(local), vaultDependencies = setOf(vault))
        val localSource = VirtualFolderSource(local, "Notes folder", fullText = true, ocr = true)
        val config = VirtualFolderConfig(listOf(localSource, VirtualFolderSource(vault, "Private source")),
            listOf(saved, mixed, detached))
        val normalTab = BrowserTab(history = listOf(Location(listOf(Crumb(local, "Notes")))), virtualFolderId = saved.id)
        val privateTab = normalTab.copy(id = "private", virtualFolderId = detached.id)
        val encoded = SessionCodec.encode(BrowserState(tabs = listOf(normalTab, privateTab), activeTabId = normalTab.id,
            virtualFolders = config))
        val restored = SessionCodec.decode(encoded)
        val ordinary = VirtualFolderConfig(listOf(localSource), listOf(saved))
        assertEquals(ordinary, restored.virtualFolders)
        assertEquals(listOf(saved.id, null), restored.tabs.map { it.virtualFolderId })
        assertFalse(encoded.contains(vault.key))

        val option = requireNotNull(SettingsRegistry.unit("virtualFolders.configuration"))
        val exported = requireNotNull(option.read(TransferSource(virtualFolders = config)))
        val imported = option.write(TransferValue(exported), TransferSource()) as TransferWrite.Applied
        assertEquals(ordinary, imported.source.virtualFolders)
        assertFalse(exported.toString().contains(detached.title))
        assertFalse(exported.toString().contains(mixed.title))
    }
}
