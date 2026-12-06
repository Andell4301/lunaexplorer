package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import org.junit.Test

class ProviderRegistryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `alternate mount spellings protect a vault, its ancestors and a new child`() {
        val mount = temp.newFolder("volume")
        val backing = mount.resolve("vault").apply { mkdir() }
        val alias = Files.createSymbolicLink(temp.root.resolve("other").toPath(), mount.toPath()).toFile()
        // A bind mount retains its own spelling even after canonicalization.
        fun mounted(file: File): File = object : File(file.path) { override fun getCanonicalFile(): File = this }
        val newChild = mounted(alias.resolve("vault/new/missing"))
        val side = mounted(alias.resolve("unrelated"))
        val paths = mapOf("child" to newChild, "parent" to mounted(alias), "side" to side)
        val provider = object : StorageProvider by MemoryStorageProvider("local"), LocalPathComparison {
            override fun localPathForComparison(ref: NodeRef): File? = paths[ref.key]
        }
        val registry = ProviderRegistry(listOf(provider))
        registry.reserveVaultBacking(backing)
        assertThrows(StorageException::class.java) { registry.protectVaultBacking(NodeRef(provider.id, "child")) }
        assertThrows(StorageException::class.java) { registry.protectVaultBacking(NodeRef(provider.id, "parent"), includesChildren = true) }
        assertThrows(IllegalStateException::class.java) { registry.reserveVaultBacking(newChild) }
        registry.protectVaultBacking(NodeRef(provider.id, "side"), includesChildren = true)
        registry.reserveVaultBacking(side)
        registry.releaseVaultBacking(backing)
        registry.protectVaultBacking(NodeRef(provider.id, "child"))
    }

    @Test fun `cancelled root discovery propagates instead of returning an empty root list`() {
        val storage = MemoryStorageProvider("test")
        val cancelled = CancellationException("Stopped")
        val provider = object : StorageProvider by storage {
            override suspend fun roots(): List<StorageRoot> = throw cancelled
        }

        try {
            runBlocking { ProviderRegistry(listOf(provider)).roots() }
            fail("Cancellation was swallowed")
        } catch (failure: CancellationException) {
            assertEquals(cancelled.message, failure.message)
        }
    }

    @Test fun `an open vault file protects its hard links and containing folders`() {
        val folder = temp.newFolder("vaults")
        val vaultFile = folder.resolve("private.luna").apply { writeText("encrypted") }
        val alias = Files.createLink(temp.root.resolve("copy.luna").toPath(), vaultFile.toPath()).toFile()
        val paths = mapOf("alias" to alias, "folder" to folder, "unrelated" to folder.resolve("photo.jpg"))
        val local = object : StorageProvider by MemoryStorageProvider("local"), LocalPathComparison {
            override fun localPathForComparison(ref: NodeRef): File? = paths[ref.key]
        }
        val mounted = object : StorageProvider by MemoryStorageProvider("vault-file"), LocalVaultBacking {
            override val backingDirectory: File? = null
            override val backingFile = vaultFile
        }
        val registry = ProviderRegistry(listOf(local, mounted))
        assertThrows(StorageException::class.java) { registry.protectVaultBacking(NodeRef(local.id, "alias")) }
        assertThrows(StorageException::class.java) { registry.protectVaultBacking(NodeRef(local.id, "folder"), includesChildren = true) }
        registry.protectVaultBacking(NodeRef(local.id, "unrelated"))
        registry.unregister(mounted)
        registry.protectVaultBacking(NodeRef(local.id, "alias"))
    }

    @Test fun `unavailable providers do not hide other roots`() = runBlocking {
        val first = MemoryStorageProvider("first")
        val unavailable = object : StorageProvider by MemoryStorageProvider("offline") {
            override suspend fun roots(): List<StorageRoot> = throw StorageException(StorageError.OFFLINE, "Offline")
        }
        val last = MemoryStorageProvider("last")

        assertEquals(listOf(first.root, last.root), ProviderRegistry(listOf(first, unavailable, last)).roots().map { it.ref })
    }
}
