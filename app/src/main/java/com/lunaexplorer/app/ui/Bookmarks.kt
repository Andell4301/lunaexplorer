package com.lunaexplorer.app.ui

import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.BookmarkList
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.canFavoriteForSaving
import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.RememberedVaults
import com.lunaexplorer.app.storage.VaultLocked
import com.lunaexplorer.app.storage.VaultUnreadable
import com.lunaexplorer.core.LocalVaultBacking
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

class Bookmarks(
    private val state: MutableStateFlow<BrowserState>,
    private val scope: CoroutineScope,
    private val resolver: PathResolver,
    private val providers: ProviderRegistry,
    private val persist: () -> Unit,
    private val message: (String) -> Unit,
    private val ownDataPath: () -> String?,
) {
    internal fun vaultProposal(ref: NodeRef): Bookmark? {
        val provider = providers.all.firstOrNull { it.id == ref.provider }
        val mounted = provider as? MountedFileVault
        val backing = provider as? LocalVaultBacking
        val destination = mounted?.remoteBookmark ?: backing?.backingPath?.let {
            Destination.Vault(it.path, containerFile = backing.backingFile != null)
        } ?: return null
        return Bookmark(mounted?.vaultTitle ?: knownVaultTitle(destination) ?: defaultVaultTitle(destination),
            destination, followVaultName = true)
    }

    internal fun vaultProposal(vault: RememberedVault): Bookmark = Bookmark(vault.title,
        if (vault.local) Destination.Vault(vault.path, vault.containerFile) else vault.remoteBookmark, followVaultName = true)

    private fun defaultVaultTitle(destination: Destination): String = when (destination) {
        is Destination.Vault -> destination.defaultTitle
        is Destination.RemoteVault -> destination.defaultTitle
        else -> error("Expected a vault bookmark")
    }

    private fun Bookmark.followsVaultName() = followVaultName ?: (title == defaultVaultTitle(destination) ||
        destination is Destination.RemoteVault && title == "Vault")

    internal fun knownVaultTitle(destination: Destination): String? {
        val current = state.value
        return (current.bookmarks.asSequence() + current.homeBookmarks.asSequence()).firstOrNull {
            it.destination.sameAs(destination) && it.followVaultName == true
        }?.title
    }

    internal suspend fun observeVaultBookmarks(catalog: RememberedVaults) {
        state.map { it.bookmarks to it.homeBookmarks }.distinctUntilChanged()
            .map { (sidebar, home) -> (sidebar + home).filter { bookmark ->
                (bookmark.destination is Destination.Vault || bookmark.destination is Destination.RemoteVault) && bookmark.followsVaultName()
            } }.distinctUntilChanged().collectLatest { bookmarks ->
                if (bookmarks.isEmpty()) return@collectLatest
                withContext(Dispatchers.IO) {
                    try { if (catalog.hasAny()) catalog.list() }
                    catch (_: VaultLocked) { }
                    catch (_: VaultUnreadable) { }
                    catch (_: IOException) { }
                }
            }
    }

    private fun mountedVaultTitle(destination: Destination): String? = providers.all.filterIsInstance<MountedFileVault>().firstOrNull {
        when (destination) {
            is Destination.Vault -> it.backingPath?.path == destination.backingPath &&
                (it.backingFile != null) == destination.containerFile
            is Destination.RemoteVault -> it.remoteBookmark?.sameAs(destination) == true
            else -> false
        }
    }?.vaultTitle

    fun addRemoteVault(title: String, destination: Destination.RemoteVault, list: BookmarkList, suggestedTitle: String? = null) =
        addVaultBookmark(title, destination, list, suggestedTitle)

    fun addVault(title: String, destination: Destination.Vault, list: BookmarkList, suggestedTitle: String? = null) =
        addVaultBookmark(title, destination, list, suggestedTitle)

    internal fun addVaultBookmark(title: String, destination: Destination, list: BookmarkList, suggestedTitle: String?) {
        val name = mountedVaultTitle(destination) ?: knownVaultTitle(destination) ?: suggestedTitle ?: defaultVaultTitle(destination)
        val follow = title.isEmpty() || title == (suggestedTitle ?: name)
        val bookmark = Bookmark(if (follow) name else title, destination, followVaultName = follow)
        state.update { it.withBookmarks(list, it.bookmarksIn(list).adding(bookmark)) }
        persist()
    }

    internal fun applyVaultNames(locations: List<RememberedVault>) {
        val (local, remote) = locations.partition { it.local }
        val byDestination = local.associate { Destination.Vault(it.path, it.containerFile) to it.title }
        val byId = remote.associate { it.id to it.title }
        fun updateName(bookmark: Bookmark): Bookmark {
            val title = when (val target = bookmark.destination) {
                is Destination.Vault -> byDestination[target]
                is Destination.RemoteVault -> byId[target.vaultId]
                else -> return bookmark
            }
            if (title == null) return if (bookmark.followVaultName == true)
                bookmark.copy(title = defaultVaultTitle(bookmark.destination)) else bookmark
            val follow = bookmark.followsVaultName()
            return bookmark.copy(title = if (follow) title else bookmark.title, followVaultName = follow)
        }
        var changed = false
        state.update {
            val sidebar = it.bookmarks.map(::updateName)
            val home = it.homeBookmarks.map(::updateName)
            changed = sidebar != it.bookmarks || home != it.homeBookmarks
            if (changed) it.copy(bookmarks = sidebar, homeBookmarks = home) else it
        }
        if (changed) persist()
    }

    /** For providers without paths: the bookmark keeps the breadcrumbs instead. */
    fun addLocation(title: String, location: Location, file: Boolean, list: BookmarkList = BookmarkList.SIDEBAR) {
        val name = title.trim().ifEmpty { location.title }
        state.update { s ->
            s.withBookmarks(list, s.bookmarksIn(list).adding(Bookmark(name, Destination.Place(location = location, file = file))))
        }
        persist()
    }

    fun add(title: String, path: String, list: BookmarkList = BookmarkList.SIDEBAR) {
        scope.launch {
            val located = resolver.locate(path)?.location
            val name = title.trim().ifEmpty {
                located?.title ?: path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
            }
            state.update { state ->
                state.withBookmarks(list, state.bookmarksIn(list).adding(Bookmark(name, Destination.Place(path, located))))
            }
            persist()
            refreshKind(path, list)
            if (located == null) message("Saved. Luna cannot reach $path at the moment.")
        }
    }

    fun addScreen(screen: Screen, title: String, list: BookmarkList = BookmarkList.SIDEBAR) {
        val name = title.trim().ifEmpty { screen.title }
        state.update { state ->
            state.withBookmarks(list, state.bookmarksIn(list).adding(Bookmark(name, Destination.Tool(screen))))
        }
        persist()
    }

    fun addProcedure(procedureId: String, title: String, list: BookmarkList = BookmarkList.SIDEBAR) {
        state.update { state ->
            state.withBookmarks(list, state.bookmarksIn(list).adding(Bookmark(title, Destination.Procedure(procedureId))))
        }
        persist()
    }

    fun edit(bookmark: Bookmark, title: String, path: String, list: BookmarkList = BookmarkList.SIDEBAR) {
        val place = when (val destination = bookmark.destination) {
            is Destination.Tool, is Destination.Procedure, is Destination.RemoteVault -> { rename(bookmark, title, list); return }
            is Destination.Vault -> {
                editVaultBookmark(bookmark, title, destination.copy(backingPath = path), list)
                return
            }
            is Destination.Place -> destination
        }
        if (place.path == null && place.location != null) { rename(bookmark, title, list); return }
        val name = title.trim().ifEmpty { path.trimEnd('/').substringAfterLast('/').ifEmpty { path } }
        scope.launch {
            val changed = path != place.path
            // Resolve only changed paths so a rename preserves the cached location.
            val located = if (!changed) place.location else resolver.locate(path)?.location
            val edited = Destination.Place(path, located, file = if (changed) false else place.file)
            state.update { state ->
                state.withBookmarks(list, state.bookmarksIn(list).map {
                    if (it.id == bookmark.id) it.copy(title = name, destination = edited) else it
                })
            }
            persist()
            if (changed) refreshKind(path, list)
        }
    }

    private fun editVaultBookmark(bookmark: Bookmark, title: String, destination: Destination, list: BookmarkList) {
        val unchangedTitle = title == bookmark.title
        if (unchangedTitle && destination.sameAs(bookmark.destination)) return
        val follow = title.isEmpty() || unchangedTitle && bookmark.followsVaultName()
        val name = if (follow) mountedVaultTitle(destination) ?: knownVaultTitle(destination) ?: defaultVaultTitle(destination) else title
        state.update { current ->
            current.withBookmarks(list, current.bookmarksIn(list).map {
                if (it.id == bookmark.id) it.copy(title = name, destination = destination, followVaultName = follow) else it
            })
        }
        persist()
    }

    fun rename(bookmark: Bookmark, title: String, list: BookmarkList = BookmarkList.SIDEBAR) {
        if (bookmark.destination is Destination.RemoteVault || bookmark.destination is Destination.Vault) {
            editVaultBookmark(bookmark, title, bookmark.destination, list)
            return
        }
        val name = title.ifEmpty { return }
        state.update { state ->
            state.withBookmarks(list, state.bookmarksIn(list).map {
                if (it.id == bookmark.id) it.copy(title = name) else it
            })
        }
        persist()
    }

    fun move(from: Int, to: Int, list: BookmarkList = BookmarkList.SIDEBAR) {
        state.update { state ->
            val current = state.bookmarksIn(list)
            if (from !in current.indices || to !in current.indices || from == to) return@update state
            val reordered = current.toMutableList()
            reordered.add(to, reordered.removeAt(from))
            state.withBookmarks(list, reordered)
        }
        persist()
    }

    fun copyTo(bookmark: Bookmark, list: BookmarkList) {
        val there = state.value.bookmarksIn(list).any { it.destination.sameAs(bookmark.destination) }
        if (!there) {
            // A new id, so the copy can be edited independently of the original.
            state.update { state ->
                state.withBookmarks(list, state.bookmarksIn(list) + bookmark.copy(id = UUID.randomUUID().toString(), saveFavorite = false))
            }
            persist()
        }
        message(if (there) "Already in ${list.label.lowercase()}" else "Added to ${list.label.lowercase()}")
    }

    internal fun favoriteForSaving(bookmark: Bookmark, list: BookmarkList, pinned: Boolean) {
        state.update { current ->
            current.withBookmarks(list, current.bookmarksIn(list).map {
                if (it.id == bookmark.id && it.canFavoriteForSaving) it.copy(saveFavorite = pinned) else it
            })
        }
        persist()
    }

    internal suspend fun saveLocation(bookmark: Bookmark): Location? {
        if (!bookmark.canFavoriteForSaving) return null
        val place = bookmark.destination as Destination.Place
        val location = if (place.path == null) place.location else resolver.locate(place.path)?.location
        return location?.takeIf { it.crumbs.isNotEmpty() && !it.ref.isVaultEntry }
    }

    fun remove(bookmark: Bookmark, list: BookmarkList = BookmarkList.SIDEBAR) {
        state.update { state ->
            state.withBookmarks(list, state.bookmarksIn(list).filterNot { it.id == bookmark.id })
        }
        persist()
    }

    fun setAppData(on: Boolean) {
        scope.launch {
            val paths = appDataPaths()
            val path = paths.firstOrNull()
            val located = if (on && path != null) resolver.locate(path)?.location else null
            state.update { state ->
                val kept = state.bookmarks.filterNot { it.pathIn(paths) }
                state.copy(
                    bookmarks = if (on && path != null) kept + Bookmark(APP_DATA_TITLE, Destination.Place(path, located))
                    else kept,
                )
            }
            persist()
            if (on && path == null) message("Luna cannot see its own data folder.")
        }
    }

    fun appDataOn(current: BrowserState): Boolean = current.bookmarks.any { it.pathIn(appDataPaths()) }

    /**
     * Canonical path first: the app-data root reports it, so the bookmark is written under it. The unresolved
     * spelling (/data/user/0/…) still matches. Not looked up by RootKind.APP, which any local root defaults to.
     */
    private fun appDataPaths(): List<String> {
        val own = ownDataPath() ?: return emptyList()
        val canonical = runCatching { File(own).canonicalPath }.getOrNull()
        return listOfNotNull(canonical, own).distinct()
    }

    private fun List<Bookmark>.adding(bookmark: Bookmark): List<Bookmark> {
        val first = firstOrNull { it.destination.sameAs(bookmark.destination) } ?: return this + bookmark
        return mapNotNull {
            when {
                it.id == first.id -> bookmark.copy(id = it.id, saveFavorite = it.saveFavorite && bookmark.canFavoriteForSaving)
                it.destination.sameAs(bookmark.destination) -> null
                else -> it
            }
        }
    }

    /** Sets the file flag after saving, so an unreachable destination can still be bookmarked. */
    private suspend fun refreshKind(path: String, list: BookmarkList) {
        val ref = resolver.refFor(path) ?: return
        val isFile = withContext(Dispatchers.IO) {
            try {
                !providers.provider(ref).stat(ref).directory
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                null
            }
        } ?: return
        if (!isFile) return
        state.update { state ->
            state.withBookmarks(list, state.bookmarksIn(list).map {
                val place = it.destination as? Destination.Place
                if (place != null && place.path == path) it.copy(destination = place.copy(file = true, location = null),
                    saveFavorite = false) else it
            })
        }
        persist()
    }

    private fun BrowserState.bookmarksIn(list: BookmarkList): List<Bookmark> =
        if (list == BookmarkList.HOME) homeBookmarks else bookmarks

    private fun BrowserState.withBookmarks(list: BookmarkList, value: List<Bookmark>): BrowserState =
        if (list == BookmarkList.HOME) copy(homeBookmarks = value) else copy(bookmarks = value)

    private fun Bookmark.pathIn(paths: Collection<String>): Boolean =
        (destination as? Destination.Place)?.path in paths

    /** Bookmarks owned by a settings switch; a settings reset removes them. */
    fun isSwitchBookmark(bookmark: Bookmark): Boolean = bookmark.pathIn(appDataPaths())

    private companion object {
        const val APP_DATA_TITLE = "Luna app data"
    }
}

internal val BrowserState.proposesVaultRoot: Boolean get() = location?.ref?.let { ref ->
    ref.isVaultEntry && selected.isEmpty() && roots.any { it.ref == ref } && (screen == Screen.BROWSER || screen == Screen.HOME)
} == true
