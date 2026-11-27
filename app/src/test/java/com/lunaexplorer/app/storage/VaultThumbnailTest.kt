package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.net.Uri
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageProvider
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultThumbnailTest {
    @Test fun `vault previews honor current size and bypass the system provider and shared cache`() = runBlocking {
        val memory = MemoryStorageProvider("vault-test")
        val ref = memory.file(memory.root, "private.png", "")
        val bitmap = Bitmap.createBitmap(6, 5, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        memory.openWrite(ref).use { it.write(bytes) }
        var systemCalls = 0
        var reads = 0
        var reportedSize: Long? = null
        val provider = object : StorageProvider by memory, ContentAddressable {
            override fun contentUri(ref: NodeRef): Uri? {
                systemCalls++
                return null
            }
            override suspend fun stat(ref: NodeRef): Entry = memory.stat(ref).let { it.copy(mimeType = "image/png", size = reportedSize ?: it.size) }
            override suspend fun openChannel(ref: NodeRef) = SeekableInMemoryByteChannel(bytes).also { reads++ }
        }
        val loader = ThumbnailLoader(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider)))
        val picture = provider.stat(ref)
        val size = bytes.size.toLong()
        assertNull(loader.load(picture, 32))
        assertNull(loader.load(picture.copy(size = null), 32, vaultLimit = size))
        assertNull(loader.load(picture.copy(size = 1), 32, vaultLimit = size - 1))
        assertNull(loader.load(picture.copy(mimeType = "application/pdf"), 32, vaultLimit = size))
        assertEquals(0, reads)
        assertNotNull(loader.load(picture, 32, vaultLimit = size))
        assertTrue(reads > 0)
        assertEquals(0, systemCalls)
        assertNull(loader.cached(picture, 32))
        reportedSize = 1
        assertNull(loader.load(picture.copy(size = 1), 32, vaultLimit = size - 1))
    }
}
