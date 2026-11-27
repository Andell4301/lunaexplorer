package com.lunaexplorer.app.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.lunaexplorer.app.LunaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal class VaultTimeoutAlarm(private val context: Context) {
    data class Registration(val deadline: Long, val mounts: Set<String>)

    private val manager = context.getSystemService(AlarmManager::class.java)
    private val state = context.getSharedPreferences("vault-timeout", Context.MODE_PRIVATE)
    private fun intent() = Intent(context, VaultTimeoutReceiver::class.java)
    private fun bootCount(): Int = try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
        catch (_: SecurityException) { -1 }
    private fun existingIntent(): PendingIntent? =
        PendingIntent.getBroadcast(context, 0, intent(), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)

    fun schedule(deadline: Long, mounts: Set<String>) {
        val intent = intent().putExtra(DEADLINE, deadline).putStringArrayListExtra(MOUNTS, ArrayList(mounts))
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        state.edit().putLong(DEADLINE, deadline).putStringSet(MOUNTS, mounts.toSet()).putInt("boot", bootCount()).apply()
        if (Build.VERSION.SDK_INT < 31) manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, pending)
        else manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, pending)
    }

    fun pending(): Registration? {
        val mounts = state.getStringSet(MOUNTS, null) ?: return null
        val scheduledBoot = state.getInt("boot", -1)
        val currentBoot = bootCount()
        if (scheduledBoot >= 0 && currentBoot >= 0) {
            if (scheduledBoot != currentBoot) return null
        } else if (existingIntent() == null) return null
        return Registration(state.getLong(DEADLINE, -1), mounts.toSet())
    }

    fun cancel() {
        if (!state.contains(DEADLINE)) return
        state.edit().clear().apply()
        existingIntent()?.let {
            manager.cancel(it)
            it.cancel()
        }
    }

    companion object {
        const val DEADLINE = "deadline"
        const val MOUNTS = "mounts"
    }
}

class VaultTimeoutReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val deadline = intent.getLongExtra(VaultTimeoutAlarm.DEADLINE, -1)
        val mounts = intent.getStringArrayListExtra(VaultTimeoutAlarm.MOUNTS).orEmpty().toSet()
        if (deadline < 0 || mounts.isEmpty()) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                (context.applicationContext as LunaApplication).graph.fileVaults.onTimeoutAlarm(deadline, mounts)?.join()
            } finally { pending.finish() }
        }
    }
}
