package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.BrowserTab
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.FolderView
import com.lunaexplorer.app.model.SortOrder
import com.lunaexplorer.app.model.ViewMode
import com.lunaexplorer.app.model.saveFavorites
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.NodeRef
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.*
import org.junit.Test

class BookmarkCodecTest {
    private val root = Location(listOf(Crumb(NodeRef("local", "primary "), "Internal")))
    private val state = BrowserState(
        tabs = listOf(BrowserTab("t", listOf(root), 0)),
        activeTabId = "t",
        ready = true,
    )

    private fun roundTrip(bookmarks: List<Bookmark>): List<Bookmark> =
        SessionCodec.decode(SessionCodec.encode(state.copy(bookmarks = bookmarks))).bookmarks

    private fun place(path: String, location: Location? = null) = Destination.Place(path, location)
    private val Bookmark.place get() = destination as Destination.Place

    @Test fun `a vault bookmark survives without storing private locations or session bookmarks`() {
        val hidden = Location(listOf(Crumb(NodeRef("vault-test", "opaque"), "private-name")))
        val after = Location(listOf(Crumb(NodeRef("local", "next"), "next")))
        val vault = Bookmark("My vault", Destination.Vault("/storage/emulated/0/encrypted "))
        val bookmarks = listOf(Bookmark("private-label", Destination.Place(location = hidden)), vault)
        val raw = SessionCodec.encode(state.copy(
            tabs = listOf(BrowserTab("t", listOf(root, hidden, after), index = 2, floor = 1),
                BrowserTab("vault-only", listOf(hidden))),
            activeTabId = "vault-only", bookmarks = bookmarks, homeBookmarks = bookmarks, recent = listOf(hidden, root)))
        assertFalse(raw.contains("private-name"))
        assertFalse(raw.contains("private-label"))
        assertFalse(raw.contains("vault-test"))
        val restored = SessionCodec.decode(raw)
        assertEquals(after, restored.location)
        assertEquals(listOf(root, after), restored.tab!!.history)
        assertEquals(listOf(root), restored.recent)
        assertEquals(listOf(vault), restored.bookmarks)
        assertEquals(listOf(vault), restored.homeBookmarks)
    }

    @Test fun `a bookmark's id survives a round trip`() {
        val original = listOf(Bookmark("Music", place("/storage/emulated/0/Music")),
            Bookmark("Bin", Destination.Tool(Screen.RECYCLE_BIN)),
            Bookmark("Daily backup", Destination.Procedure("backup-id")))
        assertEquals(original, roundTrip(original))
    }

    @Test fun `awkward characters in a bookmark path come back exactly`() {
        val awkward = listOf(
            "/storage/emulated/0/Notes\u200e",   // trailing left-to-right mark
            "/storage/emulated/0/trailing space ",
            "/storage/emulated/0/100% done",
            "/storage/emulated/0/tag#1",
            "/storage/emulated/0/日本語 🎵",
            "/storage/emulated/0/a\"quote'",
        )
        val saved = roundTrip(awkward.mapIndexed { index, path -> Bookmark("b$index", place(path)) })
        assertEquals(awkward, saved.map { it.place.path })
    }

    @Test fun `destinations are the same place by path or by resolved reference, tools by page`() {
        assertTrue(place("/a").sameAs(place("/a")))
        assertFalse(place("/a").sameAs(place("/b")))
        assertTrue("Two spellings that resolved to one reference are one place",
            place("/a/", root).sameAs(place("/a", root)))
        assertTrue("A path-only bookmark and a resolved one to the same path are one place",
            place("/a").sameAs(place("/a", root)))
        assertFalse(place("/a").sameAs(Destination.Tool(Screen.RECYCLE_BIN)))
        assertTrue(Destination.Tool(Screen.RECYCLE_BIN).sameAs(Destination.Tool(Screen.RECYCLE_BIN)))
        assertFalse(Destination.Tool(Screen.RECYCLE_BIN).sameAs(Destination.Tool(Screen.STORAGE)))
    }

    @Test fun `folder view overrides round trip in order`() {
        val views = linkedMapOf(
            "/storage/emulated/0/DCIM" to FolderView(ViewMode.GRID_LARGE, SortOrder.MODIFIED, true),
            "/storage/emulated/0/Download" to FolderView(ViewMode.DETAILED, SortOrder.SIZE, false),
            "saf:tree-abc" to FolderView(ViewMode.COMPACT, SortOrder.NAME, false),
        )
        val saved = SessionCodec.decode(SessionCodec.encode(
            state.copy(folderViews = views))).folderViews
        assertEquals(views.keys.toList(), saved.keys.toList())
        assertEquals(FolderView(ViewMode.GRID_LARGE, SortOrder.MODIFIED, true), saved["/storage/emulated/0/DCIM"])
        assertEquals(FolderView(ViewMode.COMPACT, SortOrder.NAME, false), saved["saf:tree-abc"])
    }

