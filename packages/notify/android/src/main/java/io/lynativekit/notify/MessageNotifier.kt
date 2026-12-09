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
 * 消息通知栏与点击跳转：
 * 1. 按会话 `groupKey` 维护最近最多 5 条消息折叠摘要（`InboxStyle` + `N 条新消息`），并与系统栏真实存活通知同步；
 * 2. 支持「声音」「震动」开关组合及 1.5s 防抖静默刷新；
 * 3. 点击通知唤起宿主 Activity（[NotifyPlugin.tapActivity]，建议 `singleTask`），载荷经 onCreate / onNewIntent 交回 JS。
 */
object MessageNotifier {
    private const val GROUP_ID = "host_messages_group"
    private const val CHANNEL_SV = "host_msg_sv"
    private const val CHANNEL_S = "host_msg_s"
    private const val CHANNEL_V = "host_msg_v"
    private const val CHANNEL_QUIET = "host_msg_quiet"

    private const val NOTIFICATION_BASE_ID = 4200
    private const val MAX_GROUP_LINES = 5
    private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"

    const val EXTRA_NOTIFICATION_TAP = "host_notification_tap"
    private const val EXTRA_GROUP_KEY = "host_notification_group_key"

    private val activeLines = ConcurrentHashMap<String, ArrayDeque<String>>()
    @Volatile
    private var channelsEnsured = false
    /** 最近一次点开、还没被 JS 取走的通知载荷（JS 在 showMessage 时交的 tap，原样交回）。 */
    @Volatile
    private var launchPayload: String? = null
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
            manager.createNotificationChannelGroup(NotificationChannelGroup(GROUP_ID, NotifyPlugin.texts.channelGroup))
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val chSv = NotificationChannel(CHANNEL_SV, NotifyPlugin.texts.channelSoundVibration, NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_ID
                setSound(soundUri, audioAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 120L)
            }
            val chS = NotificationChannel(CHANNEL_S, NotifyPlugin.texts.channelSound, NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_ID
                setSound(soundUri, audioAttrs)
                enableVibration(false)
            }
            val chV = NotificationChannel(CHANNEL_V, NotifyPlugin.texts.channelVibration, NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_ID
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 120L)
            }
            val chQuiet = NotificationChannel(CHANNEL_QUIET, NotifyPlugin.texts.channelQuiet, NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_ID
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannels(listOf(chSv, chS, chV, chQuiet))
            channelsEnsured = true
        }
    }

    /** 回 "ok"、"denied"（没有通知权限）或 "fail"。[tap] 是点通知时原样交回 JS 的载荷。 */
    fun show(
        context: Context,
        groupKey: String,
        title: String,
        body: String,
        sound: Boolean,
        vibration: Boolean,
        tap: String,
    ): String {
        val appContext = context.applicationContext
        if (!hasPermission(appContext)) return "denied"
        NetworkWatch.acquireShortPacketWake(appContext, 3_000L)
        ensureChannels(appContext)
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return "fail"

        val lines = synchronized(lock) {
            syncDismissedTagLocked(manager, groupKey)
            val deque = activeLines.getOrPut(groupKey) { ArrayDeque() }
            deque.addLast(body)
            while (deque.size > MAX_GROUP_LINES) {
                deque.removeFirst()
            }
            deque.toList()
        }

        val channelId = when {
            sound && vibration -> CHANNEL_SV
            sound -> CHANNEL_S
            vibration -> CHANNEL_V
            else -> CHANNEL_QUIET
        }

        val tapIntent = NotifyPlugin.tapIntent(appContext).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_NOTIFICATION_TAP, tap)
            putExtra(EXTRA_GROUP_KEY, groupKey)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val contentIntent = PendingIntent.getActivity(appContext, groupKey.hashCode(), tapIntent, pendingFlags)

        val smallIcon = NotifyPlugin.smallIcon(appContext)
        val builder = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setSilent(!sound && !vibration)
            .setContentIntent(contentIntent)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            var defaults = 0
            if (sound) defaults = defaults or NotificationCompat.DEFAULT_SOUND
            if (vibration) defaults = defaults or NotificationCompat.DEFAULT_VIBRATE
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
            manager.notify(groupKey, NOTIFICATION_BASE_ID, builder.build())
            "ok"
        } catch (_: Exception) {
            "fail"
        }
    }

    fun clearChannel(context: Context, channelId: String, channelType: Int) {
        if (channelId.isEmpty()) return
        val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val keys = if (channelType == 1 || channelType == 2) {
            listOf("chat_${channelType}_$channelId")
        } else {
            listOf("chat_1_$channelId", "chat_2_$channelId")
        }
        synchronized(lock) {
            for (key in keys) {
                activeLines.remove(key)
                try { manager.cancel(key, NOTIFICATION_BASE_ID) } catch (_: Exception) {}
            }
        }
    }

    fun clearFriendRequests(context: Context) {
        val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        synchronized(lock) {
            activeLines.remove("friend_request")
            try { manager.cancel("friend_request", NOTIFICATION_BASE_ID) } catch (_: Exception) {}
        }
    }

    fun clearAll(context: Context) {
        val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        synchronized(lock) {
            val keys = activeLines.keys.toList()
            activeLines.clear()
            for (key in keys) {
                try { manager.cancel(key, NOTIFICATION_BASE_ID) } catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    for (sbn in manager.activeNotifications) {
                        val tag = sbn.tag
                        if (sbn.id == NOTIFICATION_BASE_ID && tag != null && isImNotificationTag(tag)) {
                            manager.cancel(tag, NOTIFICATION_BASE_ID)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    @JvmStatic
    fun isImNotificationTag(tag: String): Boolean =
        tag == "friend_request" || tag == "im_default" || tag.startsWith("chat_")

    /** 前台非当前会话新消息提示音/短震动（100ms 震动与系统提示音）。 */
    fun playForegroundCue(context: Context, sound: Boolean, vibration: Boolean) {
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
     * 宿主 Activity 的 onCreate（[HostPlugins.attach]）与 onNewIntent（[HostPlugins.onNewIntent]）时取出通知点击载荷：记下等 JS 用 takeLaunchPayload 取走，
     * 页面已经在跑时再发 imNotificationResponse 事件让 JS 现在就来取（冷启动时 JS 起来后自己取）。
     */
    fun handleIntent(activity: Activity, intent: Intent?, isColdStart: Boolean) {
        val tap = intent?.getStringExtra(EXTRA_NOTIFICATION_TAP)?.takeIf { it.isNotEmpty() } ?: return
        val groupKey = intent.getStringExtra(EXTRA_GROUP_KEY)

        // 立即剥离标记，避免屏幕旋转或重建时重复触发同一点击。
        intent.removeExtra(EXTRA_NOTIFICATION_TAP)
        intent.removeExtra(EXTRA_GROUP_KEY)

        if (!groupKey.isNullOrEmpty()) {
            val manager = activity.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            synchronized(lock) {
                activeLines.remove(groupKey)
                try { manager?.cancel(groupKey, NOTIFICATION_BASE_ID) } catch (_: Exception) {}
            }
        }

        launchPayload = tap
        if (!isColdStart && HostPlugins.hasBusinessView()) {
            HostPlugins.emit("notifyOpen", JavaOnlyMap().apply { putString("payload", tap) })
        }
    }

    /** 最近一次点开的通知载荷，取一次就清掉；没有时回空串。 */
    fun takeLaunchPayload(): String {
        val value = launchPayload
        launchPayload = null
        return value ?: ""
    }

    private fun syncDismissedTagLocked(manager: NotificationManager, groupKey: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (!activeLines.containsKey(groupKey)) return
        try {
            val stillVisible = manager.activeNotifications.any { it.id == NOTIFICATION_BASE_ID && it.tag == groupKey }
            if (!stillVisible) {
                activeLines.remove(groupKey)
            }
        } catch (_: Exception) {}
    }
}
