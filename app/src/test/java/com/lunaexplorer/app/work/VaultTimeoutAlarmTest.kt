package com.lunaexplorer.app.work

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.LunaDatabase
import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VaultTimeoutAlarmTest {
    @Config(application = LunaApplication::class)
    @Test fun `a scheduled wakeup can notify and interrupt after the vault process has gone`() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as LunaApplication
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(true)
        val alarm = VaultTimeoutAlarm(context)
        val retired = NodeRef("vault-retired", "root")
        val job = OperationRequest(type = OperationType.COPY, sources = listOf(NodeRef("local", "source")),
            destination = retired, vaultConfirmed = true)
        LunaDatabase(context).use { it.enqueue(job, "private") }
        val deadline = SystemClock.elapsedRealtime()
        alarm.schedule(deadline, setOf(retired.provider))
        val wakeup = requireNotNull(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, wakeup.type)
        assertEquals(deadline, wakeup.triggerAtTime)
        requireNotNull(wakeup.operation).send()
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(10_000) { while (shadowOf(manager).allNotifications.isEmpty()) delay(10) }
        assertEquals("INTERRUPTED", context.graph.database.queue.value.single { it.id == job.id }.status)
    }

    @Test fun `a canceled or superseded background wakeup cannot report a timeout`() {
        val context = RuntimeEnvironment.getApplication()
        val alarm = VaultTimeoutAlarm(context)
        val ids = setOf("vault-old")
        val volumes = FileVaults(ProviderRegistry(emptyList()), { fail(); false }, { fail() }, { 7000L }, alarm)
        alarm.schedule(2000, ids)
        alarm.schedule(8000, setOf("vault-new"))
        assertNull(volumes.onTimeoutAlarm(2000, ids))
        volumes.foreground()
        assertNull(volumes.onTimeoutAlarm(8000, setOf("vault-new")))
    }

    @Test fun `returning to a fresh process before a late alarm reports the timeout once`() = runBlocking {
        val alarm = VaultTimeoutAlarm(RuntimeEnvironment.getApplication())
        val ids = setOf("vault-old")
        val interrupted = CompletableDeferred<String>()
        val released = CompletableDeferred<Unit>()
        var notifications = 0
        alarm.schedule(1000, ids)
        val restored = FileVaults(ProviderRegistry(emptyList()), {
            interrupted.complete(it)
            released.await()
            true
        }, { notifications++ }, { 2000L }, alarm)
        restored.foreground()
        withTimeout(10_000) { assertEquals("vault-old", interrupted.await()) }
        val alarmWork = requireNotNull(restored.onTimeoutAlarm(1000, ids))
        released.complete(Unit)
        alarmWork.join()
        assertEquals(1, notifications)
        assertNull(restored.onTimeoutAlarm(1000, ids))
    }

    @Test fun `an elapsed deadline from an earlier boot is discarded`() {
        val context = RuntimeEnvironment.getApplication()
        val alarm = VaultTimeoutAlarm(context)
        val ids = setOf("vault-old")
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 73)
        alarm.schedule(1000, ids)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 74)
        val volumes = FileVaults(ProviderRegistry(emptyList()), { fail(); false }, { fail() }, { 2000L }, alarm)
        assertNull(volumes.onTimeoutAlarm(1000, ids))
        volumes.foreground()
        assertNull(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
    }
}
