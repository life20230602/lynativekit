package io.lynativekit.notify

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * Message notifications, foreground cue and background support (module `HostNotify`). Local only: no push service.
 *
 * - `showMessage` posts one notification per `groupKey` (up to 5 folded lines); tapping it opens [tapActivity] and the
 *   `tap` string comes back through `takeLaunchPayload` (plus the `notifyOpen` event while the page is running).
 * - `keepAlive(true)` watches the default network (`netChanged` event) and, when [inboxService] is on, runs
 *   [InboxService], a `remoteMessaging` foreground service, so the socket in JS keeps running in the background.
 */
object NotifyPlugin {
    /** User-visible strings (channel names, the folded summary). Replace for other languages. */
    data class Texts(
        val channelGroup: String = "消息通知",
        val channelSoundVibration: String = "新消息通知（声音与震动）",
        val channelSound: String = "新消息通知（仅声音）",
        val channelVibration: String = "新消息通知（仅震动）",
        val channelQuiet: String = "新消息通知（静音提醒）",
        val inboxChannel: String = "消息接收",
        val inboxChannelDescription: String = "在后台接收新消息",
        val summary: (Int) -> String = { count -> "$count 条新消息" },
    )

    @JvmStatic
    var texts: Texts = Texts()

    /** Small icon for notifications; 0 uses the app icon. Use a monochrome drawable in production. */
    @JvmStatic
    var smallIconRes: Int = 0

    /** Activity a notification tap opens; null uses the attached host Activity's class, then the launch Activity. */
    @JvmStatic
    var tapActivity: Class<out Activity>? = null

    /** Whether keepAlive(true) also runs the background foreground service. */
    @JvmStatic
    var inboxService: Boolean = true

    private var installed = false
    @Volatile private var hostClass: Class<out Activity>? = null

    @JvmStatic
    @Synchronized
    fun install(context: Context) {
        if (installed) return
        installed = true
        MessageNotifier.ensureChannels(context.applicationContext)
        HostPlugins.registerModule("notify", NotifyModule::class.java)
        HostPlugins.addListener(object : HostListener {
            override fun onAttached(host: PluginHost) {
                hostClass = host.activity.javaClass
            }

            override fun onIntent(host: PluginHost, intent: Intent, coldStart: Boolean) {
                MessageNotifier.handleIntent(host.activity, intent, coldStart)
            }

            override fun onStarted(host: PluginHost) {
                InboxService.hostShown(host.activity.applicationContext)
            }

            override fun onStopped(host: PluginHost) {
                InboxService.hostHidden()
            }

            override fun onDestroyed(host: PluginHost, finishing: Boolean) {
                // The business JS (and its socket) ends with this Activity's LynxView.
                InboxService.disable(host.activity.applicationContext)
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
}
