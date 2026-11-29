package com.lunaexplorer.app.storage

import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

@Serializable
enum class VaultKind { GOCRYPTFS, CRYPTOMATOR, WEBDAV, S3 }

@Serializable
data class RememberedVault(
    val kind: VaultKind,
    val title: String,
    val configDigest: String,
    val path: String = "",
    val endpoint: String = "",
    val region: String = "",
    val bucket: String = "",
    val prefix: String = "",
    val remoteId: String = "",
    val account: String = "",
) {
    val id: String get() = when (kind) {
        VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR -> localId(kind, path)
        VaultKind.WEBDAV, VaultKind.S3 -> remoteId
    }

    fun matchesConfig(contents: ByteArray) = configDigest == digest(contents)

    internal val local get() = kind == VaultKind.GOCRYPTFS || kind == VaultKind.CRYPTOMATOR
    internal val remoteBookmark get() = Destination.RemoteVault(remoteId, kind, endpoint, region, bucket, prefix)
    internal val defaultTitle get() = if (local) Destination.Vault(path).defaultTitle else remoteBookmark.defaultTitle
    internal fun sameCredentialTarget(other: RememberedVault) = copy(title = other.title) == other
    internal fun matches(password: VaultPasswordTransfer) = local && vaultPasswordFolderId(path) == password.folderId &&
        (if (kind == VaultKind.GOCRYPTFS) "gocryptfs" else "cryptomator") == password.format && configDigest == password.configDigest

    internal fun valid(): Boolean {
        if (!DIGEST.matches(configDigest)) return false
        return try {
            when (kind) {
                VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR -> File(path).isAbsolute && '\u0000' !in path &&
                    listOf(endpoint, region, bucket, prefix, remoteId, account).all(String::isEmpty)
                VaultKind.WEBDAV -> {
                    val connection = RemoteVaultConnection.WebDav(endpoint, account, "")
                    ':' !in account && (account.isEmpty() || remoteId == connection.locationId) && DIGEST.matches(remoteId) && listOf(path, region, bucket, prefix).all(String::isEmpty)
                }
                VaultKind.S3 -> {
                    val id = RemoteVaultConnection.S3.locationId(endpoint, region, bucket, prefix, account)
                    (account.isEmpty() || remoteId == id) && DIGEST.matches(remoteId) && path.isEmpty()
                }
            }
        } catch (_: IllegalArgumentException) { false }
    }

    override fun toString() = "RememberedVault"

    companion object {
        private val DIGEST = Regex("[a-f0-9]{64}")
        fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        fun localId(kind: VaultKind, path: String): String {
            require(kind == VaultKind.GOCRYPTFS || kind == VaultKind.CRYPTOMATOR)
            return digest(("${kind.name}\u0000" + path).encodeToByteArray())
        }
    }
}

internal data class VaultLoginStatus(val remembered: Boolean, val hasCredential: Boolean = false, val title: String? = null) {
    override fun toString() = "VaultLoginStatus"
}

