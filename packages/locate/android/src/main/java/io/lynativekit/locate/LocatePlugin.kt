package io.lynativekit.locate

import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * Foreground single position fix (module `HostLocate`): permission state and prompt, one fix, app settings.
 * Register with [install] from `Application.onCreate`, after Lynx is initialised.
 */
object LocatePlugin {
    private var installed = false

    @JvmStatic
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        HostPlugins.registerModule("locate", LocateModule::class.java)
        HostPlugins.addListener(object : HostListener {
            // A prompt still open when the page goes away cannot be answered any more: report the state as it is.
            override fun onDestroyed(host: PluginHost, finishing: Boolean) = LocateModule.onPermissionResult(host.activity.applicationContext)
        })
    }
}
