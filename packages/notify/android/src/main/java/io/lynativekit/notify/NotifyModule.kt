package io.lynativekit.notify

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.ReadableMap
import io.lynativekit.core.HostPlugins

/**
 * Local notifications, foreground cue and keep-alive (default module name `HostNotify`).
 * - permissionState / requestPermission answer "granted", "denied" (asked and still not granted) or "undetermined".
 * - show posts a notification; its `tap` string comes back unchanged through takeLaunchPayload when the user taps
 *   it, and the notifyOpen event (default `hostNotifyOpen`) tells a running page to take it. Answers "ok", "denied"
 *   or "fail".
 * - registerRemote / remoteToken / takeRemoteMessages are iOS only (APNs); here they answer "unsupported", "" and "[]".
 * - keepAlive(on) watches network changes (netChanged event, default `hostNetChanged`) and, when
 *   [NotifyPlugin.keepAliveService] is on, runs the keep-alive foreground service; off stops both.
 */
class NotifyModule(context: Context) : LynxModule(context) {
    private val app: Context get() = mContext.applicationContext

    @LynxMethod
    fun permissionState(callback: Callback?) {
        callback?.invoke(state(app))
    }

    /** Shows the system prompt on Android 13+; earlier versions have nothing to ask and answer the current state. */
    @LynxMethod
    fun requestPermission(callback: Callback?) {
        markAsked(app)
        if (Build.VERSION.SDK_INT < 33 || Notifier.hasPermission(app) || HostPlugins.activity() == null) {
            callback?.invoke(state(app))
            return
        }
        HostPlugins.requestPermission("android.permission.POST_NOTIFICATIONS") { callback?.invoke(state(app)) }
    }

    /** Opens this app's notification settings. */
    @LynxMethod
    fun openSettings() {
        val activity = HostPlugins.activity() ?: return
        activity.runOnUiThread {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
                )
            } catch (_: Exception) {
            }
        }
    }

    /** The latest tapped notification's payload not yet taken ('' when none); taking it clears it. */
    @LynxMethod
    fun takeLaunchPayload(callback: Callback?) {
        callback?.invoke(Notifier.takeLaunchPayload())
    }

    /** payload: groupKey (required), title, body, channel, silent, tap. Answers "ok", "denied" or "fail". */
    @LynxMethod
    fun show(payload: ReadableMap?, callback: Callback?) {
        val groupKey = payload?.getString("groupKey", "") ?: ""
        if (groupKey.isEmpty()) {
            callback?.invoke("fail")
            return
        }
        val result = Notifier.show(
            context = app,
            groupKey = groupKey,
            title = payload?.getString("title", "") ?: "",
            body = payload?.getString("body", "") ?: "",
            channelId = payload?.getString("channel", "")?.takeIf { it.isNotEmpty() },
            silent = payload?.getBoolean("silent", false) ?: false,
            tap = payload?.getString("tap", "") ?: "",
        )
        callback?.invoke(result)
    }

    @LynxMethod
    fun clear(groupKey: String?) {
        if (!groupKey.isNullOrEmpty()) Notifier.clear(app, groupKey)
    }

    @LynxMethod
    fun clearAll() = Notifier.clearAll(app)

    @LynxMethod
    fun playCue(sound: Boolean, vibration: Boolean) = Notifier.playCue(app, sound, vibration)

    /** true: report network loss, recovery and switches (netChanged) and run the keep-alive service; false stops both. */
    @LynxMethod
    fun keepAlive(on: Boolean) {
        if (on) {
            NetworkWatch.register(app)
            if (NotifyPlugin.keepAliveService) KeepAliveService.enable(app)
        } else {
            NetworkWatch.unregister(app)
            KeepAliveService.disable(app)
        }
    }

    /** Remote notifications are iOS only (no FCM here): always "unsupported". */
    @LynxMethod
    fun registerRemote(callback: Callback?) {
        callback?.invoke("unsupported")
    }

    /** iOS only: always "". */
    @LynxMethod
    fun remoteToken(callback: Callback?) {
        callback?.invoke("")
    }

    /** iOS only: always "[]". */
    @LynxMethod
    fun takeRemoteMessages(callback: Callback?) {
        callback?.invoke("[]")
    }

    private companion object {
        const val PREFS = "lynativekit_notify"
        const val KEY_ASKED = "permission_asked"

        fun markAsked(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED, true).apply()
        }

        fun state(context: Context): String = when {
            Notifier.hasPermission(context) -> "granted"
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED, false) -> "denied"
            else -> "undetermined"
        }
    }
}
