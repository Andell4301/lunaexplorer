package com.lunaexplorer.app.storage

import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VaultSubtitleInputsTest {
    @Test fun `an already opened reader cannot read after the source vault locks`() = runBlocking {
        var unlocked = true
        val sources = VaultSubtitleInputs { unlocked }
        var queued: NodeRef? = null
        sources.withQueuedSubtitle("vault-a", "Caption", pending = { setOfNotNull(queued) }, enqueue = { queued = it })
        val ref = requireNotNull(queued)
        sources.openRead(ref).use { input ->
            assertEquals('C'.code, input.read())
            unlocked = false
            assertEquals(StorageError.DISCONNECTED, assertThrows(StorageException::class.java) { input.read() }.reason)
            sources.revoke("vault-a")
            unlocked = true
            assertEquals(StorageError.NOT_FOUND, assertThrows(StorageException::class.java) { input.read() }.reason)
        }
    }

    @Test fun `queue cleanup preserves waiting text and removes finished inputs`() = runBlocking {
        val sources = VaultSubtitleInputs { true }
        val pending = mutableSetOf<NodeRef>()
        val text = "00:00:01.000\nCrème brûlée 字幕\n"
        sources.withQueuedSubtitle("vault-a", text, { pending.toSet() }) { pending += it }
        val ref = pending.single()
        sources.discardFinished { pending.toSet() }
        assertArrayEquals(text.encodeToByteArray(), sources.openRead(ref).use { it.readBytes() })

        pending.clear()
        sources.discardFinished { pending.toSet() }
        assertEquals(StorageError.NOT_FOUND, assertThrows(StorageException::class.java) {
            runBlocking { sources.openRead(ref) }
        }.reason)
    }
}
