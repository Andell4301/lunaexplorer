package com.lunaexplorer.app.storage

import android.content.Context
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OverwriteDeletionInstrumentedTest {
    @Test fun overwriteRefusesSharedInodesAndOverwritesBeforeUnlink() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = File(context.cacheDir, UUID.randomUUID().toString())
        check(folder.mkdir())
        try {
            val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", folder)))
            val file = folder.resolve("sample")
            val bytes = ByteArray(300_000) { 77 }
            file.writeBytes(bytes)
            val link = folder.resolve("alias")
            Os.link(file.path, link.path)
            val ref = requireNotNull(provider.referenceTo(file.path))
            try {
                provider.overwriteAndDelete(provider.stat(ref), null)
                fail("An overwrite would also destroy the hard link's content")
            } catch (failure: StorageException) {
                assertEquals(StorageError.UNSUPPORTED, failure.reason)
            }
            assertArrayEquals(bytes, link.readBytes())
            check(link.delete())
            file.inputStream().use { reader ->
                provider.overwriteAndDelete(provider.stat(ref), null)
                assertFalse(file.exists())
                assertArrayEquals(ByteArray(bytes.size), reader.readBytes())
            }
        } finally {
            folder.deleteRecursively()
        }
        Unit
    }
}
