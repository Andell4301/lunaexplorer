package com.lunaexplorer.app.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import com.lunaexplorer.app.playback.PlaybackSource
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackNotificationsTest {
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun `locking immediately after play sends one notice even before the player UI updates`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        val notifications = shadowOf(manager)
        notifications.setNotificationsEnabled(true)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val video = requireNotNull(javaClass.getResourceAsStream("/subtitles/embedded.mp4")).use { it.readBytes() }
        val source = PlaybackSource(Uri.parse("luna-media://test/clip.mp4"), DataSource.Factory { ByteArrayDataSource(video) })
        var access = PlaybackAccess.ALLOWED
        val player = MediaPlayback(context, source, Files.createTempDirectory(context.cacheDir.toPath(), "subs").toFile(),
            "clip.mp4", showAlbumArt = false) { access }
        try {
            player.play()
            access = PlaybackAccess.PIP_DISABLED
            player.updatePlaybackAccess()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(player.playing)
            val reason = notifications.allNotifications.single().extras.getString(Notification.EXTRA_TEXT).orEmpty()
            assertTrue(reason.contains("picture in picture"))
            manager.cancelAll()
            player.updatePlaybackAccess()
            assertTrue(notifications.allNotifications.isEmpty())
        } finally {
            player.close()
        }
    }

    @Test fun `only playback blocked by a lock preference names the relevant setting`() {
        val context = RuntimeEnvironment.getApplication()
        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifyPlaybackStopped(context, PlaybackAccess.BACKGROUND_DISABLED)
        assertTrue(notifications.allNotifications.isEmpty())
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifyPlaybackStopped(context, PlaybackAccess.BLOCKED)
        assertTrue(notifications.allNotifications.isEmpty())
        notifyPlaybackStopped(context, PlaybackAccess.BACKGROUND_DISABLED)
        fun reason() = notifications.allNotifications.single().extras.getString(Notification.EXTRA_TEXT).orEmpty()
        assertTrue(reason().contains("background playback"))
        notifyPlaybackStopped(context, PlaybackAccess.PIP_DISABLED)
        assertTrue(reason().contains("picture in picture"))
    }
}
