package com.lunaexplorer.core

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

object JsonValueEdit {
    const val MAX_VALUE_BYTES = 64 * 1024

    fun validate(replacement: String, checkActive: () -> Unit = {}) {
        checkActive()
        withUtf8(replacement) { JsonTreeDocument.validateValue(it, checkActive) }
    }

    fun write(source: SeekableByteChannel, output: OutputStream, node: JsonTreeNode, expected: String,
        replacement: String, checkActive: () -> Unit = {}): String {
        require(node.valueBytes in 1..MAX_VALUE_BYTES.toLong()) { "This JSON value is too large to edit" }
        checkActive()
        return withUtf8(replacement) { next ->
            JsonTreeDocument.validateValue(next, checkActive)
            withUtf8(expected) { previous -> splice(source, output, node, previous, next, checkActive) }
        }
    }

    private fun splice(source: SeekableByteChannel, output: OutputStream, node: JsonTreeNode, previous: ByteArray,
        next: ByteArray, checkActive: () -> Unit): String {
        val length = source.size()
        require(length in 0..JsonTreeDocument.MAX_BYTES) { "This JSON file is too large to edit" }
        val offset = node.offset
        if (node.valueBytes != previous.size.toLong() || offset !in 0..length || previous.size > length - offset) changed()
        val tail = length - offset - previous.size
        require(length - previous.size + next.size <= JsonTreeDocument.MAX_BYTES) { "The edited JSON file would be too large" }

        val bytes = ByteArray(64 * 1024)
        val buffer = ByteBuffer.wrap(bytes)
        val digest = MessageDigest.getInstance("SHA-256")
        fun transfer(count: Long, hash: Boolean, consume: (Int) -> Unit) {
            var remaining = count
            while (remaining > 0) {
                checkActive()
                buffer.clear()
                buffer.limit(minOf(remaining, bytes.size.toLong()).toInt())
                val size = source.read(buffer)
                if (size <= 0) changed()
                if (hash) digest.update(bytes, 0, size)
                consume(size)
                remaining -= size
            }
        }
        fun verifyPrevious(hash: Boolean) {
            var checked = 0
            transfer(previous.size.toLong(), hash) { size ->
                for (index in 0 until size) {
                    if (bytes[index] != previous[checked++]) changed()
                }
            }
        }
        try {
            source.position(offset)
            verifyPrevious(hash = false)
            source.position(0)
            transfer(offset, hash = true) { output.write(bytes, 0, it) }
            verifyPrevious(hash = true)
            checkActive()
            output.write(next)
            transfer(tail, hash = true) { output.write(bytes, 0, it) }
            checkActive()
            if (source.size() != length) changed()
            return digest.digest().toHexString()
        } finally {
            bytes.fill(0)
        }
    }

    private inline fun <T> withUtf8(value: String, consume: (ByteArray) -> T): T {
        require(value.length <= MAX_VALUE_BYTES) { "This JSON value is too large to edit" }
        val encoded = try {
            Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value))
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("This JSON value contains invalid Unicode text", error)
        }
        try {
            require(encoded.remaining() <= MAX_VALUE_BYTES) { "This JSON value is too large to edit" }
            val bytes = ByteArray(encoded.remaining())
            encoded.get(bytes)
            try {
                return consume(bytes)
            } finally {
                bytes.fill(0)
            }
        } finally {
            if (encoded.hasArray()) encoded.array().fill(0)
        }
    }

    private fun changed(): Nothing = throw StorageException(StorageError.CONFLICT, "The JSON value changed while it was open")
}
