package com.lunaexplorer.app

import android.app.Activity
import android.app.Application
import androidx.fragment.app.FragmentActivity
import com.lunaexplorer.app.ui.VaultOverview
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppScreenLockTest {
    @Test fun `app access requires unlock on opening and after stopping`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview)
        val accessTransitions = mutableListOf<Boolean>()
        val watch = lock.observeAccess { accessTransitions.add(lock.canAccess) }
        try {
            controller.start().resume()
            assertFalse(lock.hasOpened)
            assertNull(shadow.nextStartedActivityForResult)

            lock.configure(true)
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
}
