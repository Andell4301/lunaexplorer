package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.cryptomator.cryptomatorPasswordDigest
import com.lunaexplorer.app.storage.gocryptfs.gocryptfsConfigDigest
import kotlinx.serialization.Serializable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import javax.crypto.Cipher

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun vaultPasswordFolderId(canonicalPath: String): String? = try {
    sha256(canonicalPath.encodeToByteArray(throwOnInvalidSequence = true)).toHexString()
} catch (_: CharacterCodingException) { null }

private fun cryptomatorFolder(folder: File): Boolean =
    !Files.isRegularFile(folder.resolve("gocryptfs.conf").toPath(), NOFOLLOW_LINKS) &&
        Files.isRegularFile(folder.resolve("vault.cryptomator").toPath(), NOFOLLOW_LINKS)

private const val CRYPTOMATOR = "cryptomator"
private const val GOCRYPTFS = "gocryptfs"
private const val MAX_PASSWORD = 1 shl 20
private val DIGEST_HEX = Regex("[0-9a-f]{64}")

@Serializable
data class VaultPasswordTransfer(val format: String, val folderId: String, val configDigest: String, val password: String) {
    fun valid(): Boolean {
        if (format !in setOf(GOCRYPTFS, CRYPTOMATOR) || !DIGEST_HEX.matches(folderId) || !DIGEST_HEX.matches(configDigest) ||
            password.length !in 1..MAX_PASSWORD) return false
        val bytes = try { password.encodeToByteArray(throwOnInvalidSequence = true) }
        catch (_: CharacterCodingException) { return false }
        return try { bytes.size <= MAX_PASSWORD } finally { bytes.fill(0) }
    }

    override fun toString(): String = "VaultPasswordTransfer"
}

internal class VaultPasswordImportException(val imported: Int, cause: IOException) :
    IOException("Imported $imported vault passwords before the write failed", cause)

internal class SavedFileVaultPassword(val password: ByteArray, val configDigest: ByteArray, val format: String = GOCRYPTFS) {
    fun matchesConfig(contents: ByteArray): Boolean = MessageDigest.isEqual(configDigest, sha256(contents))
}

