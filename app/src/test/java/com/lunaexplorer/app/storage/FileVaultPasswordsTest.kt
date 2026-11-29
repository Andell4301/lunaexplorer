package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.gocryptfs.GocryptfsStorageProvider
import com.lunaexplorer.core.ProviderRegistry
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class FileVaultPasswordsTest {
    @get:Rule val folder = TemporaryFolder()
    private val keys = MemoryVaultKeys()
    private val records get() = File(folder.root, "saved")
    private fun store() = FileVaultPasswords(records, keys) {
        MessageDigest.getInstance("SHA-256").digest(it.resolve("gocryptfs.conf").readBytes())
    }
    private fun vault(name: String): File = folder.newFolder(name).apply { resolve("gocryptfs.conf").writeText("sample config") }
    private fun contents(vault: File) = vault.resolve("gocryptfs.conf").readBytes()

    @Test fun `a remembered local vault reopens with its separately saved password`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val backing = folder.newFolder("encrypted")
        val credentials = FileVaultPasswords(records, keys)
        val catalog = RememberedVaults(folder.root.resolve("hub"), keys, credentials, RemoteVaultCredentials(folder.root.resolve("remote"), keys))
        val provider = GocryptfsStorageProvider()
        val password = "enrollment passphrase".encodeToByteArray()
        try {
            val root = provider.unlock(backing, password.copyOf(), create = true)
            val entry = provider.create(root, "inside.txt", directory = false)
            provider.openWrite(entry.ref).use { it.write("inside".encodeToByteArray()) }
            val config = provider.configContents()
            catalog.enroll(RememberedVault(VaultKind.GOCRYPTFS, backing.name, RememberedVault.digest(config), path = backing.canonicalPath)) {
                credentials.save(backing, config, password)
            }
        } finally { password.fill(0); provider.lockAll() }

        val registry = ProviderRegistry(emptyList())
        val mounts = FileVaults(registry, { false }, {}, { 0L })
        val remembered = catalog.list().single()
        val saved = FileVaultPasswords(records, keys).read(File(remembered.path))
        try {
            val root = mounts.open(backing, saved.password, create = false, acceptConfig = saved::matchesConfig).root
            val opened = registry.provider(root.ref)
            val entry = opened.list(root.ref).toList().flatten().single()
            assertEquals("inside.txt", entry.name)
            assertEquals("inside", opened.openRead(entry.ref).use { it.readBytes().decodeToString() })
            assertTrue(credentials.hasSaved(backing))
        } finally { saved.password.fill(0); mounts.lock() }
    }

    @Test fun `reopening requires the authenticated key and saves no plaintext password or vault path`() {
        val backing = vault("personal vault")
        val password = "  exact secret with spaces  ".encodeToByteArray()
        store().save(backing, contents(backing), password)
        val envelope = records.listFiles()!!.single()
        assertFalse(envelope.name.contains(backing.name))
        assertFalse(envelope.readBytes().decodeToString().contains(password.decodeToString()))
        assertFalse(envelope.readBytes().decodeToString().contains(backing.path))

        keys.personPresent = false
        assertThrows(VaultLocked::class.java) { store().read(backing) }
        assertThrows(VaultLocked::class.java) { store().save(backing, contents(backing), "replacement".encodeToByteArray()) }
        keys.personPresent = true
        val read = store().read(backing)
        assertArrayEquals(password, read.password)
        assertTrue(read.matchesConfig(contents(backing)))
        keys.discardLockedKey()
        assertThrows(VaultUnreadable::class.java) { store().read(backing) }
    }

    @Test fun `records cannot be exchanged between backing folders with identical configs`() {
        val first = vault("A")
        val second = vault("B")
        store().save(first, contents(first), "first".encodeToByteArray())
        val source = records.listFiles()!!.single()
        store().save(second, contents(second), "second".encodeToByteArray())
        val target = records.listFiles()!!.single { it != source }
        source.copyTo(target, overwrite = true)
        assertThrows(VaultUnreadable::class.java) { store().read(second) }
    }

    @Test fun `replaced vault configs are refused before saving or unlocking and missing vaults can still be forgotten`() {
        val backing = vault("vault")
        val config = backing.resolve("gocryptfs.conf")
        val original = contents(backing)
        val password = "first".encodeToByteArray()
        store().save(backing, original, password)
        val unlocked = store().read(backing)
        config.writeText("a replacement vault")
        assertFalse(unlocked.matchesConfig(contents(backing)))
        assertThrows(IOException::class.java) { store().read(backing) }
        assertThrows(IOException::class.java) { store().save(backing, original, "second".encodeToByteArray()) }
        config.writeBytes(original)
        assertArrayEquals(password, store().read(backing).password)
        assertTrue(config.delete())
        assertTrue(store().hasSaved(backing))
        store().forget(backing)
        assertFalse(store().hasSaved(backing))
    }

    @Test fun `forgetting one or all file vault passwords preserves the shared network key`() {
        val credentialFile = folder.root.resolve("network/credentials")
        val network = Secrets(smbPasswords = mapOf("account" to "network password"))
        CredentialVault(credentialFile, keys).save(network, locked = true)
        val first = vault("A")
        val second = vault("B")
        for (backing in listOf(first, second)) store().save(backing, contents(backing), "secret".encodeToByteArray())
        store().forget(first)
        assertTrue(store().hasAny())
        assertFalse(store().hasSaved(first))
        assertArrayEquals("secret".encodeToByteArray(), store().read(second).password)
        val published = records.listFiles()!!.single()
        val staged = records.resolve(published.name + "-interrupted.writing")
        assertTrue(published.renameTo(staged))
        assertFalse(store().hasAny(includeStaged = false))
        assertTrue(store().hasAny())
        store().forgetAll()
        assertFalse(store().hasAny())
        assertThrows(IOException::class.java) { store().read(second) }
        assertEquals(network, CredentialVault(credentialFile, keys).open(locked = true))
    }

    @Test fun `a transfer rewraps an offline vault password on another device and keeps its original bindings`() {
        val backing = vault("portable vault")
        val config = contents(backing)
        val password = "  \uD83D\uDD10\npassphrase  "
        store().save(backing, config, password.encodeToByteArray())
        assertTrue(backing.resolve("gocryptfs.conf").delete())

        keys.personPresent = false
        assertThrows(VaultLocked::class.java) { store().exportCredentials() }
        keys.personPresent = true
        val portable = store().exportCredentials().single()
        assertEquals(password, portable.password)
        assertFalse(portable.toString().contains(password))
        val newKeys = MemoryVaultKeys()
        val target = FileVaultPasswords(folder.newFolder("destination"), newKeys) {
            MessageDigest.getInstance("SHA-256").digest(contents(it))
        }
        newKeys.personPresent = false
        assertThrows(VaultLocked::class.java) { target.importCredentials(listOf(portable)) }
        assertFalse(target.hasSaved(backing))
        newKeys.personPresent = true
        target.importCredentials(listOf(portable))
        keys.discardLockedKey()
        assertFalse(target.hasSaved(vault("other vault")))
        backing.resolve("gocryptfs.conf").writeText("different configuration")
        assertThrows(IOException::class.java) { target.read(backing) }
        backing.resolve("gocryptfs.conf").writeBytes(config)
        assertArrayEquals(password.encodeToByteArray(), target.read(backing).password)
        assertEquals(listOf(portable), target.exportCredentials())
    }

    @Test fun `malformed or duplicate imported credentials leave all saved passwords untouched`() {
        val backing = vault("vault")
        store().save(backing, contents(backing), "old".encodeToByteArray())
        val record = store().exportCredentials().single()
        val changed = record.copy(password = "changed")
        val another = record.copy(folderId = "0".repeat(64))
        for (invalid in listOf(record, another.copy(format = "unrecognized"), another.copy(folderId = "../outside"),
            another.copy(configDigest = "0000"), another.copy(password = ""), another.copy(password = "\uD800"))) {
            assertThrows(IllegalArgumentException::class.java) { store().importCredentials(listOf(changed, invalid)) }
        }
        assertArrayEquals("old".encodeToByteArray(), store().read(backing).password)
    }

    @Test fun `a partial import reports how many credentials were published`() {
        val first = vault("one")
        val second = vault("two")
        for (backing in listOf(first, second)) store().save(backing, contents(backing), "pw".encodeToByteArray())
        val transfer = store().exportCredentials()
        val target = folder.newFolder("destination")
        val store = FileVaultPasswords(target, MemoryVaultKeys())
        target.resolve(transfer.last().folderId).mkdir()
        val failure = assertThrows(VaultPasswordImportException::class.java) { store.importCredentials(transfer) }
        assertEquals(1, failure.imported)
        assertEquals(transfer.map { it.folderId }.toSet(), target.list()!!.toSet())
        assertTrue(target.resolve(transfer.first().folderId).isFile)
    }
}
