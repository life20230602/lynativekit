package io.lynativekit.notify

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationManagerCompat
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * Local notifications, foreground cue and keep-alive support (module `HostNotify`). Local only: no push service.
 *
 * - `show` posts one notification per caller-chosen `groupKey` (up to [maxGroupLines] folded lines) on one of the
 *   [channels]; tapping it opens [tapActivity] and the `tap` string comes back through `takeLaunchPayload` (plus the
 *   `notifyOpen` event while the page is running).
 * - `keepAlive(true)` watches the default network (`netChanged` event) and, when [keepAliveService] is on, runs
 *   [KeepAliveService], a foreground service that keeps the process (and the JS running in it) alive in the background.
 *
 * Set the properties below before [install]; channels are created once, at install time.
 */
object NotifyPlugin {
    /**
     * A notification channel the plugin creates. [importance] is a `NotificationManagerCompat.IMPORTANCE_*` value.
     * On Android 8+ the user owns sound and vibration once the channel exists; changing these values later has no
     * effect on installed apps unless the channel id changes.
     */
    data class Channel(
        val id: String,
        val name: String,
        val description: String = "",
        val importance: Int = NotificationManagerCompat.IMPORTANCE_DEFAULT,
        val sound: Boolean = true,
        val vibration: Boolean = true,
    )

    /** User-visible strings other than channel names. */
    data class Texts(
        /** Name of the keep-alive service's channel. */
        val keepAliveChannel: String = "Background activity",
        val keepAliveChannelDescription: String = "Shown while the app keeps running in the background",
        /** Title of the keep-alive notification; null uses the app name. */
        val keepAliveTitle: String? = null,
        /** Text of the keep-alive notification; null shows none. */
        val keepAliveText: String? = null,
        /** Summary line of a group that folds more than one line. */
        val summary: (Int) -> String = { count -> "$count new" },
    )

    /** Channels created at install. `show({ channel })` picks one by id; unknown ids fall back to [defaultChannel]. */
    @JvmStatic
    var channels: List<Channel> = listOf(
        Channel(id = "default", name = "Notifications", importance = NotificationManagerCompat.IMPORTANCE_HIGH),
        Channel(
            id = "silent",
            name = "Silent notifications",
            importance = NotificationManagerCompat.IMPORTANCE_LOW,
            sound = false,
            vibration = false,
        ),
    )

    /** Channel used when `show` names none or an unknown one. */
    @JvmStatic
    var defaultChannel: String = "default"

    /** Optional channel group (id to name) that every channel in [channels] joins; null for none. */
    @JvmStatic
    var channelGroup: Pair<String, String>? = null

    @JvmStatic
    var texts: Texts = Texts()

    /** Small icon for notifications; 0 uses the app icon. Use a monochrome drawable in production. */
    @JvmStatic
    var smallIconRes: Int = 0

    /** Activity a notification tap opens; null uses the attached host Activity's class, then the launch Activity. */
    @JvmStatic
    var tapActivity: Class<out Activity>? = null

    /** Lines kept per group key and folded into one notification (InboxStyle). 1 shows only the latest line. */
    @JvmStatic
    var maxGroupLines: Int = 5

    /**
     * `NotificationCompat.CATEGORY_*` set on every notification `show` posts (affects Do Not Disturb and ranking);
     * null sets none.
     */
    @JvmStatic
    var category: String? = null

    /**
     * When greater than 0, `show` holds a partial wake lock for this many milliseconds (capped at 5000) so work that
     * follows the notification is not cut short by the device sleeping. The host must then declare
     * `android.permission.WAKE_LOCK`. Default 0: no wake lock.
     */
    @JvmStatic
    var wakeOnShowMs: Long = 0L

    /** Whether keepAlive(true) also runs [KeepAliveService]. */
    @JvmStatic
    var keepAliveService: Boolean = true

    /**
     * Foreground service type passed to startForeground on Android 14+ (earlier versions use the manifest). It must match the
     * `android:foregroundServiceType` of the service in the merged manifest (library default `remoteMessaging`).
     */
    @JvmStatic
    var keepAliveServiceType: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING

    private var installed = false
    @Volatile private var hostClass: Class<out Activity>? = null

    @JvmStatic
    @Synchronized
    fun install(context: Context) {
        if (installed) return
        installed = true
        Notifier.ensureChannels(context.applicationContext)
        HostPlugins.registerModule("notify", NotifyModule::class.java)
        HostPlugins.addListener(object : HostListener {
            override fun onAttached(host: PluginHost) {
                hostClass = host.activity.javaClass
            }

            override fun onIntent(host: PluginHost, intent: Intent, coldStart: Boolean) {
                Notifier.handleIntent(host.activity, intent, coldStart)
            }

            override fun onStarted(host: PluginHost) {
                KeepAliveService.hostShown(host.activity.applicationContext)
            }

            override fun onStopped(host: PluginHost) {
                KeepAliveService.hostHidden()
            }

            override fun onDestroyed(host: PluginHost, finishing: Boolean) {
                // The JS that asked for keep-alive ends with this Activity's LynxView.
                KeepAliveService.disable(host.activity.applicationContext)
            }
        })
    }

    internal fun smallIcon(context: Context): Int =
        smallIconRes.takeIf { it != 0 } ?: context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_def_app_icon

    internal fun tapIntent(context: Context): Intent {
        val target = tapActivity ?: hostClass
        if (target != null) return Intent(context, target)
        return context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent().setPackage(context.packageName)
    }

    internal fun channel(id: String?): Channel? =
        channels.firstOrNull { it.id == id } ?: channels.firstOrNull { it.id == defaultChannel } ?: channels.firstOrNull()
}