internal class FileVaultPasswords(
    private val directory: File,
    private val keys: VaultKeys,
    private val currentConfig: (File) -> ByteArray = { if (cryptomatorFolder(it)) cryptomatorPasswordDigest(it) else gocryptfsConfigDigest(it) },
) {
    private fun record(backing: File): File = File(directory,
        requireNotNull(vaultPasswordFolderId(backing.canonicalPath)) { "Invalid vault folder" })

    @Synchronized fun hasSaved(backing: File): Boolean = Files.isRegularFile(record(backing).toPath(), NOFOLLOW_LINKS)

    @Synchronized fun hasSavedAt(canonicalPath: String): Boolean =
        Files.isRegularFile(File(directory, requireNotNull(vaultPasswordFolderId(canonicalPath))).toPath(), NOFOLLOW_LINKS)

    @Synchronized fun hasAny(includeStaged: Boolean = true): Boolean = directory.list()?.any {
        if (includeStaged) recordId(it) != null else DIGEST_HEX.matches(it)
    } == true

    @Synchronized fun save(backing: File, configContents: ByteArray, password: ByteArray) {
        require(password.size in 1..MAX_PASSWORD) { "Password cannot be saved at this size" }
        val folder = backing.canonicalFile
        val file = record(folder)
        val config = sha256(configContents)
        checkConfig(folder, config)
        val staging = stage(file, config, password, if (cryptomatorFolder(folder)) CRYPTOMATOR else GOCRYPTFS)
        try { publish(staging, file) } finally { Files.deleteIfExists(staging) }
    }

    private fun stage(file: File, config: ByteArray, password: ByteArray, format: String): Path {
        val bytes = withCipher(Cipher.ENCRYPT_MODE, null, file, config, format) { cipher ->
            val iv = cipher.iv
            check(iv.size == IV_BYTES) { "Invalid vault cipher" }
            byteArrayOf(if (format == GOCRYPTFS) 1 else 2) + config + iv + cipher.doFinal(password)
        }
        Files.createDirectories(directory.toPath())
        val staging = Files.createTempFile(directory.toPath(), file.name + "-", ".writing")
        var ready = false
        try {
            FileChannel.open(staging, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                Channels.newOutputStream(channel).write(bytes)
                channel.force(true)
            }
            ready = true
            return staging
        } finally {
            if (!ready) Files.deleteIfExists(staging)
        }
    }

    private fun publish(staging: Path, destination: File) {
        Files.move(staging, destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    @Synchronized fun read(backing: File): SavedFileVaultPassword {
        val folder = backing.canonicalFile
        return readRecord(record(folder), folder)
    }

    private fun readRecord(file: File, backing: File? = null): SavedFileVaultPassword {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("No saved vault password")
        Files.newByteChannel(file.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            val input = DataInputStream(Channels.newInputStream(channel))
            val length = channel.size()
            if (length !in (HEADER + TAG_BYTES + 1L)..(HEADER + TAG_BYTES + MAX_PASSWORD.toLong())) throw IOException("Invalid saved vault password")
            val format = when (input.read()) {
                1 -> GOCRYPTFS
                2 -> CRYPTOMATOR
                else -> throw IOException("Invalid saved vault password")
            }
            val config = ByteArray(DIGEST_BYTES).also(input::readFully)
            if (backing != null) checkConfig(backing, config)
            val iv = ByteArray(IV_BYTES).also(input::readFully)
            val ciphertext = ByteArray(length.toInt() - HEADER).also(input::readFully)
            if (input.read() != -1) throw IOException("Invalid saved vault password")
            return SavedFileVaultPassword(withCipher(Cipher.DECRYPT_MODE, iv, file, config, format) { it.doFinal(ciphertext) }, config, format)
        }
    }

    @Synchronized fun exportCredentials(locations: List<RememberedVault>? = null): List<VaultPasswordTransfer> {
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: throw IOException("Cannot read saved vault passwords")
        val included = locations?.filter { it.local }?.groupBy { vaultPasswordFolderId(it.path) }
        return files.filter { DIGEST_HEX.matches(it.name) && (included == null || it.name in included) }.sortedBy { it.name }.mapNotNull { file ->
            val saved = readRecord(file)
            try {
                VaultPasswordTransfer(saved.format, file.name, saved.configDigest.toHexString(),
                    saved.password.decodeToString(throwOnInvalidSequence = true)).takeIf { transfer ->
                    included == null || included[file.name].orEmpty().any { it.matches(transfer) }
                }
            } finally { saved.password.fill(0) }
        }
    }

    @Synchronized fun importCredentials(records: List<VaultPasswordTransfer>) {
        val seen = mutableSetOf<String>()
        require(records.all { it.valid() && seen.add(it.folderId) }) { "Invalid saved vault credentials" }
        val staged = mutableListOf<Pair<Path, File>>()
        var imported = 0
        try {
            for (record in records) {
                val file = File(directory, record.folderId)
                val password = record.password.encodeToByteArray(throwOnInvalidSequence = true)
                try { staged.add(stage(file, record.configDigest.hexToByteArray(), password, record.format) to file) }
                finally { password.fill(0) }
            }
            for ((staging, file) in staged) {
                publish(staging, file)
                imported++
            }
        } catch (error: IOException) {
            throw VaultPasswordImportException(imported, error)
        } finally {
            for ((staging, _) in staged) Files.deleteIfExists(staging)
        }
    }

    private fun checkConfig(folder: File, config: ByteArray) {
        if (!MessageDigest.isEqual(config, currentConfig(folder))) throw IOException("Vault configuration changed. Enter the vault password.")
    }

    private fun <T> withCipher(mode: Int, iv: ByteArray?, file: File, config: ByteArray, format: String, block: (Cipher) -> T): T = try {
        val cipher = keys.cipher(mode, locked = true, iv = iv)
        cipher.updateAAD((if (format == GOCRYPTFS) DOMAIN else CRYPTOMATOR_DOMAIN) + file.name.toByteArray(Charsets.US_ASCII) + config)
        block(cipher)
    } catch (error: Exception) {
        if (keys.needsPerson(error)) throw VaultLocked()
        throw VaultUnreadable("Saved vault password is unavailable", error)
    }

    @Synchronized fun forget(backing: File) = removeRecords(record(backing).name)

    @Synchronized fun snapshot(canonicalPath: String): () -> Unit {
        val file = VaultRecordFile(File(directory, requireNotNull(vaultPasswordFolderId(canonicalPath))))
        val previous = file.read()
        return {
            synchronized(this) {
                if (!previous.contentEquals(file.read())) {
                    if (previous == null) file.delete() else file.write(previous)
                }
            }
        }
    }

    @Synchronized fun forgetAt(canonicalPath: String) = removeRecords(requireNotNull(vaultPasswordFolderId(canonicalPath)))

    @Synchronized fun forgetAll() = removeRecords(null)

    private fun removeRecords(id: String?) {
        if (!directory.exists()) return
        val files = directory.listFiles() ?: throw IOException("Cannot read saved vault passwords")
        for (file in files) {
            val owner = recordId(file.name) ?: continue
            if (id == null || id == owner) Files.deleteIfExists(file.toPath())
        }
    }

    private fun recordId(name: String): String? =
        (if (name.endsWith(".writing")) name.substringBefore('-') else name).takeIf(DIGEST_HEX::matches)

    private companion object {
        val DOMAIN = "luna.filevault.password.v1".toByteArray(Charsets.US_ASCII)
        val CRYPTOMATOR_DOMAIN = "luna.filevault.cryptomator.password.v1".toByteArray(Charsets.US_ASCII)
        const val DIGEST_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val HEADER = 1 + DIGEST_BYTES + IV_BYTES
    }
}
