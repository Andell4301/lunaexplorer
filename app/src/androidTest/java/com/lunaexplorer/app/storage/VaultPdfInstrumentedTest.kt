package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.lunaexplorer.app.storage.gocryptfs.GocryptfsStorageProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class VaultPdfInstrumentedTest {
    @Test fun vaultPdfOpensFromAnAnonymousMemoryFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backing = File(context.cacheDir, UUID.randomUUID().toString())
        check(backing.mkdir())
        val provider = GocryptfsStorageProvider()
        try {
            val root = provider.unlock(backing, "test".toByteArray(), create = true)
            val pdf = provider.create(root, "document.pdf", false)
            val document = PdfDocument()
            try {
                document.finishPage(document.startPage(PdfDocument.PageInfo.Builder(240, 320, 1).create()))
                provider.openWrite(pdf.ref).use(document::writeTo)
            } finally {
                document.close()
            }
            ViewerFiles.vaultPdf(provider, provider.stat(pdf.ref)).use { descriptor ->
                assertTrue(Os.readlink("/proc/self/fd/${descriptor.fd}").contains("memfd:"))
                PdfRenderer(descriptor).use { renderer ->
                    assertEquals(1, renderer.pageCount)
                    renderer.openPage(0).use { page -> assertEquals(240, page.width) }
                }
            }
        } finally {
            provider.lockAll()
            backing.deleteRecursively()
        }
    }
}
