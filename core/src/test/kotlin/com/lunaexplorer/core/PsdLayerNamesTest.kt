package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PsdLayerNamesTest {
    @Test fun `legacy names support Mac Roman and UTF-8`() {
        val macRoman = byteArrayOf(99, 97, 102, 0x8e.toByte())
        assertEquals("café", PsdDocument.read(psd(macRoman)).layers.single().name)
        assertEquals("花 🌸", PsdDocument.read(psd("花 🌸".encodeToByteArray())).layers.single().name)
    }

    @Test fun `a Unicode name follows an unpadded Pascal name`() {
        val document = PsdDocument.read(psd("??".encodeToByteArray(), unicodeName("花 🌸"), namePadding = 0))

        assertEquals("花 🌸", document.layers.single().name)
        assertFalse(document.editable)
    }

    @Test fun `a Unicode name follows an odd-length unpadded tag`() {
        val packed = tag("lyid", byteArrayOf(1)) + unicodeName("Layer 🍃")
        val document = PsdDocument.read(psd("??".encodeToByteArray(), packed))

        assertEquals("Layer 🍃", document.layers.single().name)
        assertFalse(document.editable)
    }

    @Test fun `an invalid Unicode name falls back to the Pascal name`() {
        val tag = tag("luni", psdBytes { writeInt(1); writeShort(0xd800) })
        val document = PsdDocument.read(psd("Leaves".encodeToByteArray(), tag))

        assertEquals("Leaves", document.layers.single().name)
    }

    private fun unicodeName(name: String): ByteArray =
        tag("luni", psdBytes { writeInt(name.length); writeChars(name) })

    private fun tag(key: String, body: ByteArray): ByteArray = psdBytes {
        writeBytes("8BIM")
        writeBytes(key)
        section(body)
    }

    private fun psd(legacyName: ByteArray, tags: ByteArray = byteArrayOf(),
        namePadding: Int = (-legacyName.size - 1) and 3): ByteArray {
        val layer = psdBytes {
            writeShort(1)
            writeInt(0); writeInt(0); writeInt(1); writeInt(1)
            writeShort(3)
            for (channel in 0..2) {
                writeShort(channel); writeInt(3)
            }
            writeBytes("8BIMnorm")
            writeByte(255); writeByte(0); writeByte(0); writeByte(0)
            section(psdBytes {
                writeInt(0); writeInt(0)
                writeByte(legacyName.size); write(legacyName)
                repeat(namePadding) { writeByte(0) }
                write(tags)
            })
            repeat(3) { writeShort(0); writeByte(0) }
        }
        return psdBytes {
            writeBytes("8BPS"); writeShort(1); write(ByteArray(6))
            writeShort(3); writeInt(1); writeInt(1); writeShort(8); writeShort(3)
            writeInt(0); writeInt(0)
            section(psdBytes {
                section(if (layer.size % 2 == 0) layer else layer + byteArrayOf(0))
                writeInt(0)
            })
            writeShort(0); write(ByteArray(3))
        }
    }

    private fun DataOutputStream.section(bytes: ByteArray) {
        writeInt(bytes.size); write(bytes)
    }

    private fun psdBytes(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(block) }.toByteArray()
}
