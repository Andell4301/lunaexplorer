package com.lunaexplorer.app.storage

import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import javax.crypto.Cipher
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal class VaultRecordFile(file: File) {
    private val target = file.toPath()
    private val staging = target.resolveSibling(file.name + ".writing")
    fun exists() = Files.isRegularFile(target, NOFOLLOW_LINKS)

    fun read(): ByteArray? {
        if (Files.notExists(target, NOFOLLOW_LINKS)) return null
        if (!exists()) throw VaultUnreadable("Vault data is unavailable")
        return Files.newByteChannel(target, READ, NOFOLLOW_LINKS).use { Channels.newInputStream(it).readBytes() }
    }

    fun write(bytes: ByteArray, beforePublish: () -> Unit = {}) {
        Files.createDirectories(target.parent)
        try {
            FileChannel.open(staging, CREATE, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS).use { output ->
                Channels.newOutputStream(output).write(bytes)
                output.force(true)
            }
            beforePublish()
            Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(staging) }
    }

    fun delete() {
        Files.deleteIfExists(staging)
        Files.deleteIfExists(target)
    }
}

internal class VaultRecordCipher(private val keys: VaultKeys) {
    private val codec = Json { ignoreUnknownKeys = true }

    fun requireAuthentication() {
        withCipher(Cipher.ENCRYPT_MODE, null) { }
    }

    fun <T> encode(version: Byte, domain: String, schema: KSerializer<T>, value: T): ByteArray {
        val clear = codec.encodeToString(schema, value).toByteArray()
        return try {
            withCipher(Cipher.ENCRYPT_MODE, null) { cipher ->
                cipher.updateAAD(domain.toByteArray())
                check(cipher.iv.size == IV_BYTES)
                byteArrayOf(version) + cipher.iv + cipher.doFinal(clear)
            }
        } finally { clear.fill(0) }
    }

    fun <T> decode(version: Byte, domain: String, bytes: ByteArray, schema: KSerializer<T>): T {
        if (bytes.size < 1 + IV_BYTES + 16 || bytes[0] != version) throw VaultUnreadable("Invalid vault data")
        val clear = withCipher(Cipher.DECRYPT_MODE, bytes.copyOfRange(1, 1 + IV_BYTES)) { cipher ->
            cipher.updateAAD(domain.toByteArray())
            cipher.doFinal(bytes, 1 + IV_BYTES, bytes.size - 1 - IV_BYTES)
        }
        return try { codec.decodeFromString(schema, clear.decodeToString()) }
            catch (_: SerializationException) { throw VaultUnreadable("Invalid vault data") }
            finally { clear.fill(0) }
    }

    private inline fun <T> withCipher(mode: Int, iv: ByteArray?, use: (Cipher) -> T): T = try {
        use(keys.cipher(mode, locked = true, iv = iv))
    } catch (error: Exception) {
        if (keys.needsPerson(error)) throw VaultLocked()
        throw VaultUnreadable("Vault data is unavailable", error)
    }

    private companion object { const val IV_BYTES = 12 }
}
