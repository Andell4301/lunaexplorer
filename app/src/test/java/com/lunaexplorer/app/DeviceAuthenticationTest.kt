package com.lunaexplorer.app

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 29], application = Application::class)
class DeviceAuthenticationTest {
    @Before fun setup() { Dispatchers.setMain(Handler(Looper.getMainLooper()).asCoroutineDispatcher()) }
    @After fun teardown() { Dispatchers.resetMain() }

    @Test fun `a screen lock result cannot authorize a later password request`() = runBlocking {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get()
        val auth = DeviceAuthentication(activity)
        try {
            shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
            if (Build.VERSION.SDK_INT >= 29) {
                val manager = activity.getSystemService(android.hardware.biometrics.BiometricManager::class.java)
                Shadow.extract<ShadowBiometricManager>(manager).setCanAuthenticate(false)
            }
            val abandoned = async(start = CoroutineStart.UNDISPATCHED) { auth.authenticate("First") }
            val old = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertFalse(auth.authenticate("Overlapping"))
            abandoned.cancelAndJoin()
            val next = async(start = CoroutineStart.UNDISPATCHED) { auth.authenticate("Second") }
            val current = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertNotEquals(old.requestCode, current.requestCode)
            activity.activityResultRegistry.dispatchResult(old.requestCode, Activity.RESULT_OK, null)
            assertFalse(next.isCompleted)
            activity.activityResultRegistry.dispatchResult(current.requestCode, Activity.RESULT_CANCELED, null)
            assertFalse(next.await())

            val accepted = async(start = CoroutineStart.UNDISPATCHED) { auth.authenticate("Third") }
            val latest = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(latest.requestCode, Activity.RESULT_OK, null)
            assertTrue(accepted.await())
        } finally {
            auth.close()
            controller.pause().stop().destroy()
        }
    }
}
