package io.lynativekit.call

import android.content.Context
import com.lynx.tasm.behavior.Behavior
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.ui.LynxUI
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * Voice and video calls (module `HostCall` + element `<agora-video local uid>`): one system WebView (WebRTC) runs the
 * Agora web SDK `agora-rtc-sdk-ng`; no native RTC SDK is linked. The control page and the SDK are served locally from
 * the virtual origin `https://rtc-host.invalid/`; the SDK file is read with [HostPlugins.readBundleFile] at [sdkPath]
 * (a sealed hot-update version first, then the APK assets). The App ID comes from JS on `initialize`.
 *
 * Voice calls park the WebView in a 1×1 hidden container; video calls lay it over the `<agora-video>` slots (remote full
 * slot, local picture-in-picture at the local slot's position, so the local slot's background should be transparent).
 */
object CallPlugin {
    /** Path of the web SDK inside the app's Lynx bundle / APK assets. */
    @JvmStatic
    var sdkPath: String = "static/rtc/agora-rtc-sdk-ng.min.js"

    /** Channel name of the foreground-service notification shown while a call runs. */
    @JvmStatic
    var serviceChannelName: String = "Calls"

    /** Text of that notification (its title is the app name). */
    @JvmStatic
    var serviceText: String = "Call in progress"

    /** Small icon for the call notification; 0 uses the app icon. */
    @JvmStatic
    var smallIconRes: Int = 0

    private var installed = false

    @JvmStatic
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        HostPlugins.registerModule("call", CallModule::class.java)
        HostPlugins.addListener(object : HostListener {
            override fun onAttached(host: PluginHost) = CallAlert.stop(host.activity)
            override fun onDestroyed(host: PluginHost, finishing: Boolean) {
                CallAlert.stop(host.activity)
                RtcWebHost.onActivityDestroyed(host.activity)
            }
        })
    }

    /** The `<agora-video>` element; add it to the host's Lynx behaviors. */
    @JvmStatic
    @JvmOverloads
    fun behaviors(elementName: String = "agora-video"): List<Behavior> = listOf(
        object : Behavior(elementName, false) {
            override fun createUI(context: LynxContext): LynxUI<*> = CallVideoView(context)
        },
    )

    internal fun smallIcon(context: Context): Int =
        smallIconRes.takeIf { it != 0 } ?: context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_def_app_icon
}
