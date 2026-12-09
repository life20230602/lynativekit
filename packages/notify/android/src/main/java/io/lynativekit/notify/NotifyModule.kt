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
 * 消息通知栏、前台提示与后台支持模块（默认模块名 `HostNotify`）：
 * - permissionState / requestPermission 回 "granted"、"denied"（问过仍未授权）或 "undetermined"；
 * - showMessage 的 payload 带 tap（JS 拼好的 `{"im":{...}}`），点通知时原样经 takeLaunchPayload 交回，
 *   页面在跑时另发 notifyOpen 事件（默认 `hostNotifyOpen`）让 JS 来取；回 "ok"、"denied" 或 "fail"；
 * - keepAlive(on)：开着时监听网络变化（netChanged 事件，默认 `hostNetChanged`），并按 [NotifyPlugin.inboxService] 开后台接收消息的前台服务；关掉就停。
 */
class NotifyModule(context: Context) : LynxModule(context) {
    private val app: Context get() = mContext.applicationContext

    @LynxMethod
    fun permissionState(callback: Callback?) {
        callback?.invoke(state(app))
    }

    /** Android 13+ 弹系统授权框；更早的版本没有可问的，直接回当前状态。 */
    @LynxMethod
    fun requestPermission(callback: Callback?) {
        markAsked(app)
        if (Build.VERSION.SDK_INT < 33 || MessageNotifier.hasPermission(app) || HostPlugins.activity() == null) {
            callback?.invoke(state(app))
            return
        }
        HostPlugins.requestPermission("android.permission.POST_NOTIFICATIONS") { callback?.invoke(state(app)) }
    }

    /** 打开本应用的通知设置页（用户拒绝过授权时）。 */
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

    /** 最近一次点开、还没取走的通知载荷，取一次就清掉（没有时回空串）。 */
    @LynxMethod
    fun takeLaunchPayload(callback: Callback?) {
        callback?.invoke(MessageNotifier.takeLaunchPayload())
    }

    /** payload：groupKey、title、body、sound、vibration、tap。回 "ok"、"denied" 或 "fail"。 */
    @LynxMethod
    fun showMessage(payload: ReadableMap?, callback: Callback?) {
        val groupKey = payload?.getString("groupKey", "") ?: ""
        val tap = payload?.getString("tap", "") ?: ""
        if (groupKey.isEmpty() || tap.isEmpty()) {
            callback?.invoke("fail")
            return
        }
        val result = MessageNotifier.show(
            context = app,
            groupKey = groupKey,
            title = payload?.getString("title", "") ?: "",
            body = payload?.getString("body", "") ?: "",
            sound = payload?.getBoolean("sound", false) ?: false,
            vibration = payload?.getBoolean("vibration", false) ?: false,
            tap = tap,
        )
        callback?.invoke(result)
    }

    @LynxMethod
    fun clearMessageChannel(channelId: String?, channelType: Int) {
        if (!channelId.isNullOrEmpty()) MessageNotifier.clearChannel(app, channelId, channelType)
    }

    @LynxMethod
    fun clearFriendRequests() = MessageNotifier.clearFriendRequests(app)

    @LynxMethod
    fun clearAllMessages() = MessageNotifier.clearAll(app)

    @LynxMethod
    fun playCue(sound: Boolean, vibration: Boolean) = MessageNotifier.playForegroundCue(app, sound, vibration)

    /** true：监听网络恢复、断开和切换（netChanged 事件），并开后台接收消息的前台服务；false 时都停。 */
    @LynxMethod
    fun keepAlive(on: Boolean) {
        if (on) {
            NetworkWatch.register(app)
            if (NotifyPlugin.inboxService) InboxService.enable(app)
        } else {
            NetworkWatch.unregister(app)
            InboxService.disable(app)
        }
    }

    private companion object {
        const val PREFS = "lynativekit_notify"
        const val KEY_ASKED = "permission_asked"

        fun markAsked(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED, true).apply()
        }

        fun state(context: Context): String = when {
            MessageNotifier.hasPermission(context) -> "granted"
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED, false) -> "denied"
            else -> "undetermined"
        }
    }
}
