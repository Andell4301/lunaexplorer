package com.lunaexplorer.app.work

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.lunaexplorer.app.MainActivity
import com.lunaexplorer.app.R

internal class VaultNotifications(private val context: Context) {
    fun post(message: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        val channel = "file_vaults"
        manager.createNotificationChannel(NotificationChannel(channel, "Vaults", NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(context, MainActivity::class.java).setAction(ProcedureNotifications.ACTION)
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_operation).setContentTitle("Vault locked").setContentText(message)
            .setContentIntent(PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true).build()
        try { manager.notify("file_vault_timeout", 1, notification) } catch (_: SecurityException) { }
    }
}
