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

    @Test fun `unavailable providers do not hide other roots`() = runBlocking {
        val first = MemoryStorageProvider("first")
        val unavailable = object : StorageProvider by MemoryStorageProvider("offline") {
            override suspend fun roots(): List<StorageRoot> = throw StorageException(StorageError.OFFLINE, "Offline")
        }
        val last = MemoryStorageProvider("last")

        assertEquals(listOf(first.root, last.root), ProviderRegistry(listOf(first, unavailable, last)).roots().map { it.ref })
    }
}
