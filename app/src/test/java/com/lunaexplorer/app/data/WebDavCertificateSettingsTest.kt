package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class WebDavCertificateSettingsTest {
    private val unit = "network.webDavCertificates"
    private val first = "https://dav.example"
    private val second = "https://[::1]:8443"
    private val leaf = WebDavTlsIdentity().certificate
    private val saved = Base64.getEncoder().encodeToString(leaf.encoded)

    @Test fun `the selected server approval survives settings transfer and session restore`() {
        val source = TransferSource(webDavCertificates = mapOf(first to saved, second to saved))
        val exported = TransferCodec.export(source, setOf(unit), "test", 0)
        val preview = SettingsPreviewer.of(exported, TransferSource())
        assertFalse(unit in preview.suggested)
        assertEquals(setOf(first, second), preview.rows.single().items.mapTo(mutableSetOf()) { it.label })
        val restored = SettingsPreviewer.apply(preview, TransferSource(), setOf(unit), mapOf(unit to setOf(second)))
        assertEquals(mapOf(second to saved), restored.source.webDavCertificates)
        val state = SessionCodec.decode(SessionCodec.encode(BrowserState(webDavCertificates = restored.source.webDavCertificates)))
        val approval = WebDavCertificate.fromSaved(second, state.webDavCertificates.getValue(second))!!
        assertTrue(approval.matches(leaf))
        assertTrue(SessionCodec.decode("{}").webDavCertificates.isEmpty())
    }

    @Test fun `importing a different approval for an existing server preserves the held certificate`() {
        val held = TransferSource(webDavCertificates = mapOf(first to saved))
        val changed = Base64.getEncoder().encodeToString(WebDavTlsIdentity().certificate.encoded)
        val exported = TransferCodec.export(TransferSource(webDavCertificates = mapOf(first to changed)), setOf(unit), "test", 0)
        val preview = SettingsPreviewer.of(exported, held)
        val result = SettingsPreviewer.apply(preview, held, setOf(unit))
        assertTrue(result.refused.isNotEmpty())
        assertEquals(held.webDavCertificates, result.source.webDavCertificates)
    }

    @Test fun `invalid origins and malformed or concatenated certificates cannot grant trust`() {
        val extra = Base64.getEncoder().encodeToString(leaf.encoded + leaf.encoded)
        val cases = mapOf("http://dav.example" to saved, "https://user@dav.example" to saved,
            "https://dav.example/folder" to saved, "https://dav.example?x=1" to saved,
            "https://dav.example#name" to saved, "https://other.example" to extra, first to "invalid!")
        for ((origin, der) in cases) {
            val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(unit to JsonObject(mapOf(origin to JsonPrimitive(der)))))
            val preview = SettingsPreviewer.of(document, TransferSource())
            assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
            assertNull(WebDavCertificate.fromSaved(origin, der))
        }
        assertEquals(mapOf(second to saved), SessionCodec.decode(SessionCodec.encode(
            BrowserState(webDavCertificates = cases + (second to saved)))).webDavCertificates)
    }

    @Test fun `a conflicting backup certificate leaves unrelated servers available for import`() {
        val held = TransferSource(webDavCertificates = mapOf(first to saved))
        val different = Base64.getEncoder().encodeToString(WebDavTlsIdentity().certificate.encoded)
        val source = TransferSource(webDavCertificates = mapOf(first to different, second to different))
        val preview = SettingsPreviewer.of(TransferCodec.export(source, setOf(unit), "test", 0), held)
        val row = preview.rows.single()
        assertTrue(row.usable)
        assertTrue(row.hasWarning)
        val available = row.items.filter { it.refusal.isEmpty() }.map { it.key }.toSet()
        assertEquals(setOf(second), available)
        val imported = SettingsPreviewer.apply(preview, held, setOf(unit), mapOf(unit to available))
        assertTrue(imported.refused.isEmpty())
        assertEquals(mapOf(first to saved, second to different), imported.source.webDavCertificates)
    }
}
