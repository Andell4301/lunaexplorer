package com.lunaexplorer.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.SessionCodec
import com.lunaexplorer.app.model.BookmarkList
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.serveWebDavVault
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class RememberedWebDavVaultTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private fun await(label: String, condition: () -> Boolean) {
        compose.waitUntil(label, 20_000) {
            harness.idle()
            compose.mainClock.advanceTimeByFrame()
            condition()
        }
    }

    @Test fun enrolledCredentialsUnlockTheVaultFromTheHubAndItsBookmark() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val catalog = harness.graph.rememberedVaults
        var editing by mutableStateOf(true)
        var authentications = 0
        var hubVisits = 0
        var approve = true
        val authenticate: suspend () -> Boolean = {
            authentications++
            if (approve) harness.vaultKeys.personPresent = true
            approve
        }
        serveWebDavVault(WebDavTlsIdentity()).use { server ->
            compose.setContent {
                val state by vm.state.collectAsState()
                MaterialTheme {
                    CompositionLocalProvider(LocalAuthenticateFileVault provides authenticate) {
                        if (editing) Column(Modifier.verticalScroll(rememberScrollState())) {
                            RemoteVaultSettings(VaultKind.WEBDAV, vm, { editing = false })
                        }
                        if (state.overlay == Overlay.VaultHub) VaultHubDialog(vm) { hubVisits++; harness.vaultKeys.personPresent = true; true }
                        (state.overlay as? Overlay.RemoteVaultLogin)?.let { RemoteVaultLoginDialog(it, vm, vm::dismissOverlay) }
                    }
                }
            }
            fun waitForFolder() {
                await("Decrypted WebDAV folder") {
                    val state = harness.state
                    state.overlay == null && state.screen == Screen.BROWSER &&
                        state.location?.ref?.provider in vm.unlockedFileVaults.value && state.entries.any { it.name == "Folder" }
                }
            }
            fun lock() {
                val id = vm.unlockedFileVaults.value.single()
                compose.runOnIdle { vm.lockFileVaults(id) }
                await("Vault closed") { harness.state.location?.ref?.provider != id && harness.state.entries.none { it.name == "Folder" } }
                harness.vaultKeys.personPresent = false
            }
            try {
                for ((field, text) in listOf("Vault folder URL" to server.url, "Username" to "reader",
                    "Server password" to "server-secret", "Vault password" to "interop")) {
                    compose.onNodeWithText(field).performScrollTo().performTextInput(text)
                }
                val name = "  Shared archive  "
                compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
                compose.onNodeWithText("Name (optional)").performScrollTo().performTextInput(name)
                compose.onNodeWithContentDescription("Save credentials").performScrollTo().performClick()
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
                await("WebDAV certificate approval") { compose.onAllNodesWithText("Remember approval").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Remember approval").performScrollTo().performClick()
                waitForFolder()
                assertFalse(editing)
                val proposal = requireNotNull(vm.bookmarks.vaultProposal(requireNotNull(harness.state.location).ref))
                val destination = proposal.destination as Destination.RemoteVault
                val remembered = catalog.list().single()
                assertEquals(remembered.id, destination.vaultId)
                assertEquals(name, remembered.title)
                assertEquals(name, harness.state.roots.single { it.ref == harness.state.location?.ref }.title)
                assertEquals(name, proposal.title)
                assertFalse(SessionCodec.encode(harness.state).contains(name))
                compose.runOnIdle { vm.bookmarks.addRemoteVault(proposal.title, destination, BookmarkList.SIDEBAR) }
                val session = SessionCodec.encode(harness.state)
                val bookmark = SessionCodec.decode(session).bookmarks.single { it.destination == destination }
                assertTrue(session.contains(server.url))
                for (secret in listOf("reader", "server-secret", "interop", "Folder")) assertFalse(session.contains(secret))

                val renamed = "Archive 2026"
                catalog.update(remembered, remembered.copy(title = renamed))
                await("Renamed Storage root and bookmark") {
                    val state = harness.state
                    state.roots.single { it.ref == state.location?.ref }.title == renamed &&
                        state.location?.title == renamed && state.bookmarks.single { it.id == bookmark.id }.title == renamed
                }
                fun selectFromHub() {
                    compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
                    await("Remembered vault in the hub") { compose.onAllNodesWithText(renamed).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(renamed).performClick()
                    await("WebDAV unlock form") { compose.onAllNodesWithText("Server password").fetchSemanticsNodes().isNotEmpty() }
                }
                fun useSaved() {
                    val button = hasText("Use saved credentials") and isEnabled()
                    await("Saved credentials available") { compose.onAllNodes(button).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(button).performScrollTo().performClick()
                }
                val afterEnrollment = authentications
                lock()
                harness.vaultKeys.personPresent = true
                compose.runOnIdle { vm.bookmarks.rename(harness.state.bookmarks.single { it.id == bookmark.id }, "Shortcut") }
                compose.runOnIdle { vm.bookmarks.rename(harness.state.bookmarks.single { it.id == bookmark.id }, "") }
                await("Bookmark follows the closed vault again") { harness.state.bookmarks.single { it.id == bookmark.id }.title == renamed }
                harness.vaultKeys.personPresent = false
                val before = server.requests.size
                selectFromHub()
                assertEquals(1, hubVisits)
                assertEquals(afterEnrollment, authentications)
                assertEquals(before, server.requests.size)
                approve = false
                useSaved()
                await("Canceled password authentication") { authentications == afterEnrollment + 1 }
                assertTrue(harness.state.overlay is Overlay.RemoteVaultLogin)
                assertTrue(vm.unlockedFileVaults.value.isEmpty())
                assertEquals(before, server.requests.size)
                approve = true
                useSaved()
                waitForFolder()
                assertEquals(renamed, harness.state.location?.title)

                val mount = vm.unlockedFileVaults.value.single()
                compose.runOnIdle { vm.showScreen(Screen.HOME) }
                selectFromHub()
                assertEquals(afterEnrollment + 2, authentications)
                compose.onNodeWithText("Username").assert(hasText("reader"))
                for ((field, value) in listOf("Server password" to "server-secret", "Vault password" to "wrong")) {
                    compose.onNodeWithText(field).performScrollTo().performTextInput(value)
                }
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
                await("Incorrect password rejected") { compose.onAllNodesWithText("Cannot unlock vault").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(setOf(mount), vm.unlockedFileVaults.value)
                compose.onNodeWithText("Vault password").performScrollTo().performTextInput("interop")
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
                waitForFolder()
                assertEquals(afterEnrollment + 2, authentications)
                assertEquals(setOf(mount), vm.unlockedFileVaults.value)

                catalog.forget(destination.vaultId)
                await("Forgotten vault name removed from Storage and bookmark") {
                    val state = harness.state
                    state.location?.title != renamed && state.bookmarks.single { it.id == bookmark.id }.title == state.location?.title
                }
                lock()
                compose.runOnIdle { vm.openBookmark(bookmark) }
                await("Bookmarked vault unlock form") { compose.onAllNodesWithText("Server password").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Use saved credentials").assertDoesNotExist()
                compose.onNodeWithContentDescription("Save credentials").assertDoesNotExist()
                assertEquals(2, hubVisits)
                for ((field, value) in listOf("Username" to "reader", "Server password" to "server-secret", "Vault password" to "interop")) {
                    compose.onNodeWithText(field).performScrollTo().performTextInput(value)
                }
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
                waitForFolder()
                assertEquals(afterEnrollment + 2, authentications)
                harness.vaultKeys.personPresent = true
                assertTrue(catalog.list().isEmpty())
            } finally {
                vm.unlockedFileVaults.value.forEach(vm::lockFileVaults)
                catalog.forgetAll()
                harness.graph.remoteVaultCredentials.forgetAll()
            }
        }
    }
}
