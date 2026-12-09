package io.lynativekit.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the microphone while a call runs in the background (`microphone` foreground service).
 * Started on join, stopped when the call session is released.
 */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, CallPlugin.serviceChannelName, NotificationManager.IMPORTANCE_LOW))
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        val notification = builder.setContentTitle(applicationInfo.loadLabel(packageManager))
            .setContentText(CallPlugin.serviceText).setSmallIcon(CallPlugin.smallIcon(this)).setOngoing(true)
            .apply { if (launch != null) setContentIntent(launch) }.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else startForeground(ID, notification)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "host_call"
        private const val ID = 4108

        fun start(context: Context) {
            val intent = Intent(context, CallService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            } catch (_: Exception) { /* Background start limits: the call continues while foregrounded. */ }
        }

        fun stop(context: Context) { context.stopService(Intent(context, CallService::class.java)) }
    }
}
