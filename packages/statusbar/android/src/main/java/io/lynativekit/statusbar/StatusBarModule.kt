package io.lynativekit.statusbar

import android.content.Context
import android.graphics.Color
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins

/** Module `HostStatusBar`: setStyle, setNavigationStyle, setStartupFullscreen. See [StatusBarPlugin]. */
class StatusBarModule(context: Context) : LynxModule(context) {
    /** Status bar colour (`#RRGGBB`) and whether its icons are dark. */
    @LynxMethod
    fun setStyle(colorHex: String?, darkIcons: Boolean) {
        val activity = HostPlugins.activity() ?: return
        val color = parse(colorHex)
        activity.runOnUiThread { StatusBarPlugin.setStyle(activity, color, darkIcons) }
    }

    /** Navigation bar colour (`#RRGGBB`) and whether its icons are dark. */
    @LynxMethod
    fun setNavigationStyle(colorHex: String?, darkIcons: Boolean) {
        val activity = HostPlugins.activity() ?: return
        val color = parse(colorHex)
        activity.runOnUiThread { StatusBarPlugin.setNavigationStyle(activity, color, darkIcons) }
    }

    /** Launch page fullscreen on or off; replies `{top, bottom}`, the system bar heights in dp. */
    @LynxMethod
    fun setStartupFullscreen(fullscreen: Boolean, callback: Callback?) {
        val activity = HostPlugins.activity() ?: run {
            callback?.invoke(JavaOnlyMap().apply { putInt("top", 0); putInt("bottom", 0) })
            return
        }
        activity.runOnUiThread {
            val (top, bottom) = StatusBarPlugin.setStartupFullscreen(activity, fullscreen)
            callback?.invoke(JavaOnlyMap().apply { putInt("top", top); putInt("bottom", bottom) })
        }
    }

    private fun parse(hex: String?): Int? = try { hex?.let { Color.parseColor(it) } } catch (_: IllegalArgumentException) { null }
}