    @Test fun `the two bookmark lists round trip separately`() {
        val sidebar = listOf(Bookmark("Music", place("/storage/emulated/0/Music")))
        val home = listOf(Bookmark("Camera", place("/storage/emulated/0/DCIM")),
            Bookmark("Downloads", place("/storage/emulated/0/Download")))
        val saved = SessionCodec.decode(SessionCodec.encode(
            state.copy(bookmarks = sidebar, homeBookmarks = home)))
        assertEquals(listOf("/storage/emulated/0/Music"), saved.bookmarks.map { it.place.path })
        assertEquals(listOf("/storage/emulated/0/DCIM", "/storage/emulated/0/Download"),
            saved.homeBookmarks.map { it.place.path })
    }

    @Test fun `pinned share destinations survive a session and bookmark settings transfer`() {
        val receipts = Bookmark("Receipts", place("/storage/emulated/0/Receipts"), saveFavorite = true)
        val other = Bookmark("Pictures", place("/storage/emulated/0/Pictures"))
        val bookmarks = listOf(receipts, other)
        val restored = SessionCodec.decode(SessionCodec.encode(state.copy(homeBookmarks = bookmarks)))
        assertEquals(listOf(receipts), restored.saveFavorites())

        val selected = setOf("bookmarks.home")
        val exported = TransferCodec.export(TransferSource(homeBookmarks = bookmarks), selected, "test", 0)
        val empty = TransferSource()
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(exported, empty), empty, selected).source
        assertEquals(listOf(receipts), state.copy(homeBookmarks = imported.homeBookmarks).saveFavorites())
    }

    @Test fun `vault bookmarks only travel when their export options are selected`() {
        val public = Bookmark("Pictures", place("/storage/emulated/0/Pictures"))
        val localFolder = Bookmark("Local vault", Destination.Vault("/somewhere/ encrypted folder "))
        val localContainer = Bookmark("Container", Destination.Vault("/somewhere/ data.luna ", containerFile = true))
        val remote = Bookmark("Remote vault", Destination.RemoteVault("remote", VaultKind.WEBDAV, "https://example.test/vault/"))
        val hidden = Location(listOf(Crumb(NodeRef("vault-test", "opaque"), "Hidden folder")))
        val inside = Bookmark("Inside vault", Destination.Place(location = hidden))
        val source = TransferSource(bookmarks = listOf(public, localFolder, localContainer, inside),
            homeBookmarks = listOf(public, remote))
        val defaults = SettingsRegistry.units.filter { it.selectedByDefaultForExport }.map { it.id }.toSet()
        val defaultDocument = TransferCodec.export(source, defaults, "test", 0)
        val empty = TransferSource()
        val restored = SettingsPreviewer.apply(SettingsPreviewer.of(defaultDocument, empty), empty, defaults).source
        assertEquals(listOf(public), restored.bookmarks)
        assertEquals(listOf(public), restored.homeBookmarks)
        assertFalse(TransferCodec.encode(defaultDocument).contains("example.test"))

        val vaultIds = setOf("vaults.sidebarBookmarks", "vaults.homeBookmarks")
        val vaultDocument = TransferCodec.export(source, vaultIds, "test", 0)
        val vaultPreview = SettingsPreviewer.of(vaultDocument, empty)
        val vaults = SettingsPreviewer.apply(vaultPreview, empty, vaultIds).source
        assertEquals(listOf(localFolder, localContainer), vaults.bookmarks)
        assertEquals(listOf(remote), vaults.homeBookmarks)
    }

    @Test fun `older mixed bookmark lists can still import a selected renamed vault bookmark`() {
        val retained = Bookmark("Pictures", place("/storage/emulated/0/Pictures"))
        val original = Bookmark("Original vault", Destination.Vault("/somewhere/ data.luna ", containerFile = true))
        val renamed = original.copy(title = "Renamed vault")
        val ignored = Bookmark("Other vault", Destination.Vault("/other"))
        val existing = TransferSource(bookmarks = listOf(retained, original))
        val id = "bookmarks.sidebar"
        val legacy = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(id to JsonArray(listOf(renamed, ignored).map {
            TransferCodec.json.encodeToJsonElement(Bookmark.serializer(), it)
        })))
        val preview = SettingsPreviewer.of(legacy, existing)
        assertEquals(setOf(id), preview.suggested)
        assertEquals(listOf(renamed.id, ignored.id), preview.rows.single().items.map { it.key })
        val imported = SettingsPreviewer.apply(preview, existing, setOf(id), mapOf(id to setOf(renamed.id))).source
        assertEquals(listOf(retained, renamed), imported.bookmarks)
    }
}
