package com.lunaexplorer.app.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lunaexplorer.app.R

private const val CHANNEL = "playback_stopped"

internal fun notifyPlaybackStopped(context: Context, access: PlaybackAccess) {
    val setting = when (access) {
        PlaybackAccess.BACKGROUND_DISABLED -> "Allow background playback while Luna is locked"
        PlaybackAccess.PIP_DISABLED -> "Allow picture in picture while Luna is locked"
        else -> return
    }
    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
            Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Playback stopped", NotificationManager.IMPORTANCE_LOW))
    val reason = "“$setting” is disabled."
    val notice = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_operation)
        .setContentTitle("Playback stopped")
        .setContentText(reason)
        .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
        .setAutoCancel(true)
        .build()
    try { manager.notify(CHANNEL, 1, notice) } catch (_: SecurityException) { }
}
