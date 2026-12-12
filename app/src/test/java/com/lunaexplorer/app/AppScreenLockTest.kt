package com.lunaexplorer.app

import android.app.Activity
import android.app.Application
import androidx.fragment.app.FragmentActivity
import com.lunaexplorer.app.ui.VaultOverview
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppScreenLockTest {
    @Test fun `picture in picture locks the browser and waits for expansion to ask for unlock`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            controller.start().resume()
            lock.configure(AppScreenLockSettings(enabled = true))
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(first.requestCode, Activity.RESULT_OK, null)
            assertTrue(lock.canAccess)
            activity.onPictureInPictureModeChanged(true, activity.resources.configuration)
            assertFalse(lock.canAccess)
            assertNull(shadow.nextStartedActivityForResult)
            activity.onPictureInPictureModeChanged(false, activity.resources.configuration)
            assertFalse(lock.canAccess)
            val second = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, second.intent.component?.className)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun `app access requires unlock on opening and after an immediate lock`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        val accessTransitions = mutableListOf<Boolean>()
        val watch = lock.observeAccess { accessTransitions.add(lock.canAccess) }
        try {
            controller.start().resume()
            assertFalse(lock.hasOpened)
            assertNull(shadow.nextStartedActivityForResult)

            lock.configure(AppScreenLockSettings(enabled = true))
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, first.intent.component?.className)
            assertFalse(lock.canAccess)
            assertFalse(lock.hasOpened)
            activity.activityResultRegistry.dispatchResult(first.requestCode, Activity.RESULT_OK, null)
            assertTrue(lock.canAccess)
            assertTrue(lock.hasOpened)

            controller.pause().stop()
            assertTrue(lock.hasOpened)
            assertFalse(lock.canAccess)
            assertEquals(listOf(true, false), accessTransitions)
            assertNull(shadow.nextStartedActivityForResult)

            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 30))
            controller.restart().start().resume()
            val second = requireNotNull(shadow.nextStartedActivityForResult)
            assertFalse(lock.canAccess)
            activity.activityResultRegistry.dispatchResult(second.requestCode, Activity.RESULT_CANCELED, null)
            assertFalse(lock.canAccess)
            assertFalse(activity.isFinishing)
            val restarted = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(restarted.requestCode, Activity.RESULT_FIRST_USER, null)
            assertTrue(activity.isFinishing)
        } finally {
            watch.close()
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun `the grace period starts when leaving and expires at the configured time`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 30))
            controller.start().resume()
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(first.requestCode, Activity.RESULT_OK, null)

            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(29))
            controller.restart().start().resume()
            assertTrue(lock.canAccess)
            assertNull(shadow.nextStartedActivityForResult)

            lock.leaving()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            controller.restart().start().resume()
            assertFalse(lock.canAccess)
            val unlock = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, unlock.intent.component?.className)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }
}
