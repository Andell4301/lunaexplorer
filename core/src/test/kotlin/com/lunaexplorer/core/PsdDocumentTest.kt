package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdDocumentTest {
    @Test fun `layers expose nested and empty folders in Photoshop panel order`() {
        val document = PsdDocument.read(psd(layers = listOf(
            Layer("Bottom", BLUE),
            Layer("Outer marker", null, divider = 3),
            Layer("Last child", RED),
            Layer("Empty marker", null, divider = 3),
            Layer("Empty folder", null, divider = 1),
            Layer("Inner marker", null, divider = 3),
            Layer("Inner child", BLUE),
            Layer("Inner folder", null, divider = 1, nestedDivider = 2),
            Layer("First child", RED),
            Layer("Outer folder", null, divider = 1, visible = false),
            Layer("Top", RED),
        )))

        val layers = document.layers
        assertEquals(listOf(
            "Top", "Outer folder", "First child", "Inner folder", "Inner child", "Empty folder", "Last child", "Bottom",
        ), layers.map(PsdLayer::name))
        val outer = layers[1]
        val inner = layers[3]
        assertEquals(listOf(null, null, outer.id, outer.id, inner.id, outer.id, outer.id, null),
            layers.map(PsdLayer::parentId))
        assertEquals(listOf(null, true, null, false, null, true, null, null), layers.map(PsdLayer::folderInitiallyOpen))
        assertFalse(outer.visible)
        assertTrue(layers[2].visible)
        assertTrue(document.editable)
    }

    @Test fun `an incomplete folder still exposes layers beside the saved composite`() {
        val document = PsdDocument.read(psd(layers = listOf(
            Layer("Other layer", BLUE), Layer("Incomplete folder", null, divider = 2),
        )))
        assertEquals(listOf("Incomplete folder", "Other layer"), document.layers.map(PsdLayer::name))
        assertEquals(listOf(null, null), document.layers.map(PsdLayer::parentId))
        assertFalse(document.canPreviewLayerVisibility)
        assertArrayEquals(intArrayOf(RED, RED), document.render()!!.argb)
    }

    @Test fun `the saved composite can be previewed without decoding the layers`() {
        val document = PsdDocument.read(psd(layers = listOf(Layer("Effect", BLUE, blend = "diss"))))
        assertEquals(listOf("Effect"), document.layers.map(PsdLayer::name))
        assertFalse(document.editable)
        assertArrayEquals(intArrayOf(RED, RED), document.render()!!.argb)
    }

    @Test fun `reordering and renaming raster layers survives a PSD round trip`() {
        val document = PsdDocument.read(psd(layers = listOf(Layer("Bottom", BLUE), Layer("Top", RED))))
        assertTrue(document.editable)
        assertEquals(listOf("Top", "Bottom"), document.layers.map(PsdLayer::name))
        val updated = document.layers.reversed().map {
            if (it.name == "Bottom") it.copy(name = "蓝 🌙", opacity = 128) else it
        }
        assertArrayEquals(intArrayOf(0xff7f0080.toInt(), 0xff7f0080.toInt()), document.render(updated)!!.argb)
        assertArrayEquals(intArrayOf(0xff7f0080.toInt()), document.renderRegion(1, 0, 1, 1, updated)!!.argb)
        val reopened = PsdDocument.read(ByteArrayOutputStream().also { document.write(updated, it) }.toByteArray())
        assertTrue(reopened.editable)
        assertEquals(listOf("蓝 🌙", "Top"), reopened.layers.map(PsdLayer::name))
        assertEquals(128, reopened.layers.first().opacity)
        assertArrayEquals(document.render(updated)!!.argb, reopened.render()!!.argb)
    }

    @Test fun `hiding a background preserves transparency in the saved composite`() {
        val document = PsdDocument.read(psd(layers = listOf(Layer("Background", RED))))
        val hidden = document.layers.map { it.copy(visible = false) }
        val reopened = PsdDocument.read(ByteArrayOutputStream().also { document.write(hidden, it) }.toByteArray())
        assertFalse(reopened.layers.single().visible)
        assertArrayEquals(intArrayOf(0, 0), reopened.render()!!.argb)
    }

    @Test fun `a saved raster group edit preserves nesting and matches its preview at native resolution`() {
        val document = PsdDocument.read(psd(layers = listOf(
            Layer("Background", RED),
            Layer("Marker", null, divider = 3),
            Layer("Top", BLUE),
            Layer("Group", null, divider = 2),
        )))
        assertTrue(document.editable)
        val edited = document.layers.map { if (it.name == "Group") it.copy(name = "New group", opacity = 128) else it }
        val expected = intArrayOf(0xff7f0080.toInt(), 0xff7f0080.toInt())
        assertArrayEquals(expected, document.render(edited)!!.argb)
        assertArrayEquals(expected, document.renderRegion(0, 0, 2, 1, edited)!!.argb)
        val saved = ByteArrayOutputStream().also { document.write(edited, it) }.toByteArray()
        val reopened = PsdDocument.read(saved)
        assertTrue(reopened.editable)
        assertEquals(edited, reopened.layers)
        assertArrayEquals(expected, reopened.render()!!.argb)
        assertTrue(runCatching {
            document.write(edited.reversed(), ByteArrayOutputStream())
        }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun `moving a nested folder and its siblings preserves descendants and updates the composite`() {
        val active = resource(1024, byteArrayOf(0, 5))
        val linked = resource(1026, ByteArray(14) { it.toByte() })
        val enabled = resource(1072, ByteArray(7) { it.toByte() })
        val document = PsdDocument.read(psd(layers = listOf(
            Layer("Background", BLUE),
            Layer("Outer marker", null, divider = 3),
            Layer("Inner marker", null, divider = 3),
            Layer("Paint", GREEN),
            Layer("Inner", null, divider = 1),
            Layer("Overlay", RED),
            Layer("Outer", null, divider = 2),
        ), resources = active + linked + enabled))
        val (outer, overlay, inner, paint, background) = document.layers
        val movedInner = document.moveLayer(document.layers, inner.id, overlay.id)
        assertEquals(listOf(outer, inner, paint, overlay, background), movedInner)
        assertEquals(movedInner, document.moveLayer(movedInner, paint.id, overlay.id))
        assertArrayEquals(intArrayOf(GREEN), document.renderRegion(1, 0, 1, 1, movedInner)!!.argb)
        val movedOuter = document.moveLayer(movedInner, outer.id, background.id)
        val saved = ByteArrayOutputStream().also { document.write(movedOuter, it) }.toByteArray()
        val reopened = PsdDocument.read(saved)
        assertEquals(listOf("Background", "Outer", "Inner", "Paint", "Overlay"), reopened.layers.map(PsdLayer::name))
        val (_, savedOuter, savedInner, savedPaint, savedOverlay) = reopened.layers
        assertEquals(savedOuter.id, savedInner.parentId)
        assertEquals(savedInner.id, savedPaint.parentId)
        assertEquals(savedOuter.id, savedOverlay.parentId)
        assertArrayEquals(intArrayOf(BLUE, BLUE), document.render(movedOuter)!!.argb)
        assertArrayEquals(intArrayOf(BLUE, BLUE), reopened.render()!!.argb)
        val order = listOf(1, 5, 2, 3, 4, 6, 0)
        val expectedResources = resource(1024, byteArrayOf(0, 1)) +
            resource(1026, order.flatMap { listOf((it * 2).toByte(), (it * 2 + 1).toByte()) }.toByteArray()) +
            resource(1072, order.map(Int::toByte).toByteArray())
        val resourcesLength = ByteBuffer.wrap(saved, 30, 4).int
        assertArrayEquals(expectedResources, saved.copyOfRange(34, 34 + resourcesLength))
    }

    @Test fun `an edited blend mode matches the native tile and reopens as an editable layer`() {
        val document = PsdDocument.read(psd(layers = listOf(
            Layer("Background", RED), Layer("Top", BLUE),
        )))
        val edited = document.layers.map { if (it.name == "Top") it.copy(blendMode = PsdBlendMode.SCREEN) else it }
        val expected = 0xffff00ff.toInt()
        assertArrayEquals(intArrayOf(expected, expected), document.render(edited)!!.argb)
        assertArrayEquals(intArrayOf(expected), document.renderRegion(1, 0, 1, 1, edited)!!.argb)
        val reopened = PsdDocument.read(ByteArrayOutputStream().also { document.write(edited, it) }.toByteArray())
        assertEquals(PsdBlendMode.SCREEN, reopened.layers.first().blendMode)
        assertTrue(PsdBlendMode.MULTIPLY in reopened.blendModesFor(reopened.layers.first().id))
        assertArrayEquals(intArrayOf(expected, expected), reopened.render()!!.argb)
    }

    @Test fun `a flat eight bit PSB saves visual edits as PSB`() {
        val properties = property("fxrp", ByteArray(16)) + property("shmd", data {
            writeInt(1)
            writeBytes("8BIMcust")
            writeInt(0)
            section(byteArrayOf(0, 0, 0, 0))
        })
        val filterMask = data {
            writeBytes("8B64FMsk")
            writeLong(12)
            write(ByteArray(10))
            writeShort(50)
        }
        val document = PsdDocument.read(psd(
            layers = listOf(Layer("Background", RED, extra = properties), Layer("Top", BLUE, extra = properties)),
            global = data { writeInt(0); write(filterMask) },
            resources = resource(1013, byteArrayOf(0, 0)) + resource(1054, ByteArray(4)),
            version = 2,
        ))
        assertTrue(document.largeDocument)
        assertTrue(document.canReorderLayers)
        val edited = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        val saved = ByteArrayOutputStream().also { document.write(edited, it) }.toByteArray()
        val reopened = PsdDocument.read(saved)
        assertTrue(reopened.largeDocument)
        assertEquals(edited, reopened.layers)
        assertArrayEquals(intArrayOf(RED, RED), reopened.render()!!.argb)
    }

    @Test fun `renaming alone retains the saved pixels while updating the layer name`() {
        val document = PsdDocument.read(psd(layers = listOf(Layer("Original", BLUE))))
        val renamed = document.layers.map { it.copy(name = "New Layer") }
        assertArrayEquals(intArrayOf(RED, RED), document.render(renamed)!!.argb)
        val reopened = PsdDocument.read(ByteArrayOutputStream().also { document.write(renamed, it) }.toByteArray())
        assertEquals("New Layer", reopened.layers.single().name)
        assertArrayEquals(intArrayOf(RED, RED), reopened.render()!!.argb)
    }

    @Test fun `renaming a masked layer and its folder preserves every unrelated byte`() {
        val mask = data {
            writeInt(0); writeInt(0); writeInt(1); writeInt(2)
            writeByte(255); writeByte(0); writeShort(0)
        }
        val effect = property("lrFX", byteArrayOf(3, 1, 4, 1, 5))
        val content = listOf(
            Layer("Marker", null, divider = 3),
            Layer("Layer", BLUE, blend = "mul ", mask = mask, extra = effect),
            Layer("Folder", null, divider = 2),
            Layer("Unchanged", RED, extra = effect),
        )
        val resources = resource(4002, byteArrayOf(2, 7, 1, 8))
        val global = data { writeInt(3); write(byteArrayOf(4, 5, 6)) } +
            property("TEST", byteArrayOf(7, 8, 9, 0))
        val source = psd(layers = content, resources = resources, global = global)
        val document = PsdDocument.read(source)
        val edited = document.layers.map { layer -> when (layer.name) {
            "Layer" -> layer.copy(name = "蓝 🌙")
            "Folder" -> layer.copy(name = "Closed")
            else -> layer
        } }
        assertFalse(document.editable)
        assertTrue(document.canRenameLayers)
        assertArrayEquals(document.render()!!.argb, document.render(edited)!!.argb)
        val saved = ByteArrayOutputStream().also { document.write(edited, it) }.toByteArray()
        val expected = psd(layers = content.map { layer -> when (layer.name) {
            "Layer" -> layer.copy(name = "? ??", extra = effect + savedName("蓝 🌙"))
            "Folder" -> layer.copy(name = "Closed", extra = savedName("Closed"))
            else -> layer
        } }, resources = resources, global = global)
        assertArrayEquals(expected, saved)
        assertEquals(edited, PsdDocument.read(saved).layers)
        assertTrue(runCatching {
            document.write(edited.map { it.copy(opacity = 10) }, ByteArrayOutputStream())
        }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun `a high depth PSB retains its enclosing layer blocks and padding on rename`() {
        val global = data { writeInt(0) } + property("TEST", byteArrayOf(7, 8, 9, 0))
        val following = property("ALFA", byteArrayOf(1, 2, 3, 4))
        val content = listOf(Layer("Layer", BLUE, extra = property("lrFX", byteArrayOf(9, 8, 7, 6))))
        val source = psd(layers = content, global = global, following = following, version = 2, depth = 16)
        val document = PsdDocument.read(source)
        val edited = document.layers.map { it.copy(name = "Rename 🍃") }
        assertTrue(document.canRenameLayers)
        val saved = ByteArrayOutputStream().also { document.write(edited, it) }.toByteArray()
        val expected = psd(layers = content.map { layer ->
            layer.copy(name = "Rename ??", extra = layer.extra + savedName("Rename 🍃"))
        }, global = global, following = following, version = 2, depth = 16)
        assertArrayEquals(expected, saved)
        assertEquals(edited, PsdDocument.read(saved).layers)
    }

    @Test fun `a large seekable PSD streams an unchanged composite through a rename`() {
        val trailing = 70L * 1024 * 1024
        val file = Files.createTempFile("luna-psd-", ".psd")
        try {
            val input = psd(layers = listOf(Layer("Original", BLUE, blend = "diss")))
            val renamed = psd(layers = listOf(Layer("Renamed", BLUE, blend = "diss", extra = savedName("Renamed"))))
            Files.newByteChannel(file, StandardOpenOption.WRITE).use { channel ->
                channel.write(ByteBuffer.wrap(input))
                channel.position(input.size + trailing - 1)
                channel.write(ByteBuffer.wrap(byteArrayOf(0)))
            }
            val expected = MessageDigest.getInstance("SHA-256")
            expected.update(renamed)
            val zero = ByteArray(128 * 1024)
            repeat((trailing / zero.size).toInt()) { expected.update(zero) }
            val actual = MessageDigest.getInstance("SHA-256")
            Files.newByteChannel(file).use { channel ->
                val document = PsdDocument.read(channel)
                val edit = document.layers.map { it.copy(name = "Renamed") }
                assertFalse(document.editable)
                assertTrue(document.canRenameLayers)
                document.write(edit, DigestOutputStream(OutputStream.nullOutputStream(), actual))
                assertTrue(channel.isOpen)
            }
            assertArrayEquals(expected.digest(), actual.digest())
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `a channel backed document saves a layered edit without touching its source`() {
        val source = psd(layers = listOf(Layer("Background", RED), Layer("Top", BLUE)))
        val file = Files.createTempFile("luna-psd-", ".psd")
        try {
            Files.write(file, source)
            val output = ByteArrayOutputStream()
            Files.newByteChannel(file).use { channel ->
                val document = PsdDocument.read(channel)
                assertTrue(document.editable)
                val edited = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
                document.write(edited, output)
                assertTrue(channel.isOpen)
            }
            val reopened = PsdDocument.read(output.toByteArray())
            assertFalse(reopened.layers.first().visible)
            assertArrayEquals(intArrayOf(RED), reopened.renderRegion(1, 0, 1, 1)!!.argb)
            assertArrayEquals(source, Files.readAllBytes(file))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `compressed composite rows decode to the same pixels as raw rows`() {
        val raw = byteArrayOf(-1, 0, 0, -1, 0, 0)
        val rle = data {
            repeat(3) { writeShort(3) }
            for (index in raw.indices step 2) {
                writeByte(1)
                write(raw, index, 2)
            }
        }
        val zip = ByteArrayOutputStream().also { output ->
            DeflaterOutputStream(output).use { it.write(byteArrayOf(-1, 1, 0, -1, 0, 0)) }
        }.toByteArray()
        val expected = intArrayOf(RED, 0xff00ff00.toInt())
        assertArrayEquals(expected, PsdDocument.read(psd(compression = 1, composite = rle)).render()!!.argb)
        assertArrayEquals(expected, PsdDocument.read(psd(compression = 3, composite = zip)).render()!!.argb)
    }

    @Test fun `preview falls back to simple layers when the saved composite is absent`() {
        val resources = resource(1057, data { writeInt(1); writeByte(0) })
        val document = PsdDocument.read(psd(layers = listOf(Layer("Layer", BLUE)), resources = resources, composite = byteArrayOf()))
        assertArrayEquals(intArrayOf(BLUE, BLUE), document.render()!!.argb)
    }

    @Test fun `reads a thumbnail independently of layer data`() {
        val jpeg = byteArrayOf(-1, -40, 12, -1, -39)
        val payload = data {
            writeInt(1); writeInt(1); writeInt(1); writeInt(4)
            writeInt(4); writeInt(jpeg.size); writeShort(24); writeShort(1)
            write(jpeg)
        }
        val bytes = psd(resources = resource(1036, payload))
        assertArrayEquals(jpeg, PsdDocument.read(bytes).thumbnailJpeg)
        assertArrayEquals(jpeg, PsdDocument.thumbnailJpeg(bytes.inputStream()))
    }

    @Test fun `unbounded lengths and bad PackBits rows are refused`() {
        val bytes = psd().also { it[26] = -1 }
        assertTrue(runCatching { PsdDocument.read(bytes) }.exceptionOrNull() is IOException)
        val bad = psd(compression = 1, composite = byteArrayOf(0, 2, 0, 2, 0, 2, -4, 0, -1, 0, -1, 0))
        assertTrue(runCatching { PsdDocument.read(bad).render() }.exceptionOrNull() is IOException)
    }

    @Test fun `decode propagates cancellation`() {
        val document = PsdDocument.read(psd())
        val cancelled = runCatching { document.render { throw CancellationException() } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }

    private data class Layer(
        val name: String,
        val color: Int?,
        val blend: String = "norm",
        val divider: Int = 0,
        val nestedDivider: Int? = null,
        val visible: Boolean = true,
        val mask: ByteArray = byteArrayOf(),
        val extra: ByteArray = byteArrayOf(),
    )

    private fun psd(
        layers: List<Layer> = emptyList(),
        resources: ByteArray = byteArrayOf(),
        compression: Int = 0,
        composite: ByteArray = byteArrayOf(-1, -1, 0, 0, 0, 0),
        global: ByteArray = data { writeInt(0) },
        following: ByteArray = byteArrayOf(),
        version: Int = 1,
        depth: Int = 8,
    ): ByteArray {
        val info = data {
            writeShort(layers.size)
            for (layer in layers) {
                writeInt(0); writeInt(0); writeInt(if (layer.color == null) 0 else 1)
                writeInt(if (layer.color == null) 0 else 2)
                val channelIds = if (layer.mask.isNotEmpty()) listOf(0, 1, 2, -2) else listOf(0, 1, 2)
                writeShort(if (layer.color == null) 0 else channelIds.size)
                if (layer.color != null) for (channel in channelIds) {
                    writeShort(channel)
                    if (version == 2) writeInt(0)
                    writeInt(2 + depth / 4)
                }
                writeBytes("8BIM"); writeBytes(layer.blend)
                writeByte(255); writeByte(0); writeByte(if (layer.visible) 8 else 10); writeByte(0)
                section(data {
                    section(layer.mask); writeInt(0)
                    writeByte(layer.name.length); writeBytes(layer.name)
                    repeat((4 - (layer.name.length + 1) % 4) % 4) { writeByte(0) }
                    layer.nestedDivider?.let {
                        writeBytes("8BIM"); writeBytes("lsdk"); writeInt(4); writeInt(it)
                    }
                    if (layer.divider != 0) {
                        writeBytes("8BIM"); writeBytes("lsct"); writeInt(4); writeInt(layer.divider)
                    }
                    write(layer.extra)
                })
            }
            for (layer in layers) {
                val color = layer.color ?: continue
                for (shift in listOf(16, 8, 0)) {
                    writeShort(0); repeat(depth / 4) { writeByte(color ushr shift) }
                }
                if (layer.mask.isNotEmpty()) { writeShort(0); repeat(depth / 4) { writeByte(255) } }
            }
        }
        return data {
            writeBytes("8BPS"); writeShort(version); write(ByteArray(6))
            writeShort(3); writeInt(1); writeInt(2); writeShort(depth); writeShort(3)
            writeInt(0)
            section(resources)
            if (version == 2) writeInt(0)
            section(if (layers.isEmpty()) byteArrayOf() else data {
                if (version == 2) writeInt(0)
                if (depth == 8) {
                    section(if (info.size % 2 == 0) info else info + byteArrayOf(0))
                    write(global)
                } else {
                    writeInt(0)
                    write(global)
                    writeBytes(if (version == 2) "8B64" else "8BIM")
                    writeBytes(if (depth == 16) "Lr16" else "Lr32")
                    if (version == 2) writeInt(0)
                    section(info)
                    repeat((-info.size) and 3) { writeByte(0) }
                }
                write(following)
            })
            writeShort(compression); write(composite)
        }
    }

    private fun property(key: String, payload: ByteArray): ByteArray = data {
        writeBytes("8BIM"); writeBytes(key); section(payload)
        if (payload.size % 2 != 0) writeByte(0)
    }

    private fun savedName(name: String): ByteArray = property("luni", data {
        writeInt(name.length); writeChars(name)
        if (name.length % 2 != 0) writeShort(0)
    })

    private fun resource(id: Int, payload: ByteArray): ByteArray = data {
        writeBytes("8BIM"); writeShort(id); writeShort(0); section(payload)
        if (payload.size % 2 != 0) writeByte(0)
    }

    private fun data(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(block) }.toByteArray()

    private fun DataOutputStream.section(bytes: ByteArray) {
        writeInt(bytes.size)
        write(bytes)
    }

    private companion object {
        val RED = 0xffff0000.toInt()
        val BLUE = 0xff0000ff.toInt()
        val GREEN = 0xff00ff00.toInt()
    }
}
