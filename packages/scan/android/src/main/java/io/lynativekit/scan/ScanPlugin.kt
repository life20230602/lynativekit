package io.lynativekit.scan

import com.lynx.tasm.behavior.Behavior
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.ui.LynxUI
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * QR scanning (module `HostScan` + element `<qr-camera active torch>`): Camera2 preview with ZXing recognition,
 * torch, camera permission, settings shortcut and recognising a QR code in an album picture.
 * Recognised text goes to JS as the `scanCode` event (`{text}`). Nothing is photographed, stored or uploaded.
 */
object ScanPlugin {
    private var installed = false

    @JvmStatic
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        HostPlugins.registerModule("scan", ScanModule::class.java)
        HostPlugins.addListener(object : HostListener {
            override fun onAttached(host: PluginHost) = ScanController.releaseAll()
            override fun onResumed(host: PluginHost) = ScanController.onHostResumed()
            override fun onPaused(host: PluginHost) = ScanController.onHostPaused()
            override fun onDestroyed(host: PluginHost, finishing: Boolean) = ScanController.releaseAll()
        })
    }

    /** The `<qr-camera>` element; add it to the host's Lynx behaviors. */
    @JvmStatic
    @JvmOverloads
    fun behaviors(elementName: String = "qr-camera"): List<Behavior> = listOf(
        object : Behavior(elementName, false) {
            override fun createUI(context: LynxContext): LynxUI<*> = ScanCameraView(context)
        },
    )
}
