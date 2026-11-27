package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.VaultPasswordTransfer
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class VaultCredentialPreviewTest {
    private val path = "/vaults/private"
    private val first = VaultPasswordTransfer("gocryptfs",
        MessageDigest.getInstance("SHA-256").digest(path.encodeToByteArray()).toHexString(),
        "21".repeat(32), "a password with spaces")
    private val second = first.copy(folderId = "32".repeat(32), password = "a different secret")
    private val chosen = setOf(VAULT_PASSWORDS)

    @Test fun `credential preview identifies vaults without displaying passwords and applies only selected records`() {
        val source = TransferSource(vaultPasswords = listOf(first, second))
        val document = TransferCodec.export(source, chosen, "test", 0)
        val here = TransferSource(bookmarks = listOf(Bookmark("Private photos", Destination.Vault(path))))
        val preview = SettingsPreviewer.of(document, here)
        val row = preview.rows.single()
        val item = row.items.single { it.label == "Private photos" }
        assertTrue(row.current.isEmpty() && row.offered.isEmpty())
        assertTrue(row.items.all { it.probe.isEmpty() })
        assertTrue(row.items.none { first.password in it.toString() || second.password in it.toString() })
        assertTrue(row.items.any { it.label.contains(second.folderId.take(12)) })
        val result = SettingsPreviewer.apply(preview, here, chosen, mapOf(VAULT_PASSWORDS to setOf(item.key)))
        assertTrue(result.refused.isEmpty())
        assertEquals(listOf(first), result.source.vaultPasswords)
    }

    @Test fun `malformed or ambiguous credentials are refused without including input in the preview`() {
        val source = TransferSource(vaultPasswords = listOf(first))
        val document = TransferCodec.export(source, chosen, "test", 0)
        val record = (document.values.getValue(VAULT_PASSWORDS) as JsonArray).single() as JsonObject
        val bad = listOf(
            JsonPrimitive(first.password),
            JsonArray(listOf(record, record)),
            JsonArray(listOf(JsonObject(record + ("format" to JsonPrimitive(first.password))))),
            JsonArray(listOf(JsonObject(record + ("password" to JsonPrimitive(1234))))),
        )
        for (value in bad) {
            val preview = SettingsPreviewer.of(document.copy(values = mapOf(VAULT_PASSWORDS to value)), source)
            val row = preview.rows.single()
            assertEquals(TransferVerdict.UNREADABLE, row.verdict)
            assertTrue(row.items.isEmpty() && row.offered.isEmpty() && row.current.isEmpty())
            assertFalse(row.refusal.contains(first.password))
            assertFalse(preview.suggested.contains(VAULT_PASSWORDS))
            val result = SettingsPreviewer.apply(preview, source, chosen)
            assertEquals(listOf(first), result.source.vaultPasswords)
            assertTrue(result.applied.isEmpty())
        }
    }

    @Test fun `existing vault preference backups open under Vaults`() {
        val document = requireNotNull(TransferCodec.decode(
            """{"luna":1,"values":{"files.vaultThumbnailsMaxMb":7,"files.vaultLockTimeoutMinutes":2}}"""))
        val here = TransferSource()
        val preview = SettingsPreviewer.of(document, here)
        assertTrue(preview.unknown.isEmpty())
        assertEquals(setOf("Vaults"), preview.rows.map { it.page }.toSet())
        val preferences = SettingsPreviewer.apply(preview, here, preview.suggested).source.preferences
        assertEquals(7, preferences.vaultThumbnailsMaxMb)
        assertEquals(2, preferences.vaultLockTimeoutMinutes)
    }
}
