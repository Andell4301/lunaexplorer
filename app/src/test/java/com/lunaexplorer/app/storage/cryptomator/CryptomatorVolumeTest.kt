package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CryptomatorVolumeTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun requireLocalVaultLibrary() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
    }

    private fun open(folder: File, create: Boolean = false, password: String = "pássword") =
        CryptomatorVolume.open(LocalCryptomatorStore(folder), password.encodeToByteArray(), create)

    private fun CryptomatorVolume.list(parent: CryptomatorNode) = listBatches(parent).flatten().toList()

    @Test fun `failed wrapper uploads do not publish a malformed child`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault -> vault.create(vault.root, "sibling", false) }
        val disk = LocalCryptomatorStore(folder)
        val store = object : CryptomatorStore by disk {
            override val stageWrappers = true
            override fun write(path: String, replace: Boolean, expectedVersion: String?): VaultOutputStream {
                if (path.endsWith("/dir.c9r") || path.endsWith("/contents.c9r")) throw StorageException(StorageError.CONFLICT, "Upload rejected")
                return disk.write(path, replace, expectedVersion)
            }
        }
        CryptomatorVolume.open(store, "pássword".encodeToByteArray(), false).use { vault ->
            for ((name, directory) in listOf(".luna-staging.partial" to true, "long".repeat(60) to true, "document".repeat(30) to false)) {
                assertEquals(StorageError.CONFLICT, assertThrows(StorageException::class.java) {
                    vault.create(vault.root, name, directory)
                }.reason)
                assertEquals(null, vault.child(vault.root, name))
            }
        }
        open(folder).use { vault -> assertEquals(listOf("sibling"), vault.list(vault.root).map { it.name }) }
    }

    @Test fun `reads nested and shortened filenames written by Cryptomator CryptoFS 2_8_0`() {
        readFixture("cryptofs-2.8.0.zip")
        readFixture("cryptofs-2.8.0-ctrmac.zip")
    }

    private fun readFixture(resource: String) {
        val folder = temp.newFolder()
        ZipInputStream(requireNotNull(javaClass.getResourceAsStream("/cryptomator/$resource"))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = File(folder, entry.name)
                require(file.canonicalFile.toPath().startsWith(folder.toPath()))
                file.parentFile!!.mkdirs()
                file.outputStream().use { zip.copyTo(it) }
            }
        }
        open(folder, password = "interop").use { vault ->
            val dir = vault.list(vault.root).single()
            assertEquals("Folder", dir.name)
            val files = vault.list(dir).associate { item ->
                item.name to vault.read(item).use { it.readBytes().decodeToString() }
            }
            assertEquals(mapOf("message.txt" to "Hello from Cryptomator.\n",
                "x".repeat(200) + ".txt" to "Long filename\n"), files)
        }
    }

    @Test fun `nested long names survive reopening and streamed reads authenticate chunk boundaries`() {
        val folder = temp.newFolder()
        val payload = ByteArray(70_003) { (it * 31).toByte() }
        val long = "é".repeat(150) + ".txt"
        open(folder, create = true).use { vault ->
            val dir = vault.create(vault.root, "my folder", true).node
            val f = vault.create(dir, long, false).node
            vault.write(f).use { it.write(payload) }
            vault.write(requireNotNull(vault.child(dir, long))).also { it.write(42); it.abort() }
        }
        assertFalse(folder.walk().any { it.name == long || it.name == "my folder" })
        open(folder, password = "pa\u0301ssword").use { vault ->
            val dir = vault.list(vault.root).single()
            val f = vault.list(dir).single()
            assertEquals(long, f.name)
            assertEquals(payload.size.toLong(), f.size)
            val bound = ReadBudget(65536)
            assertArrayEquals(payload.copyOfRange(65531, payload.size), vault.read(f, 65531, bound).use { it.readBytes() })
            assertThrows(ReadBudgetExceeded::class.java) { vault.read(f, 3, ReadBudget(200)).use { it.read() } }
            val renamed = vault.rename(f, vault.root, "moved")
            assertArrayEquals(payload, vault.read(renamed).use { it.readBytes() })
            vault.delete(dir)
            val ciphertext = File(folder, renamed.payload)
            val modified = ciphertext.lastModified()
            RandomAccessFile(ciphertext, "rw").use {
                it.seek(it.length() - 1)
                val last = it.read()
                it.seek(it.length() - 1)
                it.write(last xor 1)
            }
            check(ciphertext.setLastModified(modified + 2_000))
            assertEquals(StorageError.CONFLICT, assertThrows(StorageException::class.java) { vault.delete(renamed) }.reason)
            val corrupt = requireNotNull(vault.child(vault.root, renamed.name))
            assertEquals(StorageError.IO, assertThrows(StorageException::class.java) {
                vault.read(corrupt).use { it.readBytes() }
            }.reason)
            vault.delete(corrupt)
            assertEquals(emptyList<CryptomatorNode>(), vault.list(vault.root))
        }
    }

    @Test fun `unlock authenticates the configuration and bounds untrusted scrypt settings`() {
        val folder = temp.newFolder()
        open(folder, create = true).close()
        assertEquals(StorageError.AUTH, assertThrows(StorageException::class.java) { open(folder, password = "wrong") }.reason)
        val jwt = File(folder, VAULT_FILE)
        val token = jwt.readText()
        val at = token.lastIndexOf('.') + 1
        jwt.writeText(token.replaceRange(at, at + 1, if (token[at] == 'A') "B" else "A"))
        assertThrows(StorageException::class.java) { open(folder) }
        jwt.writeText(token)
        val key = File(folder, KEY_FILE)
        key.writeText(key.readText().replace("32768", "1073741824"))
        assertEquals(StorageError.UNSUPPORTED, assertThrows(StorageException::class.java) { open(folder) }.reason)
    }

    @Test fun `renaming into an occupied shortened name preserves both files`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault ->
            val a = vault.create(vault.root, "a".repeat(180), false).node
            val b = vault.create(vault.root, "b".repeat(180), false).node
            vault.write(a).use { it.write(1) }
            vault.write(b).use { it.write(2) }
            assertThrows(StorageException::class.java) { vault.rename(a, vault.root, b.name) }
            for ((name, value) in listOf(a.name to 1, b.name to 2)) {
                val item = requireNotNull(vault.child(vault.root, name))
                assertEquals(value, vault.read(item).use { it.read() })
            }
        }
    }
}
