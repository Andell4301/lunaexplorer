package com.lunaexplorer.app.storage.lunacrypt

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException

internal enum class LunaCryptCreationOutcome { CREATED, CONFIRM_SIZE }

internal class LunaCryptSizeConfirmation : Exception()

internal data class LunaCryptArgon2id(val memoryKiB: Int = 64 * 1024, val passes: Int = 3, val lanes: Int = 4) {
    init {
        require(memoryKiB in memoryKiBRange) { "Argon2id memory must be 8–${memoryKiBRange.last / 1024} MiB" }
        require(passes in passesRange) { "Argon2id passes must be 1–${passesRange.last}" }
        require(lanes in lanesRange) { "Argon2id lanes must be 1–${lanesRange.last}" }
    }

    companion object {
        private val memoryKiBRange = memoryKiBRange(is64Bit = true)
        private val passesRange = passesRange(is64Bit = true)
        val lanesRange = 1..32

        fun memoryKiBRange(is64Bit: Boolean) = 8 * 1024..((if (is64Bit) 4 else 1) * 1024 * 1024)
        fun passesRange(is64Bit: Boolean) = 1..(if (is64Bit) 128 else 32)
    }
}

internal data class LunaCryptCreation(
    val capacity: Long,
    val cipher: LunaCryptCipher = LunaCryptCipher.XCHACHA20_POLY1305,
    val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    val catalogCapacity: Long? = null,
    val fill: Boolean = false,
    val argon2id: LunaCryptArgon2id = LunaCryptArgon2id(),
) {
    init {
        require(chunkSize in chunkSizes) { "Invalid chunk size" }
        require(capacity in 1..maximumCapacity(chunkSize)) { "Enter a valid capacity" }
        require(catalogCapacity == null || catalogCapacity in catalogCapacityRange) { "Enter a valid catalog capacity" }
    }

    val containerBytes: Long get() {
        // LunaCrypt v0.4.0 rounds data and both catalog records to whole encrypted chunks.
        val chunk = chunkSize.toLong()
        val catalog = catalogCapacity ?: capacity.divCeil(512).coerceIn(16L shl 20, catalogCapacityRange.last)
        val records = capacity.divCeil(chunk) + 2 * (catalog + 72).divCeil(chunk)
        val overhead = if (cipher == LunaCryptCipher.CASCADE) 56L else 40L
        return 8192 + records * (chunk + overhead)
    }

    fun checkSpace(availableBytes: Long?, confirmedLarge: Boolean) {
        if (availableBytes == null || availableBytes < 0) {
            throw StorageException(StorageError.IO, "Could not check available disk space")
        }
        val bytes = containerBytes
        if (bytes >= availableBytes - availableBytes / 10) {
            throw StorageException(StorageError.NO_SPACE, "Vault size must be less than 90% of available disk space")
        }
        if (!confirmedLarge && bytes > availableBytes / 4) throw LunaCryptSizeConfirmation()
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 64 * 1024
        val chunkSizes = (12..24).map { 1 shl it }
        val catalogCapacityRange = (1L shl 20)..44_804_446L

        fun maximumCapacity(chunkSize: Int): Long = minOf(1L shl 48, chunkSize * 100_000_000L)
    }
}

private fun Long.divCeil(divisor: Long): Long = (this + divisor - 1) / divisor
