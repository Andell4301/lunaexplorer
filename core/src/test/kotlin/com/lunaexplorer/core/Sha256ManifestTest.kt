package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Sha256ManifestTest {
    private val storage = MemoryStorageProvider("files")
    private val manifests = Sha256Manifest(ProviderRegistry(listOf(storage)))

    @Test fun `exported manifests preserve names and reveal later changes and deletions`() = runTest {
        val base = storage.folder(storage.root, "project")
        val sub = storage.folder(base, "notes")
        val changed = storage.file(sub, " report\\2026\n.txt ", "abc")
        val deleted = storage.file(base, "lost", "")
        storage.file(base, "  kept", "abc")
        val output = ByteArrayOutputStream()

        manifests.write(base, null, output)
        val text = output.toString(Charsets.UTF_8)
        assertTrue(text.lineSequence().contains("\\$ABC  notes/ report\\\\2026\\n.txt "))
        assertTrue(text.lineSequence().contains("$EMPTY  lost"))
        assertTrue(text.lineSequence().contains("$ABC    kept"))
        val manifest = storage.file(base, "checksums.sha256", text)
        storage.setText(changed, "abd")
        storage.delete(deleted)

        assertEquals(mapOf("notes/ report\\2026\n.txt " to ChecksumStatus.CHANGED,
            "lost" to ChecksumStatus.MISSING, "  kept" to ChecksumStatus.MATCH),
            manifests.verify(manifest, base).associate { it.path to it.status })
    }

    @Test fun `verification confines paths to the chosen folder and distinguishes unreadable files`() = runTest {
        val base = storage.folder(storage.root, "backup")
        storage.file(storage.root, "secret", "abc")
        val locked = storage.file(base, "locked", "abc")
        storage.deniedCapabilities[locked] = setOf(Capability.READ)
        storage.file(base, "valid", "abc")
        val manifest = storage.file(storage.root, "imported.sha256", listOf(
            "$ABC  ../secret", "$ABC  /secret", "$ABC  a/../secret", "bad line",
            "$ABC  locked", "${ABC.uppercase()} *./valid", "$ABC  missing", "",
        ).joinToString("\r\n"))

        assertEquals(listOf(ChecksumStatus.INVALID, ChecksumStatus.INVALID, ChecksumStatus.INVALID, ChecksumStatus.INVALID,
            ChecksumStatus.UNREADABLE, ChecksumStatus.MATCH, ChecksumStatus.MISSING),
            manifests.verify(manifest, base).map { it.status })
    }

    @Test fun `a selection only includes selected siblings and descendants`() = runTest {
        val sub = storage.folder(storage.root, "sub")
        val selected = storage.file(storage.root, "selected", "")
        val nested = storage.file(sub, "nested", "abc")
        storage.file(storage.root, "ignored", "")
        val output = ByteArrayOutputStream()

        manifests.write(storage.root, listOf(storage.stat(selected), storage.stat(sub)), output)
        assertEquals("$EMPTY  selected\n$ABC  sub/nested\n", output.toString(Charsets.UTF_8))
        try {
            manifests.write(storage.root, listOf(storage.stat(nested)), ByteArrayOutputStream())
            fail("An entry from another folder was accepted")
        } catch (failure: IllegalArgumentException) {
            assertEquals("Select items from one folder", failure.message)
        }
    }

    @Test fun `a refreshed manifest leaves out only its own previous output`() = runTest {
        storage.caseInsensitive = true
        val nested = storage.folder(storage.root, "nested")
        val folder = storage.folder(nested, "checksums.sha256")
        storage.file(storage.root, "Checksums.sha256", "old manifest")
        storage.file(storage.root, "older.sha256", "abc")
        storage.file(folder, "note.txt", "")
        val output = ByteArrayOutputStream()

        manifests.write(storage.root, null, output, storage.root to "checksums.sha256")

        assertEquals(setOf("$ABC  older.sha256", "$EMPTY  nested/checksums.sha256/note.txt"),
            output.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toSet())
        output.reset()
        manifests.write(storage.root, null, output, nested to "checksums.sha256")

        assertTrue(output.toString(Charsets.UTF_8).lineSequence().contains("$EMPTY  nested/checksums.sha256/note.txt"))
        assertTrue(output.toString(Charsets.UTF_8).lineSequence().any { it.endsWith("  Checksums.sha256") })
    }

    @Test fun `a selected file is checked against the expected entry even after renaming`() = runTest {
        val manifest = storage.file(storage.root, "checksums.sha256", "$EMPTY  other.txt\n$ABC  original.txt\n")
        val copies = MemoryStorageProvider("copies")
        val file = copies.file(copies.root, "renamed.txt", "abc")
        val verifier = Sha256Manifest(ProviderRegistry(listOf(storage, copies)))
        val expected = verifier.fileChecksums(manifest).single { it.path == "original.txt" }

        assertEquals(ChecksumResult("original.txt", ChecksumStatus.MATCH), verifier.verifyFile(file, expected))
        copies.setText(file, "abd")
        assertEquals(ChecksumStatus.CHANGED, verifier.verifyFile(file, expected).status)
    }

    private companion object {
        const val ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}
