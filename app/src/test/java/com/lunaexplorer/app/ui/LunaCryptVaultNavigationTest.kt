package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLocked
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptArgon2id
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCipher
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreation
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreationOutcome
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.protectVaultBacking
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class LunaCryptVaultNavigationTest {
    @get:Rule val harness = BrowserViewModelHarness()

    @Test fun `a vault with custom Argon2id costs can be locked and reopened read-only from a bookmark`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val viewModel = harness.viewModel
        val folder = requireNotNull(harness.state.location).ref
        val name = "Trip.LUNA"
        val password = "test vault password"
        val typed = password.encodeToByteArray()
        val capacity = 4L * 1024 * 1024
        val argon2id = LunaCryptArgon2id(memoryKiB = 12 * 1024, passes = 7, lanes = 12)
        val creation = LunaCryptCreation(capacity + 1, cipher = LunaCryptCipher.CASCADE, chunkSize = 32 * 1024,
            catalogCapacity = 1L shl 20, fill = true, argon2id = argon2id)
        serveAvailableBytes(folder) { creation.containerBytes * 4 }

        try {
            val outcome = runBlocking { viewModel.createLunaCryptVault(folder, name, typed, creation) }
            assertEquals(LunaCryptCreationOutcome.CREATED, outcome)
            assertTrue(typed.all { it == 0.toByte() })
            assertTrue(harness.awaitUntil {
                val root = harness.state.location?.ref
                root?.isVaultEntry == true && harness.state.listingRef == root && harness.state.roots.any { it.ref == root && !it.readOnly }
            })
            val root = requireNotNull(harness.state.location).ref
            assertEquals(capacity + creation.chunkSize, runBlocking { harness.graph.providers.provider(root).availableBytes(root) })
            val opened = root.provider
            val container = harness.directory.resolve(name)
            assertTrue(container.isFile)
            assertEquals(creation.containerBytes, container.length())
            val backing = requireNotNull(harness.graph.local.refFor(container.path))
            assertTrue(opened in viewModel.unlockedFileVaults.value)
            assertTrue(viewModel.hasLunaCryptDetails(opened))
            val details = runBlocking { viewModel.lunaCryptDetails(opened) }
            assertEquals(container.canonicalPath, details.path)
            assertEquals(name, details.title)
            assertEquals(creation.cipher, details.cipher)
            assertEquals(argon2id, details.argon2id)
            assertEquals(creation.chunkSize.toLong(), details.chunkSize)
            assertEquals(capacity + creation.chunkSize, details.capacity)
            assertEquals(details.capacity, details.free)
            assertFalse(details.readOnly)
            viewModel.lockFileVaults(opened)
            assertTrue(opened !in viewModel.unlockedFileVaults.value)
            assertFalse(viewModel.hasLunaCryptDetails(opened))
            assertThrows(IllegalStateException::class.java) { runBlocking { viewModel.lunaCryptDetails(opened) } }
            assertTrue("Lock should leave the vault", harness.awaitUntil { harness.state.location?.ref?.isVaultEntry != true })
            assertTrue("Lock should release the container", harness.awaitUntil {
                try {
                    harness.graph.providers.protectVaultBacking(backing)
                    true
                } catch (_: StorageException) { false }
            })
            RandomAccessFile(container, "r").use { header ->
                // Three big-endian Argon2id costs start at byte 56 of each 4096-byte header slot.
                repeat(2) { slot ->
                    header.seek(slot * 4096L + 56)
                    assertEquals(argon2id.memoryKiB, header.readInt())
                    assertEquals(argon2id.passes, header.readInt())
                    assertEquals(argon2id.lanes, header.readInt())
                }
            }

            viewModel.openBookmark(Bookmark(name, Destination.Vault(container.path, containerFile = true)))
            assertTrue(harness.awaitUntil { harness.state.overlay is Overlay.OpenLunaCryptVault })
            val entry = (harness.state.overlay as Overlay.OpenLunaCryptVault).file
            assertEquals(backing, entry.ref)
            assertTrue(entry.isLunaCryptFile)
            runBlocking { viewModel.openLunaCryptVault(entry.ref, password.encodeToByteArray(), readOnly = true) }
            assertTrue(harness.awaitUntil {
                val root = harness.state.location?.ref
                root?.isVaultEntry == true && harness.state.roots.any { it.ref == root && it.readOnly }
            })
            val reopened = requireNotNull(harness.state.location).ref.provider
            assertTrue(runBlocking { viewModel.lunaCryptDetails(reopened) }.readOnly)
        } finally {
            viewModel.unlockedFileVaults.value.forEach(viewModel::lockFileVaults)
        }
    }

    @Test fun `creation needs approval above a quarter and rechecks the inclusive ceiling`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val viewModel = harness.viewModel
        val folder = requireNotNull(harness.state.location).ref
        val container = harness.directory.resolve("Space.luna")
        val creation = LunaCryptCreation(6L * 32 * 1024 + 1, cipher = LunaCryptCipher.CASCADE, chunkSize = 32 * 1024)
        assertEquals(0L, creation.containerBytes % 9L)
        val availableAtCeiling = creation.containerBytes / 9L * 10L
        val available = AtomicLong(creation.containerBytes * 4 - 1)
        serveAvailableBytes(folder, available::get)

        fun create(password: ByteArray, confirmedLarge: Boolean = false) = runBlocking {
            viewModel.createLunaCryptVault(folder, container.name, password, creation, confirmedLarge = confirmedLarge)
        }

        try {
            val firstPassword = "test vault password".encodeToByteArray()
            assertEquals(LunaCryptCreationOutcome.CONFIRM_SIZE, create(firstPassword))
            assertTrue(firstPassword.all { it == 0.toByte() })
            assertFalse(container.exists())

            available.set(availableAtCeiling)
            val deniedPassword = "test vault password".encodeToByteArray()
            val error = assertThrows(StorageException::class.java) { create(deniedPassword, confirmedLarge = true) }
            assertEquals(StorageError.NO_SPACE, error.reason)
            assertTrue(deniedPassword.all { it == 0.toByte() })
            assertFalse(container.exists())

            available.set(availableAtCeiling + 1)
            assertEquals(LunaCryptCreationOutcome.CREATED, create("test vault password".encodeToByteArray(), confirmedLarge = true))
            assertEquals(creation.containerBytes, container.length())
        } finally {
            viewModel.unlockedFileVaults.value.forEach(viewModel::lockFileVaults)
        }
    }

    @Test fun `an extensionless vault can be remembered and reopened from the vault hub`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val viewModel = harness.viewModel
        val folder = requireNotNull(harness.state.location).ref
        val container = harness.directory.resolve("Trip archive")
        val password = "test vault password"
        val title = "Travel documents"
        val creation = LunaCryptCreation(4L * 1024 * 1024, catalogCapacity = 1L shl 20,
            argon2id = LunaCryptArgon2id(memoryKiB = 8 * 1024, passes = 1, lanes = 1))
        serveAvailableBytes(folder) { creation.containerBytes * 4 }

        fun lockVault(backing: NodeRef) {
            assertTrue(harness.awaitUntil {
                val root = harness.state.location?.ref
                root?.isVaultEntry == true && harness.state.listingRef == root
            })
            viewModel.lockFileVaults(requireNotNull(harness.state.location).ref.provider)
            assertTrue(harness.awaitUntil { harness.state.location?.ref?.isVaultEntry != true })
            assertTrue(harness.awaitUntil {
                try {
                    harness.graph.providers.protectVaultBacking(backing)
                    true
                } catch (_: StorageException) { false }
            })
        }

        try {
            harness.vaultKeys.personPresent = false
            assertEquals(LunaCryptCreationOutcome.CREATED, runBlocking {
                viewModel.createLunaCryptVault(folder, container.name, password.encodeToByteArray(), creation)
            })
            assertTrue(container.isFile)
            assertFalse(viewModel.rememberedVaults.hasAny())
            val backing = requireNotNull(harness.graph.local.refFor(container.path))
            lockVault(backing)

            val chosen = runBlocking { viewModel.localLunaCryptFile(container.path) }
            assertEquals(backing, chosen.ref)
            harness.vaultKeys.personPresent = true
            runBlocking {
                viewModel.openLunaCryptVault(chosen.ref, password.encodeToByteArray(), readOnly = false) { file, _ ->
                    viewModel.rememberLunaCryptVault(file, title)
                }
            }
            lockVault(backing)

            harness.vaultKeys.personPresent = false
            assertThrows(VaultLocked::class.java) { runBlocking { viewModel.listRememberedVaults() } }
            harness.vaultKeys.personPresent = true
            val record = runBlocking { viewModel.listRememberedVaults() }.single()
            assertEquals(VaultKind.LUNACRYPT, record.kind)
            assertEquals(container.canonicalPath, record.path)
            assertEquals(title, record.title)
            assertFalse(viewModel.rememberedVaults.hasCredential(record))

            viewModel.showOverlay(Overlay.VaultHub)
            runBlocking { viewModel.showVaultLogin(record) }
            val login = harness.state.overlay as Overlay.OpenLunaCryptVault
            assertEquals(backing, login.file.ref)
            assertEquals(title, login.rememberedTitle)
            assertTrue(viewModel.unlockedFileVaults.value.isEmpty())

            harness.vaultKeys.personPresent = false
            runBlocking {
                viewModel.openLunaCryptVault(login.file.ref, password.encodeToByteArray(), readOnly = true,
                    rememberedTitle = login.rememberedTitle)
            }
            assertTrue(harness.awaitUntil {
                val root = harness.state.location?.ref
                root?.isVaultEntry == true && harness.state.roots.any { it.ref == root && it.readOnly && it.title == title }
            })
        } finally {
            viewModel.unlockedFileVaults.value.forEach(viewModel::lockFileVaults)
        }
    }

    @Test fun `a saved password reopens a vault and is refused for a replacement file`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val viewModel = harness.viewModel
        val folder = requireNotNull(harness.state.location).ref
        val container = harness.directory.resolve("Travel vault")
        val password = "test vault password"
        val creation = LunaCryptCreation(4L * 1024 * 1024, catalogCapacity = 1L shl 20,
            argon2id = LunaCryptArgon2id(memoryKiB = 8 * 1024, passes = 1, lanes = 1))
        serveAvailableBytes(folder) { creation.containerBytes * 4 }
        val backing = requireNotNull(harness.graph.local.refFor(container.path))

        fun lockVault() {
            viewModel.unlockedFileVaults.value.forEach(viewModel::lockFileVaults)
            assertTrue(harness.awaitUntil {
                try {
                    harness.graph.providers.protectVaultBacking(backing)
                    true
                } catch (_: StorageException) { false }
            })
        }

        try {
            harness.vaultKeys.personPresent = true
            val pass = password.encodeToByteArray()
            try {
                runBlocking {
                    viewModel.createLunaCryptVault(folder, container.name, pass.copyOf(), creation) { file, mount ->
                        viewModel.saveLunaCryptPassword(file, "Travel vault", mount, pass)
                    }
                }
            } finally { pass.fill(0) }
            val record = runBlocking { viewModel.listRememberedVaults() }.single()
            assertTrue(viewModel.rememberedVaults.hasCredential(record))
            val alreadyOpen = assertThrows(IllegalStateException::class.java) {
                runBlocking { viewModel.openLunaCryptVault(backing, "wrong password".encodeToByteArray(), false) }
            }
            assertTrue(alreadyOpen.message.orEmpty().contains("Lock the vault"))
            lockVault()

            harness.vaultKeys.personPresent = false
            assertThrows(VaultLocked::class.java) { viewModel.rememberedVaults.readLocalPassword(record.id) }
            harness.vaultKeys.personPresent = true
            val saved = viewModel.rememberedVaults.readLocalPassword(record.id)
            try {
                runBlocking { viewModel.openLunaCryptVault(backing, saved.password.copyOf(), true, expectedConfigDigest = saved.configDigest) }
                lockVault()

                assertTrue(container.renameTo(harness.directory.resolve("Original vault")))
                runBlocking { viewModel.createLunaCryptVault(folder, container.name, password.encodeToByteArray(), creation) }
                lockVault()

                val failure = assertThrows(StorageException::class.java) {
                    runBlocking { viewModel.openLunaCryptVault(backing, saved.password.copyOf(), false, expectedConfigDigest = saved.configDigest) }
                }
                assertEquals(StorageError.AUTH, failure.reason)
                assertTrue(viewModel.unlockedFileVaults.value.isEmpty())
                runBlocking { viewModel.openLunaCryptVault(backing, password.encodeToByteArray(), false) }
                assertTrue(viewModel.unlockedFileVaults.value.isNotEmpty())
            } finally { saved.password.fill(0) }
        } finally {
            viewModel.unlockedFileVaults.value.forEach(viewModel::lockFileVaults)
        }
    }

    private fun serveAvailableBytes(folder: NodeRef, available: () -> Long?) {
        val original = harness.graph.providers.provider(folder)
        val paths = original as PathAddressable
        harness.graph.providers.register(object : StorageProvider by original, PathAddressable by paths {
            override suspend fun availableBytes(parent: NodeRef): Long? =
                if (parent == folder) available() else original.availableBytes(parent)
        })
    }
}
