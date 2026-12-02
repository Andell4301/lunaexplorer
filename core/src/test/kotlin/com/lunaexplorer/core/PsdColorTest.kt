package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdColorTest {
    @Test fun `unprofiled sixteen bit CMYK uses inverted ink amounts in a full resolution region`() {
        val document = PsdDocument.read(psd(4, 16, 4, 3) {
            for (plane in listOf(
                intArrayOf(65535, 32768, 0), intArrayOf(65535, 49152, 65535),
                intArrayOf(65535, 65535, 65535), intArrayOf(65535, 49152, 0),
            )) plane.forEach(::writeShort)
        })

        assertArrayEquals(intArrayOf(rgb(255, 255, 255), rgb(96, 143, 191), rgb(0, 0, 0)), document.render()!!.argb)
        assertArrayEquals(intArrayOf(rgb(96, 143, 191)), document.renderRegion(1, 0, 1, 1)!!.argb)
    }

    @Test fun `Lab composites match the Little CMS D50 to sRGB reference`() {
        val document = PsdDocument.read(psd(9, 8, 3, 3) {
            write(byteArrayOf(165.toByte(), 128.toByte(), 230.toByte(), 170.toByte(), 128.toByte(), 110,
                95, 128.toByte(), 190.toByte()))
        })

        assertArrayEquals(intArrayOf(rgb(208, 128, 217), rgb(119, 119, 119), rgb(221, 235, 101)), document.render()!!.argb)
    }

    @Test fun `an embedded Adobe RGB matrix and tone curve applies to both preview and detail`() {
        val profile = matrixProfile()
        val document = PsdDocument.read(psd(3, 8, 3, 3, profile) {
            write(byteArrayOf(100, 70, 40, 160.toByte(), 190.toByte(), 40, 190.toByte(), 105, 40))
        })

        assertArrayEquals(intArrayOf(rgb(53, 161, 193), rgb(0, 191, 99), rgb(35, 35, 35)), document.render()!!.argb)
        assertEquals(rgb(0, 191, 99), document.renderRegion(1, 0, 1, 1)!!.argb.single())
    }

    @Test fun `a malformed color profile falls back to the image samples`() {
        val profile = matrixProfile().also { it[136] = 127 }
        val document = PsdDocument.read(psd(3, 8, 3, 1, profile) { write(byteArrayOf(100, 80, 60)) })

        assertEquals(rgb(100, 80, 60), document.render()!!.argb.single())
    }

    @Test fun `saving a color managed layer edit retains the original working space`() {
        val profile = matrixProfile()
        val source = psd(3, 8, 3, 1, profile, rasterLayers()) { write(byteArrayOf(0, -1, 0)) }
        val document = PsdDocument.read(source)
        assertTrue(document.editable)
        val edited = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        val output = ByteArrayOutputStream().also { document.write(edited, it) }.toByteArray()

        assertEquals(rgb(53, 161, 193), document.render(edited)!!.argb.single())
        val written = PsdDocument.read(output)
        assertEquals(rgb(53, 161, 193), written.render()!!.argb.single())
        assertEquals(rgb(53, 161, 193), written.renderRegion(0, 0, 1, 1)!!.argb.single())
        assertArrayEquals(profile, output.copyOfRange(46, 46 + profile.size))
    }

    @Test fun `linear floating point shadows use the sRGB toe before quantization`() {
        val document = PsdDocument.read(psd(3, 32, 3, 1) {
            writeFloat(0.001f)
            writeFloat(0.003f)
            writeFloat(0.018f)
        })

        assertEquals(rgb(3, 10, 36), document.render()!!.argb.single())
    }

    private fun matrixProfile(): ByteArray {
        val curves = data { writeBytes("curv"); writeInt(0); writeInt(1); writeShort(563); writeShort(0) }
        val tags = linkedMapOf(
            "rXYZ" to xyz(39960, 20389, 1276), "gXYZ" to xyz(13453, 41004, 3989), "bXYZ" to xyz(9777, 4143, 48796),
            "rTRC" to curves, "gTRC" to curves, "bTRC" to curves,
        )
        val tableEnd = 132 + 12 * tags.size
        return data {
            writeInt(tableEnd + tags.values.sumOf { it.size }); writeInt(0); writeInt(0x02100000)
            writeBytes("mntrRGB XYZ "); write(ByteArray(12)); writeBytes("acsp"); write(ByteArray(88))
            writeInt(tags.size)
            var offset = tableEnd
            for ((id, value) in tags) {
                writeBytes(id); writeInt(offset); writeInt(value.size)
                offset += value.size
            }
            tags.values.forEach(::write)
        }
    }

    private fun xyz(x: Int, y: Int, z: Int): ByteArray = data {
        writeBytes("XYZ "); writeInt(0); writeInt(x); writeInt(y); writeInt(z)
    }

    private fun rasterLayers(): ByteArray = data {
        val records = data {
            writeShort(2)
            for (name in listOf("Base", "Top")) {
                writeInt(0); writeInt(0); writeInt(1); writeInt(1); writeShort(3)
                repeat(3) { writeShort(it); writeInt(3) }
                writeBytes("8BIMnorm"); writeByte(255); writeByte(0); writeByte(8); writeByte(0)
                val extra = data {
                    writeInt(0); writeInt(0); writeByte(name.length); writeBytes(name)
                    repeat((-name.length - 1) and 3) { writeByte(0) }
                }
                writeInt(extra.size); write(extra)
            }
            for (value in intArrayOf(100, 160, 190, 0, 255, 0)) { writeShort(0); writeByte(value) }
        }
        writeInt(records.size + (records.size and 1)); write(records)
        if (records.size and 1 != 0) writeByte(0)
        writeInt(0)
    }

    private fun psd(mode: Int, depth: Int, channels: Int, width: Int, profile: ByteArray? = null,
        layers: ByteArray = byteArrayOf(),
        pixels: DataOutputStream.() -> Unit): ByteArray = data {
        writeBytes("8BPS"); writeShort(1); write(ByteArray(6)); writeShort(channels)
        writeInt(1); writeInt(width); writeShort(depth); writeShort(mode); writeInt(0)
        if (profile == null) writeInt(0) else {
            writeInt(12 + profile.size + (profile.size and 1))
            writeBytes("8BIM"); writeShort(1039); writeShort(0); writeInt(profile.size); write(profile)
            if (profile.size and 1 == 1) writeByte(0)
        }
        writeInt(layers.size); write(layers); writeShort(0); pixels()
    }

    private fun data(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().run {
        DataOutputStream(this).use { it.write() }
        toByteArray()
    }

    private fun rgb(red: Int, green: Int, blue: Int) = (255 shl 24) or (red shl 16) or (green shl 8) or blue
}