internal class RememberedVaults(file: File, keys: VaultKeys,
    private val localPasswords: FileVaultPasswords, private val remoteCredentials: RemoteVaultCredentials) {
    @Serializable private class LegacySummary(val id: String, val title: String, val kind: VaultKind)
    @Serializable private class LegacyEntry(val summary: LegacySummary, val location: RememberedVault? = null)

    private val catalog = VaultRecordFile(file)
    private val protection = VaultRecordCipher(keys)
    private val locations = ListSerializer(RememberedVault.serializer())
    private val domain = "luna.remembered-vaults.locations.v2"

    private val updates = MutableSharedFlow<List<RememberedVault>>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes: SharedFlow<List<RememberedVault>> = updates.asSharedFlow()

    @Synchronized fun hasAny() = catalog.exists()

    @Synchronized fun titleOf(id: String): String? =
        if (hasAny()) read().firstOrNull { it.id == id }?.title else null

    @Synchronized fun list(): List<RememberedVault> = read().also { updates.tryEmit(it) }

    private fun read(): List<RememberedVault> {
        val bytes = catalog.read() ?: run {
            protection.requireAuthentication()
            return emptyList()
        }
        val records = if (bytes.firstOrNull() == 1.toByte()) {
            val entries = protection.decode(1, "luna.remembered-vaults.index.v1", bytes, ListSerializer(LegacyEntry.serializer()))
            entries.mapNotNull { entry ->
                val summary = entry.summary
                val metadata = entry.location ?: return@mapNotNull null
                val location = when (summary.kind) {
                    VaultKind.WEBDAV, VaultKind.S3 -> metadata.copy(remoteId = summary.id)
                    else -> metadata
                }
                if (location.id != summary.id || location.kind != summary.kind || location.title != summary.title)
                    throw VaultUnreadable("Invalid remembered vault data")
                location
            }
        } else protection.decode(2, domain, bytes, locations)
        if (!validLocations(records)) throw VaultUnreadable("Invalid remembered vault data")
        return records
    }

    @Synchronized fun loginStatus(id: String, hasSavedLogin: Boolean): VaultLoginStatus {
        val title = try { titleOf(id) } catch (_: VaultLocked) {
            return VaultLoginStatus(remembered = hasSavedLogin, hasCredential = hasSavedLogin)
        }
        return VaultLoginStatus(remembered = title != null, hasCredential = title != null && hasSavedLogin, title = title)
    }

    @Synchronized fun save(record: RememberedVault) = importLocations(listOf(record))
    @Synchronized fun enroll(record: RememberedVault, saveCredential: ((RememberedVault) -> Unit)? = null) {
        require(record.valid()) { "Invalid vault location" }
        val records = read()
        val original = records.firstOrNull { it.id == record.id }
        val location = record.copy(title = original?.title ?: record.title)
        updates.tryEmit(replace(records, original, location, saveCredential))
    }

    @Synchronized fun update(original: RememberedVault, replacement: RememberedVault, saveCredential: ((RememberedVault) -> Unit)? = null) {
        val records = read()
        require(replacement.kind == original.kind && replacement.valid()) { "Invalid vault location" }
        check(original in records) { "Remembered vault changed" }
        check(replacement.id == original.id || records.none { it.id == replacement.id }) { "Vault already remembered" }
        updates.tryEmit(replace(records, original, replacement, saveCredential))
    }

    private fun replace(records: List<RememberedVault>, original: RememberedVault?, location: RememberedVault,
        saveCredential: ((RememberedVault) -> Unit)?): List<RememberedVault> {
        if (original == location) {
            saveCredential?.invoke(location)
            return records
        }
        val next = if (original == null) records + location else records.map { if (it == original) location else it }
        val moving = original != null && original.id != location.id
        val changed = original == null || !original.sameCredentialTarget(location)
        val priorCatalog = catalog.read()
        if (!changed && saveCredential == null) { write(next); return next }
        val restore = listOfNotNull(original, location).distinctBy { it.id }.map { record ->
            if (record.local) localPasswords.snapshot(record.path) else remoteCredentials.snapshot(record.id)
        }
        // Both IDs stay registered until the new login is saved and the old login is removed.
        write(if (moving) records + location else next)
        try {
            if (saveCredential != null) saveCredential(location) else if (changed) clearCredential(location)
            if (moving) write(next) { clearCredential(requireNotNull(original)) }
        } catch (error: Exception) {
            try {
                for (restoreCredential in restore) restoreCredential()
                if (priorCatalog == null) catalog.delete() else catalog.write(priorCatalog)
            } catch (rollback: Exception) { error.addSuppressed(rollback) }
            throw error
        }
        return next
    }

    @Synchronized fun forget(id: String) {
        val records = read()
        val location = records.firstOrNull { it.id == id } ?: return
        val kept = records.filterNot { it.id == id }
        write(kept) { clearCredential(location) }
        updates.tryEmit(kept)
    }

    @Synchronized fun hasCredential(record: RememberedVault): Boolean = if (record.local)
        localPasswords.hasSavedAt(record.path) else remoteCredentials.hasSaved(record.id)

    @Synchronized fun forgetCredential(id: String) {
        val records = read()
        clearCredential(checkNotNull(records.find { it.id == id }) { "Vault is not remembered" })
        updates.tryEmit(records)
    }

    @Synchronized fun forgetCredential(record: RememberedVault) {
        val records = read()
        check(record in records) { "Remembered vault changed" }
        clearCredential(record)
        updates.tryEmit(records)
    }

    private fun clearCredential(record: RememberedVault) {
        if (record.local) localPasswords.forgetAt(record.path) else remoteCredentials.forget(record.id)
    }

    @Synchronized fun readLocalPassword(id: String): SavedFileVaultPassword {
        val location = checkNotNull(read().find { it.id == id && it.local }) { "Vault is not remembered" }
        val saved = localPasswords.read(File(location.path))
        if (saved.format != (if (location.kind == VaultKind.GOCRYPTFS) "gocryptfs" else "cryptomator") ||
            saved.configDigest.toHexString() != location.configDigest) {
            saved.password.fill(0)
            throw VaultUnreadable("Vault configuration changed. Enter the vault password.")
        }
        return saved
    }

    @Synchronized fun readRemoteCredential(id: String): SavedRemoteVaultCredentials {
        val location = checkNotNull(read().find { it.id == id && !it.local }) { "Vault is not remembered" }
        return checkNotNull(remoteCredentials.read(location)) { "Saved credentials unavailable" }
    }

    @Synchronized fun forgetAll() {
        localPasswords.forgetAll()
        remoteCredentials.forgetAll()
        catalog.delete()
        updates.tryEmit(emptyList())
    }

    @Synchronized fun exportLocations() = read()
    @Synchronized fun exportLocalPasswords() = localPasswords.exportCredentials(read())
    @Synchronized fun exportRemoteCredentials() = read().filterNot { it.local }.mapNotNull(remoteCredentials::read)

    @Synchronized fun importLocalPasswords(records: List<VaultPasswordTransfer>) {
        val locations = read()
        require(records.all { password -> locations.any { it.matches(password) } }) { "Remember the matching vault location first" }
        localPasswords.importCredentials(records)
        updates.tryEmit(locations)
    }

    @Synchronized fun importRemoteCredentials(records: List<SavedRemoteVaultCredentials>) {
        val locations = read()
        val byId = locations.associateBy { it.id }
        require(records.all { login -> byId[login.id]?.sameCredentialTarget(login.location) == true }) { "Remember the matching vault location first" }
        remoteCredentials.importCredentials(records)
        updates.tryEmit(locations)
    }

    @Synchronized fun importLocations(records: List<RememberedVault>) {
        require(validLocations(records)) { "Invalid remembered vaults" }
        if (records.isEmpty()) return
        val merged = read().associateByTo(linkedMapOf()) { it.id }
        val changed = records.filter { record -> merged[record.id]?.sameCredentialTarget(record) != true }
        for (record in records) merged[record.id] = record
        val updated = merged.values.toList()
        write(updated) { changed.forEach(::clearCredential) }
        updates.tryEmit(updated)
    }

    private fun write(records: List<RememberedVault>, beforePublish: () -> Unit = {}) {
        if (records.isEmpty()) {
            beforePublish()
            catalog.delete()
        } else catalog.write(protection.encode(2, domain, locations, records), beforePublish)
    }

    private fun validLocations(records: List<RememberedVault>) =
        records.all { it.valid() } && records.distinctBy { it.id }.size == records.size
}
