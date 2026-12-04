package com.lunaexplorer.app.storage

import android.app.Application
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.mp3.Mp3Extractor
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.model.VirtualRuleField
import com.lunaexplorer.app.model.VirtualRuleOperator
import com.lunaexplorer.app.playback.PlaybackSource
import com.lunaexplorer.core.ProviderRegistry
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMetadataRetriever

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Mp3RecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()
    private val provider by lazy {
        LocalStorageProvider(listOf(LocalRoot("music", "Music", temporary.root)), probe = PathProbe.OF_FILESYSTEM)
    }
    private val registry by lazy { ProviderRegistry(listOf(provider)) }

    @Test fun `playback finds intact frames beyond the MP3 sync limit and can seek to them`() = runBlocking {
        val file = temporary.newFile("曲.mp3").apply { writeBytes(damagedTrack()) }
        val ref = requireNotNull(provider.referenceTo(file.absolutePath))
        val source = PlaybackSource.create(context, registry, provider.stat(ref))
        val reader = source.dataSources.createDataSource()
        try {
            val length = reader.open(DataSpec(source.uri))
            assertTrue(Mp3Extractor().sniff(DefaultExtractorInput(reader, 0, length)))
            assertEquals((id3Tag.size + FRAME_SIZE * FRAME_COUNT).toLong(), length)
        } finally { reader.close() }

        val reopened = source.dataSources.createDataSource()
        try {
            val start = id3Tag.size + FRAME_SIZE * 2L
            reopened.open(DataSpec.Builder().setUri(source.uri).setPosition(start).build())
            val input = DefaultExtractorInput(reopened, start, (id3Tag.size + FRAME_SIZE * FRAME_COUNT).toLong())
            val header = ByteArray(4)
            input.readFully(header, 0, header.size)
            assertArrayEquals(frameHeader, header)
        } finally { reopened.close() }
        assertArrayEquals(damagedTrack(), file.readBytes())
    }

    @Test
    @Config(shadows = [Mp3MetadataRetriever::class])
    fun `virtual folder indexes duration through the recovered MP3 source`() = runBlocking {
        val file = temporary.newFile("曲.mp3").apply { writeBytes(damagedTrack()) }
        val ref = requireNotNull(provider.referenceTo(file.absolutePath))
        val source = VirtualFolderSource(provider.root("music"), "Music")
        val index = VirtualFolderIndex(context, registry)
        index.scan(source)
        assertEquals(emptyList<VirtualIndexFailure>(), index.failures(source.ref))
        val folder = VirtualFolder(title = "Audio", roots = listOf(source.ref), rule = VirtualFolderRule.Group(
            rules = listOf(VirtualFolderRule.Predicate(VirtualRuleField.DURATION, VirtualRuleOperator.AT_LEAST, "1")),
        ))
        assertEquals(listOf(ref), index.query(listOf(source), folder).matches.map { it.entry.ref })
    }
}

@Implements(MediaMetadataRetriever::class)
class Mp3MetadataRetriever : ShadowMediaMetadataRetriever() {
    @Implementation
    override fun setDataSource(source: MediaDataSource) {
        val prefix = ByteArray(id3Tag.size + frameHeader.size)
        var read = 0
        while (read < prefix.size) {
            val count = source.readAt(read.toLong(), prefix, read, prefix.size - read)
            check(count > 0)
            read += count
        }
        if (!prefix.contentEquals(id3Tag + frameHeader)) throw IllegalArgumentException("No MP3 frame after the tag")
    }

    @Implementation
    override fun extractMetadata(keyCode: Int): String? = if (keyCode == MediaMetadataRetriever.METADATA_KEY_DURATION) "1152" else null
}

private const val FRAME_SIZE = 960
private const val FRAME_COUNT = 48
private val frameHeader = ByteBuffer.allocate(4).putInt(0xfffbe444.toInt()).array()
private val id3Tag = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, 15) +
    "TIT2".encodeToByteArray() + byteArrayOf(0, 0, 0, 5, 0, 0, 0) + "Test".encodeToByteArray()

private fun damagedTrack(): ByteArray {
    val gap = ByteArray(827 * 1024).apply { frameHeader.copyInto(this, size - 17) }
    val frames = ByteArray(FRAME_SIZE * FRAME_COUNT)
    repeat(FRAME_COUNT) { frameHeader.copyInto(frames, it * FRAME_SIZE) }
    return id3Tag + gap + frames
}
