package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import java.io.File
import javax.crypto.Cipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RememberedVaultsTest {
    @get:Rule val temp = TemporaryFolder()
    private val keys = MemoryVaultKeys()
    private val local get() = FileVaultPasswords(File(temp.root, "passwords"), keys)
    private val credentials get() = RemoteVaultCredentials(File(temp.root, "credentials"), keys)
    private fun catalog(file: File) = RememberedVaults(file, keys, local, credentials)
    private val config = ByteArray(32) { it.toByte() }
    private val davUrl = "https://dav.example/private/vault"
    private val dav = RememberedVault(VaultKind.WEBDAV, "Private project", RememberedVault.digest(config),
        endpoint = davUrl, account = "owner", remoteId = RemoteVaultConnection.WebDav(davUrl, "owner", "").locationId)
    private val s3 = RememberedVault(VaultKind.S3, "Cloud", RememberedVault.digest(config), region = "us-east-1",
        bucket = "private-bucket", prefix = "vault", account = "s3-reader",
        remoteId = RemoteVaultConnection.S3.locationId("", "us-east-1", "private-bucket", "vault", "s3-reader"))
    private val davLogin = SavedRemoteVaultCredentials(dav, "owner", "dav-secret", "vault-secret")
    private val s3Login = SavedRemoteVaultCredentials(s3, "s3-reader", "secret-key", "unlock", "session-token")

    @Test fun `hub entries reveal only locations and reopening the hub requires authentication`() {
        val file = File(temp.root, "catalog")
        val store = catalog(file)
        store.importLocations(listOf(dav, s3))
        val text = file.readBytes().decodeToString()
        listOf(dav.id, dav.endpoint, dav.title, s3.bucket).forEach { assertFalse(it in text) }
        val reopened = catalog(file)
        keys.personPresent = false
        assertThrows(VaultLocked::class.java) { reopened.list() }
        assertThrows(VaultLocked::class.java) { reopened.forget(dav.id) }
        keys.personPresent = true
        assertEquals(listOf(dav, s3), reopened.list())
        assertTrue(dav.matchesConfig(config))
        assertFalse(dav.matchesConfig(byteArrayOf(42)))
        reopened.forget(dav.id)
        assertEquals(listOf(s3), store.exportLocations())
    }

    @Test fun `name lookups require the catalog key and changes publish only committed locations to current observers`() = runBlocking {
        val hub = catalog(File(temp.root, "catalog"))
        val renamed = dav.copy(title = "  Home  ")
        keys.personPresent = false
        assertNull(hub.titleOf(dav.id))
        keys.personPresent = true
        hub.save(dav)
        val changes = mutableListOf<List<RememberedVault>>()
        val observer = launch(Dispatchers.Unconfined) { hub.changes.collect { changes.add(it) } }
        try {
            keys.personPresent = false
            assertThrows(VaultLocked::class.java) { hub.titleOf(dav.id) }
            assertThrows(VaultLocked::class.java) { hub.list() }
            assertTrue(changes.isEmpty())
            keys.personPresent = true
            assertEquals(listOf(dav), hub.list())
            hub.update(dav, renamed)
            assertEquals(renamed.title, hub.titleOf(dav.id))
            assertNull(hub.titleOf(s3.id))
            assertThrows(VaultLocked::class.java) { hub.enroll(s3) { throw VaultLocked() } }
            hub.importLocations(listOf(s3))
            hub.forget(dav.id)
            hub.forgetAll()
            assertEquals(listOf(listOf(dav), listOf(renamed), listOf(renamed, s3), listOf(s3), emptyList()), changes)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun `a saved login implies membership only while the catalog is locked`() {
        val hub = catalog(File(temp.root, "catalog"))
        hub.save(dav)
        assertEquals(dav.title, hub.loginStatus(dav.id, hasSavedLogin = false).title)
        assertFalse(hub.loginStatus(s3.id, hasSavedLogin = true).hasCredential)
        keys.personPresent = false
        val locked = hub.loginStatus(dav.id, hasSavedLogin = true)
        assertTrue(locked.remembered)
        assertTrue(locked.hasCredential)
        assertNull(locked.title)
        assertFalse(hub.loginStatus(dav.id, hasSavedLogin = false).remembered)
    }

    @Test fun `forgetting a location erases its login while clearing one login preserves its location`() {
        val hub = catalog(File(temp.root, "catalog"))
        val file = File(temp.root, "credentials")
        val credentials = RemoteVaultCredentials(file, keys)
        hub.importLocations(listOf(dav, s3))
        credentials.importCredentials(listOf(davLogin, s3Login))
        val disk = file.readBytes().decodeToString()
        listOf(dav.title, dav.endpoint, davLogin.username, davLogin.serverPassword, davLogin.password,
            s3Login.username, s3Login.serverPassword, s3Login.sessionToken).forEach { assertFalse(it in disk) }
        keys.personPresent = false
        assertTrue(credentials.hasSaved(dav.id))
        assertThrows(VaultLocked::class.java) { credentials.read(dav) }
        assertThrows(VaultLocked::class.java) { hub.exportRemoteCredentials() }
        keys.personPresent = true
        hub.forget(dav.id)
        assertNull(credentials.read(dav))
        credentials.forget(s3.id)
        assertEquals(listOf(s3), hub.list())
        assertFalse(credentials.hasSaved(s3.id))
        credentials.forgetAll()
        assertFalse(credentials.hasAny())
    }

    @Test fun `remote credentials transfer separately and can only target their original principal and endpoint`() {
        val source = RemoteVaultCredentials(File(temp.root, "source"), keys)
        source.save(davLogin)
        val targetKeys = MemoryVaultKeys()
        val target = RemoteVaultCredentials(File(temp.root, "target"), targetKeys)
        target.save(s3Login)
        target.importCredentials(listOf(requireNotNull(source.read(dav))))
        targetKeys.personPresent = false
        assertThrows(VaultLocked::class.java) { target.save(davLogin.copy(serverPassword = "rotated")) }
        targetKeys.personPresent = true
        for (wrong in listOf(davLogin.copy(username = "another"), davLogin.copy(location = dav.copy(endpoint = "https://other.test")),
            s3Login.copy(username = "another"), s3Login.copy(location = s3.copy(prefix = "elsewhere")))) {
            assertThrows(IllegalArgumentException::class.java) { target.importCredentials(listOf(wrong)) }
        }
        keys.discardLockedKey()
        assertEquals(setOf(s3Login, davLogin), listOf(target.read(s3), target.read(dav)).toSet())
        val rotated = s3Login.copy(serverPassword = "new-secret", sessionToken = "next-token")
        target.save(rotated)
        assertEquals(rotated, target.read(s3))
        assertTrue(rotated.matchesConfig(config))
        assertFalse(rotated.matchesConfig(byteArrayOf(42)))
        assertEquals(s3.id, rotated.remoteConnection().bookmark.vaultId)
    }

    @Test fun `different S3 accounts at one location have independent saved logins and hub entries`() {
        val otherKey = "s3-writer"
        val otherId = RemoteVaultConnection.S3.locationId(s3.endpoint, s3.region, s3.bucket, s3.prefix, otherKey)
        val other = s3Login.copy(location = s3.copy(remoteId = otherId, account = otherKey), username = otherKey)
        val hub = catalog(File(temp.root, "hub"))
        val passwords = RemoteVaultCredentials(File(temp.root, "credentials"), keys)
        hub.importLocations(listOf(s3, other.location))
        passwords.importCredentials(listOf(s3Login, other))
        assertEquals(listOf(s3, other.location), hub.list())
        passwords.forget(s3.id)
        assertEquals(other, passwords.read(other.location))
        assertFalse(passwords.hasSaved(s3.id))
    }

    @Test fun `encrypted remote logins cannot be exchanged between their vault IDs`() {
        val file = File(temp.root, "credentials")
        val store = RemoteVaultCredentials(file, keys)
        store.importCredentials(listOf(davLogin, s3Login))
        val encrypted = Json.decodeFromString<Map<String, String>>(file.readText())
        file.writeText(Json.encodeToString(encrypted + (s3.id to encrypted.getValue(dav.id))))
        assertThrows(VaultUnreadable::class.java) { store.read(s3) }
        assertEquals(davLogin, store.read(dav))
    }

    @Test fun `a failed credential replacement preserves the original entry and login`() {
        val hub = catalog(File(temp.root, "catalog"))
        hub.enroll(dav) { credentials.save(davLogin) }
        val moved = dav.copy(endpoint = "https://other.example/vault", remoteId = RemoteVaultConnection.WebDav(
            "https://other.example/vault", dav.account, "").locationId)
        assertThrows(VaultLocked::class.java) {
            hub.update(dav, moved) {
                credentials.save(davLogin.copy(location = it))
                throw VaultLocked()
            }
        }
        assertEquals(listOf(dav), hub.list())
        assertEquals(davLogin, hub.readRemoteCredential(dav.id))
        assertFalse(credentials.hasSaved(moved.id))
        hub.update(dav, moved) { credentials.save(davLogin.copy(location = it)) }
        assertEquals(listOf(moved), hub.list())
        assertFalse(credentials.hasSaved(dav.id))
        assertEquals(davLogin.copy(location = moved), hub.readRemoteCredential(moved.id))
        val renamed = moved.copy(title = "Renamed")
        hub.update(moved, renamed)
        assertThrows(IllegalStateException::class.java) { hub.forgetCredential(moved) }
        assertEquals(renamed, hub.readRemoteCredential(moved.id).location)
    }

    @Test fun `older catalogs retain the remote destination and never supply the embedded credentials`() {
        val catalog = File(temp.root, "catalog")
        fun seal(domain: String, json: String): ByteArray {
            val cipher = keys.cipher(Cipher.ENCRYPT_MODE, locked = true, iv = null)
            cipher.updateAAD(domain.toByteArray())
            return byteArrayOf(1) + cipher.iv + cipher.doFinal(json.toByteArray())
        }
        val json = """{"kind":"WEBDAV","title":"Private project","configDigest":"${dav.configDigest}","endpoint":"$davUrl","username":"owner","serverPassword":"legacy-login","password":"legacy-password"}"""
        val entry = java.util.Base64.getEncoder().encodeToString(seal("luna.remembered-vaults.entry.v1:${dav.id}", json))
        val metadata = """{"kind":"WEBDAV","title":"Private project","configDigest":"${dav.configDigest}","endpoint":"$davUrl","username":"owner"}"""
        val old = """[{"summary":{"id":"${dav.id}","title":"Private project","kind":"WEBDAV"},"ciphertext":"$entry","location":$metadata}]"""
        catalog.writeBytes(seal("luna.remembered-vaults.index.v1", old))
        val hub = catalog(catalog)
        assertEquals(listOf(dav.copy(account = "")), hub.list())
        val exported = Json.encodeToString(hub.exportLocations())
        listOf("username", "owner", "legacy-login", "legacy-password").forEach { assertFalse(it in exported) }
        hub.save(s3)
        assertEquals(listOf(dav.copy(account = ""), s3), hub.list())
        val passwords = RemoteVaultCredentials(File(temp.root, "credentials"), keys)
        assertFalse(passwords.hasSaved(dav.id))
    }
}
