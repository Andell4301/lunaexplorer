package com.lunaexplorer.app.storage

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import com.lunaexplorer.core.StorageCall
import com.lunaexplorer.core.StorageErrno
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Resetter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [OverwriteOs::class])
class LocalOverwriteDeletionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `overwrite closes the descriptor while the source still has its name`() = runTest {
        val file = sample()
        OverwriteOs.afterClose = {
            if (!it.exists()) throw ErrnoException("close", OsConstants.EIO)
            assertArrayEquals(ByteArray(4), it.readBytes())
        }
        val (provider, ref) = providerFor(file)
        provider.overwriteAndDelete(provider.stat(ref), null)
        assertFalse(file.exists())
    }

    @Test fun `a close failure leaves the overwritten source in place`() = runTest {
        val file = sample()
        OverwriteOs.afterClose = { throw ErrnoException("close", OsConstants.EIO) }
        val (provider, ref) = providerFor(file)
        try {
            provider.overwriteAndDelete(provider.stat(ref), null)
            fail("Expected a close error")
        } catch (error: StorageException) {
            assertEquals(StorageError.IO, error.reason)
            assertEquals(StorageErrno(StorageCall.CLOSE, OsConstants.EIO), error.errno)
        }
        assertArrayEquals(ByteArray(4), file.readBytes())
    }

    @Test fun `an in-place edit during close is kept`() = runTest {
        val file = sample()
        OverwriteOs.afterClose = {
            it.writeText("edit")
            Files.setLastModifiedTime(it.toPath(), FileTime.fromMillis(it.lastModified() + 2_000))
        }
        val (provider, ref) = providerFor(file)
        try {
            provider.overwriteAndDelete(provider.stat(ref), null)
            fail("Expected an overwrite conflict")
        } catch (error: StorageException) {
            assertEquals(StorageError.CONFLICT, error.reason)
        }
        assertEquals("edit", file.readText())
    }

    @Test fun `a close failure does not replace cancellation`() = runTest {
        val file = sample()
        var closed = false
        OverwriteOs.afterClose = {
            closed = true
            throw ErrnoException("close", OsConstants.EIO)
        }
        val (provider, ref) = providerFor(file)
        try {
            provider.overwriteAndDelete(provider.stat(ref), null) { false }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(closed)
        }
        assertEquals("data", file.readText())
    }

    private fun sample() = temporary.newFile().apply { writeText("data") }

    private fun providerFor(file: File) =
        LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root))).let { provider ->
            provider to requireNotNull(provider.referenceTo(file.path))
        }
}

@Implements(Os::class)
class OverwriteOs {
    companion object {
        private val files = mutableMapOf<FileDescriptor, Pair<File, RandomAccessFile>>()
        var afterClose: (File) -> Unit = {}

        @JvmStatic @Resetter fun reset() {
            files.values.forEach { it.second.close() }
            files.clear()
            afterClose = {}
        }

        @JvmStatic @Implementation fun lstat(path: String): StructStat {
            val attrs = Files.readAttributes(File(path).toPath(), "unix:*", LinkOption.NOFOLLOW_LINKS)
            fun time(name: String) = (attrs.getValue(name) as FileTime).toInstant().let {
                StructTimespec(it.epochSecond, it.nano.toLong())
            }
            return StructStat(attrs.getValue("dev") as Long, attrs.getValue("ino") as Long, attrs.getValue("mode") as Int,
                (attrs.getValue("nlink") as Int).toLong(), 0, 0, 0, attrs.getValue("size") as Long,
                time("lastAccessTime"), time("lastModifiedTime"), time("ctime"), 0, 0)
        }

        @JvmStatic @Implementation fun fstat(fd: FileDescriptor): StructStat = lstat(files.getValue(fd).first.path)

        @JvmStatic @Implementation fun open(path: String, flags: Int, mode: Int): FileDescriptor {
            val file = File(path)
            val handle = RandomAccessFile(file, "rw")
            files[handle.fd] = file to handle
            return handle.fd
        }

        @JvmStatic @Implementation fun pwrite(fd: FileDescriptor, bytes: ByteArray, start: Int, count: Int, offset: Long): Int {
            val handle = files.getValue(fd).second
            handle.seek(offset)
            handle.write(bytes, start, count)
            return count
        }

        @JvmStatic @Implementation fun fsync(fd: FileDescriptor) { files.getValue(fd).second.fd.sync() }

        @JvmStatic @Implementation fun close(fd: FileDescriptor) {
            val (file, handle) = checkNotNull(files.remove(fd))
            handle.close()
            afterClose(file)
        }

        @JvmStatic @Implementation fun remove(path: String) { Files.delete(File(path).toPath()) }
    }
}
