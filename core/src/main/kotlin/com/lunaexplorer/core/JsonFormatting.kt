package com.lunaexplorer.core

import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

object JsonFormatting {
    fun write(source: SeekableByteChannel, output: OutputStream, pretty: Boolean, checkActive: () -> Unit = {}) {
        JsonTreeDocument.validate(source, checkActive)
        source.position(0)
        val bytes = ByteBuffer.allocate(64 * 1024)
        val target = BufferedOutputStream(output, bytes.capacity())
        val spaces = ByteArray(128) { ' '.code.toByte() }
        var depth = 0
        var previous = -1
        var inString = false
        var escaped = false

        fun newLine() {
            target.write('\n'.code)
            var remaining = depth * 2
            while (remaining > 0) {
                val length = minOf(remaining, spaces.size)
                target.write(spaces, 0, length)
                remaining -= length
            }
        }

        try {
            bytes.limit(3)
            while (bytes.hasRemaining()) {
                checkActive()
                val count = source.read(bytes)
                if (count < 0) break
                if (count == 0) throw IOException("The JSON stopped returning bytes")
            }
            if (!bytes.array().let { it[0] == 0xef.toByte() && it[1] == 0xbb.toByte() && it[2] == 0xbf.toByte() }) {
                source.position(0)
            }
            while (true) {
                checkActive()
                bytes.clear()
                val count = source.read(bytes)
                if (count < 0) break
                if (count == 0) throw IOException("The JSON stopped returning bytes")
                for (index in 0 until count) {
                    val byte = bytes.array()[index].toInt() and 255
                    if (inString) {
                        target.write(byte)
                        if (escaped) escaped = false
                        else if (byte == '\\'.code) escaped = true
                        else if (byte == '"'.code) inString = false
                        continue
                    }
                    if (byte == ' '.code || byte == '\t'.code || byte == '\r'.code || byte == '\n'.code) continue
                    if (pretty) {
                        when (byte) {
                            '}'.code, ']'.code -> {
                                depth--
                                if (previous != '{'.code && previous != '['.code) newLine()
                            }
                            else -> if (previous == ','.code || previous == '{'.code || previous == '['.code) newLine()
                        }
                    }
                    target.write(byte)
                    when (byte) {
                        '"'.code -> inString = true
                        '{'.code, '['.code -> depth++
                        ':'.code -> if (pretty) target.write(' '.code)
                    }
                    previous = byte
                }
            }
            checkActive()
            if (pretty) target.write('\n'.code)
            target.flush()
        } finally {
            bytes.array().fill(0)
        }
    }
}
