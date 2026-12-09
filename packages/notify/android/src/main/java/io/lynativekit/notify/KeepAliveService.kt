package io.lynativekit.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import io.lynativekit.core.HostPlugins

/**
 * While JS has `keepAlive(true)` on, this foreground service keeps the process running in the background, so work
 * that lives in the page's JS (for example a network connection and its heartbeat) keeps running. Without it Android
 * freezes a backgrounded process within seconds.
 *
 * - On and off follow `HostNotify.keepAlive(on)`. Disable the service with [NotifyPlugin.keepAliveService] = false.
 * - The foreground service type is [NotifyPlugin.keepAliveServiceType] (library manifest: `remoteMessaging`).
 * - It only ever starts while the Activity is visible (Android 12+ rule); a request made earlier waits
 *   ([KeepAliveState]). It is started with startService and promotes itself, so a refused promotion ends quietly
 *   instead of crashing.
 * - START_NOT_STICKY and stopWithTask: the JS lives in the Activity's LynxView, so once that is gone (process killed,
 *   task swiped away, Activity destroyed) there is nothing to keep running and the service is not brought back.
 * - No wake lock, no restart tricks, no boot start.
 */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val raised = try {
            raise()
            true
        } catch (_: Exception) {
            // Went to the background between the request and here, or the permission is missing on this build.
            false
        }
        if (!raised) {
            state.beginFailed()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (state.commanded(hostAlive = HostPlugins.hasLynxView())) {
            lower()
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        lower()
        state.destroyed()
        super.onDestroy()
    }

    private fun raise() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, NotifyPlugin.texts.keepAliveChannel, NotificationManager.IMPORTANCE_LOW).apply {
                    description = NotifyPlugin.texts.keepAliveChannelDescription
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                    setShowBadge(false)
                },
            )
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            PendingIntent.getActivity(this, ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        val notification = builder
            .setContentTitle(NotifyPlugin.texts.keepAliveTitle ?: applicationInfo.loadLabel(packageManager))
            .apply { NotifyPlugin.texts.keepAliveText?.let { setContentText(it) } }
            .setSmallIcon(NotifyPlugin.smallIcon(this))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .apply { if (launch != null) setContentIntent(launch) }
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(ID, notification, NotifyPlugin.keepAliveServiceType)
        } else {
            startForeground(ID, notification)
        }
    }

    private fun lower() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
    }

    companion object {
        private const val CHANNEL = "keep_alive"
        private const val ID = 4310

        internal val state = KeepAliveState()

        /** Between the host Activity's onStart and onStop (from [NotifyPlugin]). */
        @Volatile private var visible = false

        /** `keepAlive(true)`. */
        fun enable(context: Context) {
            if (state.want(visible) == KeepAliveState.Begin.NOW) begin(context.applicationContext)
        }

        /** `keepAlive(false)`, or the Activity holding the LynxView was destroyed. */
        fun disable(context: Context) {
            if (state.unwant() == KeepAliveState.End.NOW) {
                try { context.applicationContext.stopService(Intent(context.applicationContext, KeepAliveService::class.java)) } catch (_: Exception) {}
            }
        }

        /** Host onStart: a start that had to wait for the app to be visible goes now. */
        fun hostShown(context: Context) {
            visible = true
            if (state.shown() == KeepAliveState.Begin.NOW) begin(context.applicationContext)
        }

        /** Host onStop. A running service is left alone: running in the background is what it is for. */
        fun hostHidden() {
            visible = false
        }

        private fun begin(app: Context) {
            try {
                // The app is visible here, so a plain startService is allowed and carries no "must call
                // startForeground within 5 s or crash" contract.
                app.startService(Intent(app, KeepAliveService::class.java))
            } catch (_: Exception) {
                state.beginFailed()
            }
        }
    }
}
