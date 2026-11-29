package com.lunaexplorer.app.storage

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ShareIntentTest {
    private fun stream(name: String, mime: String) = ShareStream(
        Entry(NodeRef("test", name), name, false, mimeType = mime), Uri.parse("content://files/$name"))

    private fun send(chooser: Intent) =
        requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))

    @Test fun `the chooser grants read access to every file and reports their common type`() {
        val files = listOf(stream("one.jpg", "image/jpeg"), stream("two.png", "image/png"))
        val chooser = fileShareChooser(files)
        val intent = send(chooser)
        val uris = files.map { it.uri }
        assertEquals("image/*", intent.type)
        assertEquals(uris, IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        for (carrier in listOf(chooser, intent)) {
            assertTrue(carrier.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, carrier.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val clip = requireNotNull(carrier.clipData)
            assertEquals(uris, (0 until clip.itemCount).map { clip.getItemAt(it).uri })
        }
        assertEquals("*/*", send(fileShareChooser(files + stream("three.txt", "text/plain"))).type)
        assertEquals("image/jpeg", send(fileShareChooser(listOf(files.first(), stream("four.jpg", "image/jpeg")))).type)
    }

    @Test fun `sharing one file sends a single stream`() {
        val file = stream("one.pdf", "application/pdf")
        val intent = send(fileShareChooser(listOf(file)))
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals(file.uri, IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
    }
}
