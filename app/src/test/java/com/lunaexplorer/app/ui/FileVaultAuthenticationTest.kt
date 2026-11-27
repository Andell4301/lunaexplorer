package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.FileVaultPasswords
import com.lunaexplorer.core.LocalVaultBacking
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.StorageProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class FileVaultAuthenticationTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private var prompts = 0
    private var dismissed = false

    @Test fun `vault actions use actual directory contents including hidden files`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("checking vault").apply { mkdir() }
        val ref = requireNotNull(harness.graph.local.refFor(backing.path))
        fun action() = runBlocking { harness.viewModel.fileVaultAction(ref) }
        assertEquals(FileVaultAction.CREATE, action())
        backing.resolve(".hidden").writeText("private")
        assertNull(action())
        val config = backing.resolve("gocryptfs.conf")
        assertTrue(config.mkdir())
        assertNull(action())
        assertTrue(config.delete())
        javaClass.getResourceAsStream("/gocryptfs/gocryptfs.conf")!!.use { config.writeBytes(it.readBytes()) }
        assertEquals(FileVaultAction.UNLOCK, action())
    }

    @Test fun `opening a mounted folder enters the vault without prompting for a password`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("already open").apply { mkdir() }
        val memory = MemoryStorageProvider("vault-existing")
        val provider = object : StorageProvider by memory, LocalVaultBacking {
            override val backingDirectory = backing
        }
        harness.graph.providers.register(provider)
        try {
            val root = runBlocking { provider.roots().single() }
            val ref = requireNotNull(harness.graph.local.refFor(backing.path))
            val folder = runBlocking { harness.graph.providers.provider(ref).stat(ref) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAuthenticateFileVault provides { prompts++; false }) {
                        FileVaultDialog(folder, harness.viewModel) { dismissed = true }
                    }
                }
            }
            compose.waitUntil(10_000) { dismissed }
            compose.onNode(hasSetTextAction() and hasText("Password")).assertDoesNotExist()
            assertEquals(root.ref, harness.state.location?.ref)
            assertEquals(0, prompts)
        } finally { harness.graph.providers.unregister(provider) }
    }

    private fun show(backing: File) {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val ref = requireNotNull(harness.graph.local.refFor(backing.path))
        val folder = runBlocking { harness.graph.providers.provider(ref).stat(ref) }
        var showing by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    if (showing) CompositionLocalProvider(LocalAuthenticateFileVault provides { prompts++; false }) {
                        FileVaultDialog(folder, harness.viewModel) { dismissed = true; showing = false }
                    }
                }
            }
        }
        compose.runOnIdle { showing = true }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasSetTextAction() and hasText("Password")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun type(label: String, value: String) = compose.onNode(hasSetTextAction() and hasText(label))
        .performSemanticsAction(SemanticsActions.SetText) { set -> set(AnnotatedString(value)) }

    private fun assertDenied() {
        assertEquals(1, prompts)
        assertFalse(dismissed)
        assertTrue(harness.graph.fileVaults.unlocked.value.isEmpty())
    }

    @Test fun `cancelling password enrollment leaves an empty folder untouched and permits manual creation`() {
        val backing = harness.directory.resolve("new vault").apply { mkdir() }
        show(backing)
        type("Password", "first")
        type("Confirm password", "first")
        compose.onNodeWithContentDescription("Save password").performClick()
        compose.onNodeWithText("Create").performClick()
        assertDenied()
        assertTrue(backing.listFiles()!!.isEmpty())
        assertFalse(harness.graph.fileVaultPasswords.hasSaved(backing))
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Save password").performClick()
        type("Password", "manual")
        type("Confirm password", "manual")
        compose.onNodeWithText("Create").assertIsEnabled()
    }

    @Test fun `denying a saved password keeps the existing vault closed and manual unlock available`() {
        val backing = harness.directory.resolve("existing vault").apply { mkdir() }
        val config = backing.resolve("gocryptfs.conf")
        for (name in listOf(config.name, "gocryptfs.diriv")) {
            javaClass.getResourceAsStream("/gocryptfs/$name")!!.use { backing.resolve(name).writeBytes(it.readBytes()) }
        }
        val before = config.readBytes()
        val records = FileVaultPasswords(harness.application.noBackupFilesDir.resolve("vault-passwords"), harness.vaultKeys) {
            MessageDigest.getInstance("SHA-256").digest(it.resolve("gocryptfs.conf").readBytes())
        }
        records.save(backing, before, "test".encodeToByteArray())
        try {
            show(backing)
            compose.onNodeWithText("Use saved password").performClick()
            assertDenied()
            assertArrayEquals(before, config.readBytes())
            assertArrayEquals("test".encodeToByteArray(), records.read(backing).password)
            compose.onNodeWithText("Use saved password").assertIsEnabled()
            type("Password", "manual")
            compose.onNodeWithText("Unlock").assertIsEnabled()
        } finally { records.forget(backing) }
    }
}
