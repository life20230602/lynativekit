package io.lynativekit.notify

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Posts and clears local notifications and hands taps back to JS.
 *
 * 1. One notification per `groupKey` (the notification tag). Up to [NotifyPlugin.maxGroupLines] recent lines are
 *    folded into it with InboxStyle; lines are forgotten once the user dismisses the notification.
 * 2. Each notification goes to a channel from [NotifyPlugin.channels]; `silent` posts it without sound or vibration.
 * 3. A tap opens [NotifyPlugin.tapIntent] (use `singleTask` or `singleTop`); the payload is read in onCreate /
 *    onNewIntent through [handleIntent] and kept until JS takes it.
 */
object Notifier {
    /** Every notification the plugin posts uses this id; the group key is the tag. */
    private const val NOTIFICATION_ID = 4200
    private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"

    /** Channels and group created by 0.2.x, removed on install so they do not linger in system settings. */
    private val LEGACY_CHANNELS = listOf("host_msg_sv", "host_msg_s", "host_msg_v", "host_msg_quiet", "host_inbox")
    private const val LEGACY_GROUP = "host_messages_group"

    const val EXTRA_NOTIFICATION_TAP = "host_notification_tap"
    private const val EXTRA_GROUP_KEY = "host_notification_group_key"

    private val activeLines = ConcurrentHashMap<String, ArrayDeque<String>>()
    @Volatile
    private var channelsEnsured = false
    /** The latest tapped notification's payload that JS has not taken yet. */
    @Volatile
    private var launchPayload: String? = null
    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null
    private val lock = Any()

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(context, POST_NOTIFICATIONS_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun ensureChannels(context: Context) {
        if (channelsEnsured || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        synchronized(lock) {
            if (channelsEnsured) return
            val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            try {
                LEGACY_CHANNELS.forEach { manager.deleteNotificationChannel(it) }
                manager.deleteNotificationChannelGroup(LEGACY_GROUP)
            } catch (_: Exception) {}
            val group = NotifyPlugin.channelGroup
            if (group != null) manager.createNotificationChannelGroup(NotificationChannelGroup(group.first, group.second))
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val channels = NotifyPlugin.channels.map { spec ->
                NotificationChannel(spec.id, spec.name, spec.importance).apply {
                    if (spec.description.isNotEmpty()) description = spec.description
                    if (group != null) this.group = group.first
                    if (spec.sound) setSound(soundUri, audioAttrs) else setSound(null, null)
                    enableVibration(spec.vibration)
                }
            }
            manager.createNotificationChannels(channels)
            channelsEnsured = true
        }
    }

    /** Returns "ok", "denied" (no notification permission) or "fail". [tap] is handed back to JS unchanged on tap. */
    fun show(
        context: Context,
        groupKey: String,
        title: String,
        body: String,
        channelId: String?,
        silent: Boolean,
        tap: String,
    ): String {
        val appContext = context.applicationContext
        if (!hasPermission(appContext)) return "denied"
        if (NotifyPlugin.wakeOnShowMs > 0L) acquireWake(appContext, NotifyPlugin.wakeOnShowMs)
        ensureChannels(appContext)
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return "fail"
        val channel = NotifyPlugin.channel(channelId) ?: return "fail"

        val lines = synchronized(lock) {
            syncDismissedLocked(manager, groupKey)
            val deque = activeLines.getOrPut(groupKey) { ArrayDeque() }
            deque.addLast(body)
            while (deque.size > NotifyPlugin.maxGroupLines.coerceAtLeast(1)) {
                deque.removeFirst()
            }
            deque.toList()
        }

        val tapIntent = NotifyPlugin.tapIntent(appContext).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tap.isNotEmpty()) putExtra(EXTRA_NOTIFICATION_TAP, tap)
            putExtra(EXTRA_GROUP_KEY, groupKey)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val contentIntent = PendingIntent.getActivity(appContext, groupKey.hashCode(), tapIntent, pendingFlags)

        val alerting = !silent && (channel.sound || channel.vibration)
        val builder = NotificationCompat.Builder(appContext, channel.id)
            .setSmallIcon(NotifyPlugin.smallIcon(appContext))
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(priorityOf(channel.importance))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setSilent(!alerting)
            .setContentIntent(contentIntent)
        NotifyPlugin.category?.let { builder.setCategory(it) }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && alerting) {
            var defaults = 0
            if (channel.sound) defaults = defaults or NotificationCompat.DEFAULT_SOUND
            if (channel.vibration) defaults = defaults or NotificationCompat.DEFAULT_VIBRATE
            builder.setDefaults(defaults)
        }

        if (lines.size > 1) {
            val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
            for (line in lines) {
                inbox.addLine(line)
            }
            inbox.setSummaryText(NotifyPlugin.texts.summary(lines.size))
            builder.setStyle(inbox)
            builder.setNumber(lines.size)
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }

        return try {
            manager.notify(groupKey, NOTIFICATION_ID, builder.build())
            "ok"
        } catch (_: Exception) {
            "fail"
        }
    }

