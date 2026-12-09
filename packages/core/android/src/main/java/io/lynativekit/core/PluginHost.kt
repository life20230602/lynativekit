package io.lynativekit.core

import androidx.activity.ComponentActivity
import com.lynx.react.bridge.JavaOnlyArray

/**
 * What the host gives the plugins: the Activity that shows the business LynxView, and a way to send a Lynx
 * global event to that view. Plugins never reference a concrete Activity or Application class.
 *
 * The usual implementation is three lines in the host Activity:
 *
 * ```kotlin
 * class MainActivity : AppCompatActivity(), PluginHost {
 *     override val activity get() = this
 *     override fun sendGlobalEvent(name: String, params: JavaOnlyArray) { lynxView?.sendGlobalEvent(name, params) }
 *     override fun onCreate(state: Bundle?) { super.onCreate(state); HostPlugins.attach(this, intent) ... }
 *     override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); HostPlugins.onNewIntent(this, intent) }
 * }
 * ```
 */
interface PluginHost {
    /** The Activity holding the business LynxView. */
    val activity: ComponentActivity

    /** Sends [name] with [params] to the business LynxView; called on the main thread. Drop it when no view is loaded. */
    fun sendGlobalEvent(name: String, params: JavaOnlyArray)

    /** True while the business LynxView is loaded (plugins only emit "live" events then). Default: always. */
    fun hasBusinessView(): Boolean = true
}

/**
 * Callbacks a plugin can register with [HostPlugins.addListener]. All run on the main thread and default to no-ops.
 * Lifecycle callbacks come from the attached Activity's Lifecycle, so the host does not forward them by hand.
 */
interface HostListener {
    /** [host] was attached (from its onCreate). */
    fun onAttached(host: PluginHost) {}
    fun onStarted(host: PluginHost) {}
    fun onResumed(host: PluginHost) {}
    fun onPaused(host: PluginHost) {}
    fun onStopped(host: PluginHost) {}
    /** [host]'s Activity is being destroyed; [finishing] is false for a configuration change. */
    fun onDestroyed(host: PluginHost, finishing: Boolean) {}
    /** The Intent that started the Activity ([coldStart]) or a later one from onNewIntent. */
    fun onIntent(host: PluginHost, intent: android.content.Intent, coldStart: Boolean) {}
}

/** Reads a file of the business bundle by relative path (for example the RTC web SDK). Null when it has none. */
fun interface BundleFileReader {
    fun read(relativePath: String): ByteArray?
}
