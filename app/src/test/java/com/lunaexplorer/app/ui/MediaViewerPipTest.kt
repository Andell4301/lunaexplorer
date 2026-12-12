package com.lunaexplorer.app.ui

import android.app.Activity
import android.app.PictureInPictureParams
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lunaexplorer.app.AppScreenLock
import com.lunaexplorer.app.AppScreenLockGrace
import com.lunaexplorer.app.AppScreenLockSettings
import com.lunaexplorer.app.AppUnlockActivity
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.VideoExitBehavior
import com.lunaexplorer.app.playback.BackgroundPlayback
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class MediaViewerPipTest {
    private val harness = BrowserViewModelHarness().startingWith { folder ->
        File(folder, "clip.mp4").writeBytes(ByteArray(64))
        File(folder, "song.mp3").writeBytes(ByteArray(64))
    }.withSession {
        it.copy(preferences = it.preferences.copy(thumbnails = false, introSeen = true,
            videoExitBehavior = VideoExitBehavior.PICTURE_IN_PICTURE))
    }
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    @Before fun awaitSession() {
        assertTrue("The saved session is restored", harness.awaitUntil(rounds = 2_000) { harness.state.ready })
    }

    private class FakePip(override val supported: Boolean = true, val acceptsBackground: Boolean = true) : PipHost {
        var backgroundRequests = 0
        var publishedBeforeLeaving = false
        override var active by mutableStateOf(false)
            private set
        var armed: PipRequest? = null
            private set
        override val phase: PipPhase get() = if (active) PipPhase.ACTIVE else PipPhase.NONE
        override fun arm(request: PipRequest?, onAction: (PipAction) -> Unit, onClosed: () -> Unit) {
            armed = request
        }
        override fun enter(): Boolean { active = true; return true }
        override fun moveToBackground(): Boolean {
            backgroundRequests++
            publishedBeforeLeaving = BackgroundPlayback.session != null
            return acceptsBackground
        }
    }

    private fun clip(): Entry = runBlocking {
        val ref: NodeRef = requireNotNull(harness.graph.local.referenceTo(File(harness.directory, "clip.mp4").path))
        harness.graph.local.stat(ref)
    }

    private fun song(): Entry = runBlocking {
        val ref: NodeRef = requireNotNull(harness.graph.local.referenceTo(File(harness.directory, "song.mp3").path))
        harness.graph.local.stat(ref)
    }

    private fun show(pip: PipHost, owner: LifecycleOwner? = null) {
        val entry = clip()
        assertTrue("The viewer only arms picture in picture for a video", entry.mimeType.startsWith("video/"))
        compose.setContent {
            CompositionLocalProvider(LocalPictureInPicture provides pip,
                LocalLifecycleOwner provides (owner ?: LocalLifecycleOwner.current)) {
                MaterialTheme { Surface { RichMediaViewer(entry, harness.viewModel) { } } }
            }
        }
        awaitPlayer(entry)
    }

    private fun awaitPlayer(entry: Entry) {
        val ready = if (entry.mimeType.startsWith("video/")) hasTestTag("playerSurface")
            else hasContentDescription("Audio track") and isEnabled()
        compose.waitUntil(10_000) {
            compose.onAllNodes(ready).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    @Test fun `video offers picture in picture and background actions`() {
        show(FakePip())
        compose.onNodeWithContentDescription("Picture in picture").assertExists()
        compose.onNodeWithContentDescription("Background play").assertExists()
    }

    @Test fun `locking keeps the video background session until permission is withdrawn`() {
        checkLockedSession(clip())
    }

    @Test fun `expanding before resume keeps playback through the unlock screen`() {
        expandLockedVideo(resumeFirst = false, timeoutSeconds = 0)
    }

    @Test fun `expanding after resume during the grace period keeps playback`() {
        expandLockedVideo(resumeFirst = true, timeoutSeconds = 60)
    }

    @Test fun `leaving the unlock screen after expanding PiP stops playback without a background session`() {
        expandLockedVideo(resumeFirst = true, timeoutSeconds = 0, leaveUnlock = true)
    }

    @Test fun `a video paused in PiP stays paused after unlocking`() {
        expandLockedVideo(resumeFirst = false, timeoutSeconds = 0, pauseInPip = true)
    }

    private fun expandLockedVideo(resumeFirst: Boolean, timeoutSeconds: Int, leaveUnlock: Boolean = false,
        pauseInPip: Boolean = false) {
        val entry = clip()
        val providers = harness.graph.providers
        val original = providers.provider(entry.ref)
        val read = CompletableDeferred<Unit>()
        // Hold the player in buffering so playback cannot end during the transition.
        providers.register(object : StorageProvider by original {
            override suspend fun openChannel(ref: NodeRef): SeekableByteChannel? {
                read.await()
                return original.openChannel(ref)
            }
        })
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val overview = VaultOverview(activity)
        val pip = object : ActivityPictureInPicture(activity) {
            var playing = false
            lateinit var action: (PipAction) -> Unit
            override val supported get() = true
            override fun setParams(params: PictureInPictureParams) = Unit
            override fun arm(request: PipRequest?, onAction: (PipAction) -> Unit, onClosed: () -> Unit) {
                playing = request?.playing == true
                action = onAction
                super.arm(request, onAction, onClosed)
            }
        }
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        val vm = harness.viewModel
        fun unlock() {
            val prompt = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(prompt.requestCode, Activity.RESULT_OK, null)
        }
        try {
            controller.start().resume()
            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = timeoutSeconds))
            unlock()
            vm.setPreferences(harness.state.preferences.copy(appScreenLock = true, pipWhileAppLocked = true,
                playbackWhileAppLocked = false))
            harness.idle()
            compose.setContent {
                CompositionLocalProvider(LocalPictureInPicture provides pip, LocalAppScreenLock provides lock,
                    LocalLifecycleOwner provides activity) {
                    MaterialTheme { Surface { RichMediaViewer(entry, vm) { } } }
                }
            }
            awaitPlayer(entry)
            compose.waitUntil(5_000) { pip.playing }
            activity.onPictureInPictureModeChanged(true, activity.resources.configuration)
            lock.topResumed(false)
            controller.pause()
            compose.waitForIdle()
            assertTrue("Playing in PiP", pip.playing)
            if (pauseInPip) {
                compose.runOnUiThread { pip.action(PipAction.TOGGLE) }
                compose.waitUntil(5_000) { !pip.playing }
            }
            if (resumeFirst) controller.resume()
            activity.onPictureInPictureModeChanged(false, activity.resources.configuration)
            compose.waitForIdle()
            assertFalse(lock.canAccess)
            assertEquals("Expanding the video", !pauseInPip, pip.playing)
            if (!resumeFirst) controller.resume()
            lock.topResumed(true)
            if (timeoutSeconds == 0) {
                assertFalse(lock.canAccess)
                controller.pause()
                val prompt = Robolectric.buildActivity(AppUnlockActivity::class.java).create().start().resume()
                controller.stop()
                try {
                    if (!leaveUnlock) prompt.get().finish()
                    prompt.pause().stop()
                } finally {
                    prompt.destroy()
                }
                controller.restart().start()
                compose.waitForIdle()
                assertFalse(lock.canAccess)
                assertEquals("Returning from the unlock screen", !pauseInPip && !leaveUnlock, pip.playing)
                unlock()
                controller.resume()
            }
            compose.waitForIdle()
            assertTrue(lock.canAccess)
            assertEquals("Back at full size", !pauseInPip && !leaveUnlock, pip.playing)
            assertNull(BackgroundPlayback.session)
        } finally {
            read.complete(Unit)
            providers.register(original)
            overview.close()
            controller.close()
        }
    }

    @Test fun `locking keeps the audio background session until permission is withdrawn`() {
        checkLockedSession(song())
    }

    private fun checkLockedSession(entry: Entry) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        val pip = FakePip()
        val vm = harness.viewModel
        try {
            controller.start().resume()
            lock.configure(AppScreenLockSettings(enabled = true))
            val challenge = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(challenge.requestCode, Activity.RESULT_OK, null)
            vm.setPreferences(harness.state.preferences.copy(appScreenLock = true, playbackWhileAppLocked = true,
                pipWhileAppLocked = false, audioBackground = true, videoExitBehavior = VideoExitBehavior.BACKGROUND))
            harness.idle()
            compose.setContent {
                CompositionLocalProvider(LocalPictureInPicture provides pip, LocalAppScreenLock provides lock) {
                    MaterialTheme { Surface { RichMediaViewer(entry, vm) { } } }
                }
            }
            awaitPlayer(entry)
            val session = requireNotNull(BackgroundPlayback.session)
            compose.runOnUiThread { lock.leaving() }
            compose.waitForIdle()
            assertFalse(lock.canAccess)
            assertSame(session, BackgroundPlayback.session)
            vm.setPreferences(harness.state.preferences.copy(playbackWhileAppLocked = false))
            harness.idle()
            compose.waitForIdle()
            assertNull(BackgroundPlayback.session)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun `a device without picture in picture still shows both video actions`() {
        show(FakePip(supported = false))
        compose.onNodeWithContentDescription("Picture in picture").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Background play").assertIsEnabled()
    }

    @Test fun `app lock allows video actions independently and disarms disabled automatic picture in picture`() {
        val vm = harness.viewModel
        val pip = FakePip()
        vm.setPreferences(harness.state.preferences.copy(appScreenLock = true, playbackWhileAppLocked = false))
        harness.idle()
        show(pip)
        compose.onNodeWithContentDescription("Background play").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Picture in picture").assertIsEnabled()
        assertTrue(requireNotNull(pip.armed).autoEnter)

        vm.setPreferences(harness.state.preferences.copy(playbackWhileAppLocked = true, pipWhileAppLocked = false))
        harness.idle()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Picture in picture").assertIsNotEnabled()
        assertNull(pip.armed)
        compose.onNodeWithContentDescription("Background play").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertTrue(pip.publishedBeforeLeaving)
    }

    @Test fun `manual picture in picture remains available with automatic exit off`() {
        harness.viewModel.setPreferences(harness.state.preferences.copy(videoExitBehavior = VideoExitBehavior.OFF))
        harness.idle()
        val pip = FakePip()
        show(pip)
        assertFalse(requireNotNull(pip.armed).autoEnter)

        compose.onNodeWithContentDescription("Picture in picture").performClick()
        compose.waitForIdle()

        assertTrue(pip.active)
        compose.onNodeWithTag("playerSurface").assertIsDisplayed()
    }

    @Test fun `background action publishes before leaving and keeps the saved exit preference`() {
        harness.viewModel.setPreferences(harness.state.preferences.copy(videoExitBehavior = VideoExitBehavior.OFF))
        harness.idle()
        val pip = FakePip()
        show(pip)

        compose.onNodeWithContentDescription("Background play").performClick()
        compose.waitForIdle()

        assertEquals(1, pip.backgroundRequests)
        assertTrue(pip.publishedBeforeLeaving)
        assertFalse(requireNotNull(pip.armed).autoEnter)
        assertNotNull(BackgroundPlayback.session)
        assertEquals(VideoExitBehavior.OFF, harness.state.preferences.videoExitBehavior)
    }

    @Test fun `returning after an explicit background action restores the saved video policy`() {
        class Owner : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val owner = compose.runOnUiThread {
            Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        }
        val pip = FakePip()
        show(pip, owner)
        compose.onNodeWithContentDescription("Background play").performClick()
        compose.waitForIdle()
        assertNotNull(BackgroundPlayback.session)
        assertFalse(requireNotNull(pip.armed).autoEnter)

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()

        assertNull(BackgroundPlayback.session)
        assertTrue(requireNotNull(pip.armed).autoEnter)
    }

    @Test fun `background action works when picture in picture is unavailable`() {
        val pip = FakePip(supported = false)
        show(pip)
        compose.onNodeWithContentDescription("Background play").performClick()
        compose.waitForIdle()

        assertEquals(1, pip.backgroundRequests)
        assertTrue(pip.publishedBeforeLeaving)
        assertNotNull(BackgroundPlayback.session)
        assertNull(pip.armed)
    }

    @Test fun `a refused background action restores the automatic exit policy`() {
        val pip = FakePip(acceptsBackground = false)
        show(pip)

        compose.onNodeWithContentDescription("Background play").performClick()
        compose.waitForIdle()

        assertEquals(1, pip.backgroundRequests)
        assertTrue(requireNotNull(pip.armed).autoEnter)
        assertNull(BackgroundPlayback.session)
        compose.onNodeWithText("Unavailable").assertExists()
    }

    @Test fun `in picture in picture only the picture is drawn`() {
        val pip = FakePip()
        show(pip)
        assertNotNull("The viewer arms a video it is showing", pip.armed)

        // Entered without the button, which hides the chrome itself: only the PiP composition may do it here.
        compose.runOnUiThread { pip.enter() }
        compose.waitForIdle()

        listOf("Close", "Picture in picture", "More", "Back 10 seconds", "Forward 10 seconds",
            "Lock the picture", "Turn the picture").forEach { label ->
            compose.onAllNodesWithContentDescription(label).assertCountEquals(0)
        }
        compose.onNodeWithTag("playerSurface").assertIsDisplayed()
    }

    @Test fun `a paused file restored across a recreation stays paused`() {
        val entry = song()
        assertTrue("This one is audio, which has no surface to attach to", entry.mimeType.startsWith("audio/"))
        harness.viewModel.rememberPlayback(PlaybackResume(entry.ref, position = 4_000L, playing = false))

        compose.setContent {
            CompositionLocalProvider(LocalPictureInPicture provides FakePip()) {
                MaterialTheme { Surface { RichMediaViewer(entry, harness.viewModel) { } } }
            }
        }
        awaitPlayer(entry)

        compose.onNodeWithContentDescription("Play").assertExists()
        compose.onAllNodesWithContentDescription("Pause").assertCountEquals(0)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `the audio player displays embedded album art`() {
        File(harness.directory, "song.mp3").writeBytes(songWithArt())
        val entry = song()
        compose.setContent {
            MaterialTheme { Surface { RichMediaViewer(entry, harness.viewModel) {} } }
        }

        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription("Album art").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Album art").assertIsDisplayed()
    }

    private fun songWithArt(): ByteArray {
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val artwork = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        val picture = byteArrayOf(0) + "image/png".toByteArray() + byteArrayOf(0, 3, 0) + artwork.toByteArray()
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { track ->
            track.writeBytes("ID3")
            track.write(byteArrayOf(3, 0, 0))
            val tagSize = 10 + picture.size
            for (shift in 21 downTo 0 step 7) track.writeByte((tagSize shr shift) and 0x7f)
            track.writeBytes("APIC")
            track.writeInt(picture.size)
            track.writeShort(0)
            track.write(picture)
            val frame = ByteArray(417)
            ByteBuffer.wrap(frame).putInt(0xfffb9044.toInt())
            repeat(8) { track.write(frame) }
        }
        return output.toByteArray()
    }

    @Test fun `changing the default exit behavior controls automatic picture in picture`() {
        val pip = FakePip()
        show(pip)
        assertTrue(requireNotNull(pip.armed).autoEnter)

        harness.viewModel.setPreferences(harness.state.preferences.copy(videoExitBehavior = VideoExitBehavior.BACKGROUND))
        harness.idle()
        compose.waitForIdle()
        assertFalse(requireNotNull(pip.armed).autoEnter)
        assertNotNull(BackgroundPlayback.session)

        harness.viewModel.setPreferences(harness.state.preferences.copy(videoExitBehavior = VideoExitBehavior.OFF))
        harness.idle()
        compose.waitForIdle()
        assertFalse(requireNotNull(pip.armed).autoEnter)
        assertNull(BackgroundPlayback.session)
        compose.onNodeWithContentDescription("Picture in picture").assertExists()
    }

    @Test
    @Config(qualifiers = "w852dp-h393dp-xhdpi")
    fun `gesture switches in the player update the same saved settings`() {
        show(FakePip())
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Gestures").performClick()

        for ((label, enabled) in listOf<Pair<String, () -> Boolean>>(
            "Double tap controls" to { harness.state.preferences.playerDoubleTap },
            "Swipe to seek" to { harness.state.preferences.playerSwipeSeek },
            "Volume gesture" to { harness.state.preferences.playerVolumeGesture },
            "Brightness gesture" to { harness.state.preferences.playerBrightnessGesture },
        )) {
            compose.onNodeWithText(label).performScrollTo().performClick()
            compose.waitForIdle()
            assertFalse(enabled())
        }
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Gestures").performClick()
        compose.onNodeWithText("Swipe to seek").performClick()
        compose.waitForIdle()
        assertTrue(harness.state.preferences.playerSwipeSeek)
    }

    @Test fun `the audio player can switch background play without changing video behavior`() {
        val pip = FakePip()
        val entry = song()
        compose.setContent {
            CompositionLocalProvider(LocalPictureInPicture provides pip) {
                MaterialTheme { Surface { RichMediaViewer(entry, harness.viewModel) { } } }
            }
        }
        awaitPlayer(entry)
        assertNull(pip.armed)
        assertNotNull(BackgroundPlayback.session)

        compose.onNodeWithText("Background play").performClick()
        compose.waitForIdle()
        assertFalse(harness.state.preferences.audioBackground)
        assertNull(BackgroundPlayback.session)

        compose.onNodeWithText("Background play").performClick()
        compose.waitForIdle()
        assertTrue(harness.state.preferences.audioBackground)
        assertNotNull(BackgroundPlayback.session)
        assertEquals(VideoExitBehavior.PICTURE_IN_PICTURE, harness.state.preferences.videoExitBehavior)
    }

    @Test fun `closing the video releases its background session and disarms picture in picture`() {
        harness.viewModel.setPreferences(harness.state.preferences.copy(videoExitBehavior = VideoExitBehavior.BACKGROUND))
        harness.idle()
        val pip = FakePip()
        val entry = clip()
        var open by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalPictureInPicture provides pip) {
                MaterialTheme { Surface {
                    if (open) RichMediaViewer(entry, harness.viewModel) { open = false }
                } }
            }
        }
        awaitPlayer(entry)
        assertNotNull(BackgroundPlayback.session)

        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitForIdle()

        assertFalse(open)
        assertNull(BackgroundPlayback.session)
        assertNull(pip.armed)
    }
}