    /** Removes the notification of [groupKey] and forgets its folded lines. */
    fun clear(context: Context, groupKey: String) {
        if (groupKey.isEmpty()) return
        val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        synchronized(lock) {
            activeLines.remove(groupKey)
            try { manager.cancel(groupKey, NOTIFICATION_ID) } catch (_: Exception) {}
        }
    }

    /** Removes every notification `show` posted (the keep-alive notification stays). */
    fun clearAll(context: Context) {
        val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        synchronized(lock) {
            val keys = activeLines.keys.toList()
            activeLines.clear()
            for (key in keys) {
                try { manager.cancel(key, NOTIFICATION_ID) } catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // Also catches notifications posted before a process restart, which activeLines no longer knows.
                try {
                    for (sbn in manager.activeNotifications) {
                        val tag = sbn.tag
                        if (sbn.id == NOTIFICATION_ID && tag != null) manager.cancel(tag, NOTIFICATION_ID)
                    }
                } catch (_: Exception) {}
            }
        }
    }

    /** A short foreground cue: the default notification sound and/or a 100 ms vibration. */
    fun playCue(context: Context, sound: Boolean, vibration: Boolean) {
        val appContext = context.applicationContext
        if (sound) {
            try {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                RingtoneManager.getRingtone(appContext, uri)?.play()
            } catch (_: Exception) {}
        }
        if (vibration) {
            try {
                val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (vibrator?.hasVibrator() == true) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrator.vibrate(VibrationEffect.createOneShot(100L, VibrationEffect.DEFAULT_AMPLITUDE))
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(100L)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Reads a notification tap from the Intent of the host Activity's onCreate ([HostPlugins.attach]) or onNewIntent
     * ([HostPlugins.onNewIntent]). The payload is kept until JS calls takeLaunchPayload; when the page is already
     * running, the notifyOpen event tells JS to take it now (on a cold start JS takes it once it is up).
     */
    fun handleIntent(activity: Activity, intent: Intent?, isColdStart: Boolean) {
        if (intent == null) return
        val tap = intent.getStringExtra(EXTRA_NOTIFICATION_TAP)
        val groupKey = intent.getStringExtra(EXTRA_GROUP_KEY)
        if (tap == null && groupKey == null) return

        // Strip the markers at once so a rotation or recreation does not deliver the same tap again.
        intent.removeExtra(EXTRA_NOTIFICATION_TAP)
        intent.removeExtra(EXTRA_GROUP_KEY)

        if (!groupKey.isNullOrEmpty()) clear(activity, groupKey)
        if (tap.isNullOrEmpty()) return

        launchPayload = tap
        if (!isColdStart && HostPlugins.hasLynxView()) {
            HostPlugins.emit("notifyOpen", JavaOnlyMap().apply { putString("payload", tap) })
        }
    }

    /** The latest tapped notification's payload, cleared once taken; '' when there is none. */
    fun takeLaunchPayload(): String {
        val value = launchPayload
        launchPayload = null
        return value ?: ""
    }

    private fun priorityOf(importance: Int): Int = when {
        importance >= NotificationManagerCompat.IMPORTANCE_HIGH -> NotificationCompat.PRIORITY_HIGH
        importance <= NotificationManagerCompat.IMPORTANCE_MIN -> NotificationCompat.PRIORITY_MIN
        importance <= NotificationManagerCompat.IMPORTANCE_LOW -> NotificationCompat.PRIORITY_LOW
        else -> NotificationCompat.PRIORITY_DEFAULT
    }

    /** A partial wake lock that releases itself after [timeoutMs] (500 to 5000 ms). */
    private fun acquireWake(context: Context, timeoutMs: Long) {
        try {
            val wl = synchronized(lock) {
                wakeLock ?: run {
                    val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lynativekit:notify").apply {
                        setReferenceCounted(false)
                        wakeLock = this
                    }
                }
            }
            wl.acquire(timeoutMs.coerceIn(500L, 5_000L))
        } catch (_: Exception) {
            // Missing WAKE_LOCK permission or a restricted system: post without it.
        }
    }

    /** Forgets the folded lines of [groupKey] when the user has dismissed its notification. */
    private fun syncDismissedLocked(manager: NotificationManager, groupKey: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (!activeLines.containsKey(groupKey)) return
        try {
            val stillVisible = manager.activeNotifications.any { it.id == NOTIFICATION_ID && it.tag == groupKey }
            if (!stillVisible) {
                activeLines.remove(groupKey)
            }
        } catch (_: Exception) {}
    }
}
