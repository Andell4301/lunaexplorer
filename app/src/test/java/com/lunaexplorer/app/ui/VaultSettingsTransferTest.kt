package com.lunaexplorer.app.ui

import android.net.Uri
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.TransferCodec
import com.lunaexplorer.app.data.VAULT_PASSWORDS
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.FileVaultPasswords
import com.lunaexplorer.app.storage.MemoryVaultKeys
import com.lunaexplorer.app.storage.VaultLocked
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultSettingsTransferTest {
    @get:Rule val harness = BrowserViewModelHarness()

    @Test fun `a vault-only credential transfer restores a password under the receiving device key`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val transfer = harness.viewModel.transfer
        val encrypted = FileVaultPasswords(harness.application.noBackupFilesDir.resolve("vault-passwords"), harness.vaultKeys) {
            MessageDigest.getInstance("SHA-256").digest(it.resolve("gocryptfs.conf").readBytes())
        }
        val backing = harness.directory.resolve("private folder").apply { mkdir() }
        val config = "config snapshot".encodeToByteArray()
        backing.resolve("gocryptfs.conf").writeBytes(config)
        val password = " secret🔐 with spaces ".encodeToByteArray()
        val location = RememberedVault(VaultKind.GOCRYPTFS, backing.name, RememberedVault.digest(config), path = backing.canonicalPath)
        harness.graph.rememberedVaults.save(location)
        encrypted.save(backing, config, password)
        val output = harness.directory.resolve("settings.json")
        fun write(ids: Set<String>, credentials: Boolean) {
            val document = runBlocking { transfer.createExportDocument(ids, withPasswords = credentials) }
            output.writeText(TransferCodec.encode(document))
        }
        try {
            harness.vaultKeys.personPresent = false
            write(setOf("files.vaultLockTimeoutMinutes"), credentials = false)
            val ordinary = requireNotNull(TransferCodec.decode(output.readText()))
            assertNull(ordinary.values[VAULT_PASSWORDS])
            assertFalse(output.readText().contains(password.decodeToString()))

            val chosen = setOf(VAULT_PASSWORDS)
            harness.vaultKeys.personPresent = true
            assertTrue(transfer.unlockForExport(chosen))
            write(chosen, credentials = true)
            val text = output.readText()
            assertEquals(chosen, requireNotNull(TransferCodec.decode(text)).values.keys)
            assertTrue(text.contains(password.decodeToString()))
            assertFalse(text.contains(backing.path))

            harness.graph.rememberedVaults.forgetAll()
            encrypted.forgetAll()
            harness.vaultKeys.locked = MemoryVaultKeys().locked
            harness.vaultKeys.personPresent = false
            var opened = false
            transfer.openForImport(Uri.fromFile(output)) { opened = it }
            assertTrue(harness.awaitUntil { opened })
            assertTrue(transfer.needsAuthentication(chosen, emptyMap()))
            harness.viewModel.dismissMessage()
            transfer.import(chosen, emptyMap(), authenticated = false) { fail("Import succeeded without authentication") }
            assertTrue(harness.awaitUntil { harness.state.message != null })
            assertFalse(encrypted.hasSaved(backing))

            harness.vaultKeys.personPresent = true
            harness.graph.rememberedVaults.save(location)
            var imported = false
            transfer.import(chosen, emptyMap(), authenticated = true) { imported = true }
            assertTrue(harness.awaitUntil { imported })
            harness.vaultKeys.personPresent = false
            assertThrows(VaultLocked::class.java) { encrypted.read(backing) }
            harness.vaultKeys.personPresent = true
            assertArrayEquals(password, encrypted.read(backing).password)
        } finally { encrypted.forgetAll() }
    }
}
